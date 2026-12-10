# 出站 HTTP（fetch）API 需求

> 提出方：lolosia-keel-plugins（`lolosia.anime` / `lolosia.media`）
> 关联：`PluginContext`、`HostLink`、`HostSubjects`、插件 ABI、`.keel` 打包
> 状态：**已实现（2026-12-01）**，最终形态与差异见 §5；§1–§4 保留为提出时的原始需求
> 目标：插件通过 `ctx.http` 使用 Host 代发的出站 HTTP / WebSocket，Host 统一统计并允许 `outbound` 中间件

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

---

## 5. 最终实现（2026-12-01）

> 本节覆盖上面的原始需求；两者冲突时以本节为准。

### 5.1 API 面

`PluginContext` 新增：

```kotlin
val http: WebClient
```

低层 `WebClient`：

```kotlin
interface WebClient {
    suspend fun request(request: WebRequest): WebResponse
    suspend fun openWebSocket(request: WebSocketRequest): WebSocketConnection
}

interface WebResponse {
    val status: Int
    val headers: Map<String, String>
    val body: Flow<ByteArray>   // 惰性流，天然背压；取消即关闭远端
    val truncated: Boolean
    fun close()
}
```

高层（`moe.lolosia.keel.api.http` 包）：

- `get` / `post` / `put`：`T = Unit` 只消费响应体，`T = Flow<ByteArray>` 走流式，其余按 JSON；
  `rawResponse` 默认 `false`（按 `{code,msg,data}` 信封解包），为 `true` 时原样反序列化。
- `requestBytes` / `requestWithHeaders`：返回状态码 + 原始字节（+ 响应头），非 2xx 不抛异常。
- `eventSource`：SSE。`raw = false` 时先 POST 换取 `eventSourceId` 再 GET；`raw = true` 直接连。
- `ws`：WebSocket。`raw = false` 时先 POST 换取 `websocketId` 再建连；`raw = true` 直连。
- 不提供参考实现里的 `streamingRequest`。

传输层只允许 `http` / `https`（WebSocket 为 `ws` / `wss`）；其它 scheme 直接 `ApiException(400)`。
业务状态码原样放在 `response.status`，传输失败 / 超时映射为 `502` / `504`。

### 5.2 Host 侧

- `HostOutbound` 持有共享 `HttpClient`：Windows `WinHttp`，Linux `Curl`（运行机需要 `libcurl.so.4`）。
- 插件只发两类请求：`HTTP_FETCH_OPEN` 登记会话，`HTTP_FETCH_PULL` 长轮询拉块；
  Host 有数据立即回包，无数据 15s 后回 `pending`，泵线程不参与网络等待。
- 响应体按 8 KiB 分块、队列容量 1，插件不拉取时生产协程挂起，形成端到端背压。
- `maxBytes` 超出时截断并置 `truncated`；`timeoutMillis = 0` 表示不限制（SSE / 长连接）。
- 每插件 `Semaphore(8)` 控制并发；插件停用时取消它名下全部出站会话。
- WebSocket 走 `HTTP_WS_OPEN/PULL/SEND/CLOSE`，下行同样长轮询，上行帧先入 32 槽队列。

### 5.3 统计与中间件

- `HostStatsSnapshot` 新增 `outbound: OutboundTotals` 与 `outboundHosts`：
  总数、在途、2xx/3xx/4xx/5xx、传输错误、被中间件拒绝数、平均 / 最大延迟、Top Host。
- 中间件新增 `outbound` 阶段：
  - `global` / `prefix`（按 URL path）/ `owner`（只拦自己发起的出站）；
  - 脚本返回 `{action="continue", headers={...}}` 追加 / 覆盖请求头；
  - `{action="respond", status, headers, body}` 直接合成响应，不发出网络请求；
  - `{action="reject", status, message}` 让调用方收到错误。
- Lua 脚本通过 `plugin.json.scripts.defaults[].middleware.phase = "outbound"` 注册；
  `hello` 的 `lua/guard.lua` 是示例（补 `User-Agent` + 拒绝 `/blocked`）。

### 5.4 与原需求的差异 / 未做

| 原需求 | 最终实现 |
| --- | --- |
| `FetchRequest` / `HttpFetch` 独立类型 | 改为 `WebRequest` / `WebClient`，并补高层 `get/post/eventSource/ws` |
| 仅 `fetch` 一次性返回 | 低层返回 `Flow<ByteArray>`，大文件 / SSE 不整包进内存 |
| 请求体支持字节流 | 已完成：`HttpBody.Chunks` / `HttpBody.Form` 按段流式上行，Host 写后回执 |
| allow / deny 主机列表 | 未做；由 `outbound` 中间件按需实现 |
| 插件指定代理 | 未做，代理统一由 Host / 系统决定 |
| Cookie jar | 不共享，每次请求独立 |
| `streamingRequest` | 不提供 |
| Lua 主动发起出站 | **未做**，见 §5.8 |
| 上行吞吐 | **未收口**：功能可用，吞吐约 0.4–0.6 MB/s，见 §5.7 |

### 5.5 请求体与文件上行（2026-12-01）

请求体是 `HttpBody`，**没有「把文件读成一个大 ByteArray」的路径**：

```kotlin
sealed interface HttpBody {
    data object Empty : HttpBody
    class Bytes(val bytes: ByteArray) : HttpBody            // 只给 JSON / 短文本
    class Chunks(val chunks: Flow<ByteArray>) : HttpBody    // 单段流
    class Form(val data: FormData) : HttpBody               // multipart/form-data
}

val body = HttpBody.Form(
    formData {
        field("note", "hello")
        // 包内资源：默认 1 MiB 一块，大小取自资源句柄
        file("file", "a.png", ctx.classpath.open("web/a.png")!!, contentType = "image/png")
        // 任意流：分块由调用方决定
        file("file2", "b.bin", flow { emit(chunk) }, size = totalBytes)
    },
)
ctx.http.post<Reply>(baseUrl = "", url = target, body = body)
```

- `get` / `post` / `put` / `requestBytes` / `requestWithHeaders` 都接受 `HttpBody`；
  `post`/`put` 仍保留 `JsonElement?` 重载用于 JSON 体。
- `ClasspathResource.asChunks(bufferSize)`、`ByteArray.asBody()`、`Flow<ByteArray>.asBody()` 是现成适配。

### 5.6 上行协议：分段 + 写后回执

| subject | 方向 | 作用 |
| --- | --- | --- |
| `HTTP_FETCH_OPEN` | 插件 → Host | 带上 `bodySegments`（字面量段 + 流式段）打开请求 |
| `HTTP_UPLOAD_PUSH` | 插件 → Host | 推一块流式内容；**Host 写进连接之后才回 COMPLETE** |

- 分帧在插件侧完成（multipart 的边界、段头都是字面量段），Host 只按段顺序拼接，
  不需要理解 multipart。
- 流式段只有 **1 块在途**（Host 侧通道容量 1 + 写后回执），所以 Host 的内存占用是
  「一块 + 队列 1」，插件的内存占用由自己的分块决定。
- `contentLength` 由段长求和；任一流式段长度未知就退化成 chunked。
- 连接结束 / 被中间件拒绝 / 插件停用 / Host 退出时，`UploadChannel.fail()` 会给在等回执的
  块立刻回错误，插件不会白等到自己的超时；生产者的异常也会经 `error` 字段传成调用方的失败。
- 请求体仍然受出站 `timeoutMillis` 约束；大文件要显式放大它。

### 5.7 实测与根因（2026-12-01，mingwX64 debug）

**真凶：CBOR 编大 ByteArray。** kotlinx-serialization 的 CBOR 把 `ByteArray` 编成
「整数数组」而不是 byte string，K/N 上约 1 MB/s。仓库外探针实测（4 MiB 单字段）：

```text
copy 4MiB                -> 0ms
cbor encode/decode 4MiB  -> 4182ms / 3278ms   size=8388618   # 编码后 ~2 倍
winhttp bytes            -> 58ms    (70 MB/s)
winhttp stream 1MiB      -> 49ms    (83 MB/s)
cio     stream 1MiB      ->  8ms    (500 MB/s)
```

这与全部现象吻合：吞吐只随总字节数变化、与分块粒度无关；裸 Ktor 快；curl 快；
控制面小载荷快。所以**出站引擎无罪**，问题在我们把块内容放进了 CBOR——
入站请求体当年就为此手写了 `HttpBodyWire`，这次复用 CBOR 是重复踩坑。

修复：新增 [BinaryFrame](../keel-api/src/commonMain/kotlin/moe/lolosia/keel/api/wire/BinaryFrame.kt)
（`flags + 头长度 + CBOR 控制字段 + 原始字节`），拉取结果、上行推块都改走原始字节段；
`HttpBody.Bytes` 也走单块流式段，不再进 CBOR。

修复后（8 MiB，同机 localhost，debug 构建）：

| 用例 | 修复前 | 修复后 |
| --- | --- | --- |
| `HttpBody.Chunks` → 裸 Ktor | ~17s | **1.97s**（≈4.3 MB/s） |
| `HttpBody.Bytes` → 裸 Ktor | ~20s | 3.99s（≈2.1 MB/s） |
| `HttpBody.Form`（multipart）→ 裸 Ktor | ~18s | 1.90s（≈4.4 MB/s） |
| `HttpBody.Form`（multipart）→ Keel 入站 | ~18s | **3.70s**，对端 `bytes=8388608` 一致 |

其余对照与基线：

| 用例 | 结果 |
| --- | --- |
| `mb=1` → Keel 入站 `/api/hello/upload` | 200，`bytes=1048576` |
| `/stats`（1 次插件→Host 往返） | 18–22ms（含 curl 进程启动） |
| `/fetch`（1 次出站 GET） | 21–25ms |
| curl 直接对 `/api/hello/upload` 发 8 MiB multipart | 1.9s（≈4.4 MB/s） |

修复分两步，都在 8 MiB multipart（Keel → Keel 入站）上验证：

1. **`BinaryFrame`**：块内容不再进 CBOR；
2. **memcpy 读载荷**：`CPointer.readBytes` 是 Kotlin 逐字节循环，debug 下每字节几百纳秒，
   热路径（`snapshotOf` / `payloadOf` / `readPayload`）改用 C 的 `keel_payload_copy`。

| 阶段 | 耗时（8 MiB） | 吞吐 |
| --- | --- | --- |
| 最初（CBOR 编 ByteArray） | ~18s | 0.45 MB/s |
| + `BinaryFrame` | 3.70s | 2.3 MB/s |
| + memcpy（debug 构建） | **0.48s** | 17.5 MB/s |
| 同上（release 构建） | **0.18s** | 46 MB/s |

**debug 与 release 差 2–4 倍**，这是排查时的重要干扰项：`keelRun` 固定用 debug Host，
所以开发循环里看到的数字不能当性能指标。发布前必须用 release 复测：

```powershell
gradlew -p keel-host linkReleaseExecutableMingwX64
gradlew -p keel-example-hello keelPackageRelease "-Pkeel.targets=mingwX64" "-Pkeel.buildType=RELEASE"
# 手动组装 host/ + plugins/（含 keel-plugin-lua）后运行 keel-host.exe --plugins plugins --http=…
```

release 下的实测（8 MiB）：

| 用例 | debug | release |
| --- | --- | --- |
| `HttpBody.Form`（multipart）→ Keel 入站 | 0.48s | **0.18s** |
| `HttpBody.Chunks` → Keel 入站 | 0.62s | **0.28s** |
| `HttpBody.Bytes`（单个 8 MiB 块）→ Keel 入站 | 2.36s | 0.62s |

其余对照与基线：

| 用例 | 结果 |
| --- | --- |
| `/stats`（1 次插件→Host 往返） | 18–22ms（含 curl 进程启动） |
| `/fetch`（1 次出站 GET） | 21–25ms |
| curl 直接对 `/api/hello/upload` 发 8 MiB multipart | 1.9s（≈4.4 MB/s） |

结论：**上行、下行的大字节路径已收口**。剩下的两点是可选优化，不是缺陷：

1. `HttpBody.Bytes`（单个大块）比 `Chunks` / `Form` 慢 2–4 倍：整块会经历
   「帧编码拷贝 + 载荷 memcpy + 帧解码拷贝 + 引擎一次性写入」，属于预期；
   大文件用 `Chunks` / `Form` 即可（`Form` 也只把文件内容走流式段）。
2. 彻底去掉拷贝需要「借用载荷所有权」（插件把 buffer 直接交给 Host，
   省掉 `snapshotOf` 的那次拷贝），属于 ABI 级改动，收益有限，暂不做。

### 5.8 后续：Lua 主动发起出站（先记文档）

当前 Lua 只能通过 `outbound` 中间件观察 / 改头 / 拦截。若要让脚本直接
`http.get(...)` / `http.post(...)`，需要扩展脚本能力包的 outbox：

1. C 侧新增 `http` 模块，调用时把 `{owner, request}` 写进 outbox（不阻塞脚本线程）；
2. Host 定时 drain，发现类型为 `http` 的条目后走 `HostOutbound` 代发；
3. 完成后由 Host 回调脚本（新增 `invoke` 的入口或回调句柄），把响应 JSON 送回脚本；
4. 失败 / 超时要能回调 `on_error`，并遵守 owner 的并发与大小配额。

这会同时引入「脚本 → Host → 脚本」的异步回调协议，本版本不做。
