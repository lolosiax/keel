# 出站 HTTP（fetch）API 需求

> 提出方：lolosia-keel-plugins（`lolosia.anime` / `lolosia.media`）
> 关联：`PluginContext`、`HostLink`、`HostSubjects`、插件 ABI、`.keel` 打包
> 状态：待实施
> 目标：keel 下一版提供插件可用的出站 HTTP 能力，重新发布 `mavenLocal` 后由插件接入

---

## 1. 背景

插件目前只有**入站**能力（`ctx.routes` + `Host` 监听端口），没有任何**出站** HTTP 能力：

- `PluginContext` 上只有 `host` / `server` / `routes` / `resources` / `classpath` / `scripts` 等，
  没有 `http` 或 `fetch`；
- `HostSubjects` 里只有日志、存储、类路径、SSE、WebSocket 等 subject，没有「代发 HTTP 请求」；
- `keel-plugin-ai` 内部用 ktor client（Windows WinHTTP / Linux libcurl）访问 OpenAI 兼容接口，
  但 `createHttpClient()` / `llmHttpClient` 都是 `internal`，其它插件拿不到。

这导致 `lolosia.anime` 的采集链路无法从 backend 完整移植：

| 功能 | 需要的出站请求 |
| --- | --- |
| 番组 RSS 轮询 | `GET <anime.rssUrl>`，带自定义 `User-Agent`，60s 超时 |
| Bangumi 每日放送同步 | `GET <bangumi.calendarUrl>`，带 `User-Agent`；或中继模式 `POST/GET <relay>` |
| 番剧封面回源 | 逐张 `GET <coverUrl>`（图床 / 中继），二进制落盘 |

`lolosia.media` 的视觉打标本身走 `moe.lolosia.keel:keel-plugin-ai-api`（`ctx.ai`），
不需要出站；但 OSS 的 md5 秒传、CDN 填源（暂不移植）也会需要同一能力。

---

## 2. 现状核对

### 2.1 插件侧

- `PluginContextImpl` 没有 HTTP 字段；`Context` 是请求上下文，只覆盖入站。
- 插件构建只允许依赖 `keel-api` / `keel-database-api` / 各 `*-api` 契约库
  （见 `lolosia-keel-plugins/AGENTS.md` §2），不能自己引 ktor client。
- 插件如果要自己发请求，只能：直接调 libcurl / WinHTTP 的 cinterop。这会和 Host 的
  运行库、证书、代理设置、目标平台（mingw / linuxArm64 / linuxX64）重复实现，不接受。

### 2.2 Host 侧

- `keel-host` 是入站服务器（Ktor server），没有出站 client。
- `keel-plugin-ai` 已证明「原生 Host 进程里用 ktor client」可行：
  - `HttpEngine.mingw.kt` → `HttpClient(WinHttp)`
  - `HttpEngine.linux.kt` → `HttpClient(Curl)`
- 所以把同一套 client 放进 Host、经 subject 暴露给插件，是最小改动路径。

### 2.3 已有先例

`STORAGE` / `CLASSPATH` / `LOG_FETCH` 都是「插件 → Host 反向请求 + CBOR 载荷」的先例，
`HTTP_BODY` 已经是「分块拉取」的流式先例（`HttpBodyRequest` / `HttpBodyReply`）。
出站 HTTP 可以完全复用这套模式，不需要改 ABI 版本。

---

## 3. 需求

### 3.1 插件侧 API（建议）

```kotlin
package moe.lolosia.keel.api.http

/** 出站请求；只支持 http / https。 */
data class FetchRequest(
    val url: String,
    val method: String = "GET",
    val headers: Map<String, String> = emptyMap(),
    val body: ByteArray? = null,
    val timeoutMillis: Long = 30_000,
    val maxBytes: Long = 32L * 1024 * 1024,
    val followRedirects: Boolean = true,
)

/** 出站应答；[body] 可能为空（HEAD / 204 / 超限截断时按 [truncated] 标记）。 */
data class FetchReply(
    val status: Int,
    val headers: Map<String, String>,
    val body: ByteArray,
    val truncated: Boolean = false,
)

/** 插件 → Host 的出站 HTTP 通道。 */
interface HttpFetch {
    suspend fun fetch(req: FetchRequest): FetchReply
}
```

`PluginContext` 新增：

```kotlin
/** 出站 HTTP；由 Host 代发，见 doc/出站HTTP-API需求.md。 */
val http: HttpFetch
```

KSP 生成 `ctx.httpOrNull`（`@PublicApi` 无关，这是 Host 能力而非插件契约），
或者直接挂在 `ctx.host` 上，二者取一即可。

### 3.2 行为约束

1. **协议**：只允许 `http` / `https`；其它 scheme 一律拒绝（`400`）。
2. **超时**：连接 + 读超时，默认 30s，上限 5 分钟；按 `timeoutMillis` 生效。
3. **大小**：单次应答默认上限 32 MB（`maxBytes`），超出**截断并标记**而不是无限缓冲；
   封面（几 MB）与 RSS（百 KB）都够用。
4. **重定向**：默认跟随，最多 5 跳；跨 scheme 只允许 http→https。
5. **请求头**：允许覆盖 `User-Agent`；禁止设置 `Host`、`Content-Length`、`Connection`
   （由 client 决定）；`Accept-Encoding` 默认 `gzip`（Host 侧负责解压后再回传明文，
   插件拿到的 `body` 必须是解压后的）。
6. **Cookie**：不共享 cookie jar（每次请求独立），避免插件之间串味；需要会话的接口自己带 token。
7. **并发**：Host 侧一个共享 client + 每插件并发上限（建议 8），超出排队而不是拒绝。
8. **错误映射**：DNS / 连接失败 → `502`；超时 → `504`；协议/Scheme 非法 → `400`；
   业务状态码原样放进 `FetchReply.status`，**不**当异常抛出。
9. **安全**：禁止访问 `file:` / `ftp:` / `gopher:`；可选配置 allow / deny 主机列表
   （默认不限制，交给插件配置）。不允许插件指定代理（代理由 Host 统一）。

### 3.3 打包 / 依赖

- Host 的 `mingwX64` 目标增加 `ktor-client-winhttp`；`linuxArm64` / `linuxX64` 增加
  `ktor-client-curl`。两者都在 `keel-host/build.gradle.kts` 的 native 源集里。
- 插件侧只依赖 `keel-api`（`FetchRequest` / `FetchReply` / `HttpFetch` 放在 `keel-api`
  的 `commonMain`），**不**新增第三方依赖，符合插件依赖约定。
- ABI：`HostSubjects` 新增 `FETCH = 0x102FL`（顺延），老的 `keel_event_init` 签名不变。

### 3.4 Host 侧实现要点

- 在 Host 的事件泵里注册 `FETCH` 的 handler：解码 `FetchRequest`（CBOR），
  用共享 `HttpClient` 发请求，组 `FetchReply` 回包；
- 反压：一次 `fetch` 占一个协程，Host 侧用 `Semaphore(8)` 控并发；
- 取消：插件侧调用被 RST 时，Host 侧要取消对应请求（复用 `CALL_RST` 语义）；
- 日志：`noLog` 语义与插件一致（默认不打印 URL 里的 query，避免 token 泄漏）；
- 资源：`body` 超过 `maxBytes` 时边读边计数，到上限就丢弃剩余并返回 `truncated = true`。

---

## 4. 验收

`lolosia.anime` 接入后可完成：

1. `POST /api/anime/feed/poll`：真实拉取 RSS → 解析 → 匹配 → 落库 → 命中关注经 SSE 推送，
   返回本轮新增条数；
2. `POST /api/anime/series/refresh`：真实拉取 Bangumi 每日放送 → upsert 番剧与别名；
3. 封面回源：周期性把 `anime_series.cover` 的远端 URL 落到本地存储，并改写为本地路径；
4. 断网 / 超时时接口返回 `502` / `504`，不影响 Host 其它请求；
5. 单次应答 > `maxBytes` 时 `truncated = true`，插件能感知并记录。

单元 / 集成测试：插件侧用 Mock Host（或 `HttpFetch` 的可注入实现）覆盖「RSS 解析 + 匹配 +
去重 + 通知」；真实网络只在手工联调里跑。
