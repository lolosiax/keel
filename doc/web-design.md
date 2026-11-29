# Keel Web 路由与插件请求处理

> 目标：插件像常规单进程 Ktor 一样注册路由、接收 `ctx`、返回对象或流；
> 所有插件共用 Host 的同一个端口与同一条中间件链。
> 参考：`backend` 的 `@Controller` / `@GET` + `Context` + `EnvelopeInterceptor` 设计。

---

## 1. 结论

- **Host 独占 Ktor 服务器与端口**，插件不创建引擎、不 install Ktor 插件。
- 插件在启用时把「路由描述表」注册给 Host；Host 用一个 catch-all 路由把请求分发给对应插件。
- 请求进入插件前，Host 从 `ApplicationCall` 提取 **`Context` 快照**（方法、路径、查询、头、body、用户、traceId）；
  `ApplicationCall` 本身绝不过 C ABI。
- 插件 handler 的写法与 backend 控制器一致：

```kotlin
@Controller("/api/queue")
object QueueController {

    @GET("/{userId}")
    @Permission("queue.read")
    suspend fun first(ctx: Context, @Path userId: String): QueueInfo =
        ctx.queueApi.first(userId)

    @GET("/{userId}/events")
    suspend fun events(ctx: Context, @Path userId: String): HttpResponse =
        HttpResponse(
            headers = mapOf("Content-Type" to "text/event-stream"),
            body = ResponseBody.Stream(queueEvents(userId), "text/event-stream"),
        )
}
```

- 普通返回值由 KSP 生成的适配器编码成 JSON；需要状态码 / 头 / 流时返回 `HttpResponse`。
- 中间件（Traffic、Ctx、AccessStat、SSE、Auth、Envelope）全部在 Host，作用范围与 backend 一致；
  插件路由通过 `@Permission` 参与同一套鉴权。

---

## 2. 请求生命周期

```
客户端
  │ 同一端口
  ▼
Ktor Server（Host）
  │ Traffic → Ctx → AccessStat → SSE → Auth
  ▼
catch-all route（Host 自建的路由表）
  │ 1. 按 method + path 找到 pluginId + routeId
  │ 2. 检查 @Permission（未通过 → 403）
  │ 3. 提取 Context 快照
  ▼
HTTP_REQUEST 事件 ──► 插件 Worker
                        │ 参数绑定（KSP 生成）
                        │ handler(ctx, @Path ..., @Query ..., @Body ...)
                        ▼
                     HttpResponse / 异常
  ◄── HTTP_RESPONSE / STREAM_* 事件
  │
  ▼
EnvelopeInterceptor（JSON 才包信封）
  │
  ▼
客户端
```

---

## 3. 路由注册与匹配

### 3.1 注册

- KSP 在 `impl` 子项目里生成路由描述：

```kotlin
RouteDescriptor(
    method = "GET",
    path = "/api/queue/{userId}",
    routeId = "queue#first",
    permissions = listOf("queue.read"),
)
```

- 插件 Worker 启用时发 `ROUTE_REGISTER { descriptors }`；Host 校验后**原子替换**路由表。
  （当前已实现：插件用 `ctx.routes.register` 手工注册，Host 存线性表；KSP 生成待做。）
- 插件 disable 时发 `ROUTE_UNREGISTER`；在途请求返回 503 或按配置排水。
- 冲突（同 method + 同 path 已属于别的插件）**拒绝注册**并记日志，不允许静默覆盖。

### 3.2 匹配

- Host 用自建 matcher，不动态改 Ktor 的路由树：
  - 精确段 > `{param}` > `*`；
  - method 不匹配返回 405，路径不存在返回 404；
  - Host 自己的静态资源 / WebDAV / 健康检查路由优先于 catch-all。
- 建议插件路径统一加自己的前缀（`/api/<pluginId>/...`）；Host 不强制，但冲突时以先注册者为准并报错。

---

## 4. `Context`

`Context` 核心是一个组件容器，不假设一定有 Web 请求：

```kotlin
interface Context {
    suspend fun components(): List<Component>
    suspend fun component(id: String): Component?
    suspend fun addComponent(component: Component)
    suspend fun removeComponent(id: String): Component?
}

// 本地字段：同运行时可用，不跨插件
interface LocalContext : Context {
    val plugin: PluginContext
    val local: MutableMap<String, Any?>
    val server: KeelServer
    val config: Config
}

// Web 请求作为组件挂载
interface WebRequestComponent : Component {
    suspend fun request(): HttpRequest
    suspend fun pathParameters(): Map<String, String>
    suspend fun user(): UserSnapshot?
}
```

组件可以随时挂载 / 卸载：`addComponent` 同 id 替换并自动绑定 `component.context`，
`removeComponent` 自动解绑；Context 销毁时先解绑、再按挂载逆序级联调用 `Component.destroy()`。
挂载期间第三方调用 `destroy()` 无效果（默认实现会检查 `context != null`），
持有方需要像 try-with-resources 一样保证 `Context.destroy()` 执行。

控制器继续写 `ctx: Context`，Web 能力由扩展提供：
`ctx.request()` / `ctx.pathParameters()` / `ctx.user()` / `ctx.userId()` /
`ctx.query(name)` / `ctx.header(name)` / `ctx.body()` / `ctx.hasPermission(permission)`。

与 backend 的差异只有一条：**没有 `ctx.call`**（`ApplicationCall` 绑定 Host 协程与线程，不能跨运行时）。

- `ctx.hasPermission(...)` 用请求快照里的 `rules` / `owner` 本地判定，不产生跨运行时调用；不要在插件里复制 RBAC 规则。
- `ctx.local`（原 `ctx.data`）只活在本次请求，插件内的服务可以放解析结果、审计字段等。

---

## 5. 响应

| handler 返回 | Host 行为 |
| --- | --- |
| `@Serializable` 对象 | JSON 编码，`Content-Type: application/json`，交给 Envelope |
| `String` | 按 `text/plain` 返回，不包信封（与 backend 一致） |
| `HttpResponse` | 按 status / headers / body 返回；`envelope=false` 时跳过信封 |
| `ResponseBody.Stream` | 分块写回，不包信封 |

```kotlin
// 文件 / SSE / 大响应
HttpResponse(
    status = 200,
    headers = mapOf("Content-Type" to "text/csv; charset=utf-8"),
    body = ResponseBody.Stream(csvFlow(), "text/csv; charset=utf-8"),
    envelope = false,
)
```

### 5.1 流式协议

```
插件 → Host：HTTP_STREAM_OPEN  { correlation, status, headers, contentType }
插件 → Host：HTTP_STREAM_CHUNK { correlation, seq, bytes }
Host → 插件：HTTP_STREAM_ACK   { correlation, bytes }        // 背压
插件 → Host：HTTP_STREAM_END   { correlation }
Host → 插件：HTTP_STREAM_CANCEL{ correlation }                // 客户端断开
```

- 插件 Worker 收集 `Flow<ByteArray>`；每发一块等一个 ACK 再发下一块，避免 Host 侧无限缓冲。
- 客户端断开 / 超时 → Host 发 `CANCEL`；插件侧通过协程取消终止 Flow。
- SSE 只是 `contentType=text/event-stream` 的流，Host 不缓冲、不包信封。

---

## 6. 中间件与鉴权

- Host 安装与 backend 相同的链：`Traffic → Ctx → AccessStat → SSE → Auth → Envelope`。
- 插件路由在 `Auth` 之后、`Envelope` 之前被分发；因此：
  - 登录校验对插件路由同样生效；
  - `@Permission` 由 Host 在分发前检查，未通过直接 403，不进入插件；
  - JSON 响应回到 Host 后由 `EnvelopeInterceptor` 统一包 `{code,msg,data}`。
- 插件**不能**安装 Ktor plugin / 修改全局中间件；需要插件级拦截时，在 handler 内部或插件服务层做。
- 白名单接口（如签名 URL）沿用 Host 规则，插件路由不自动获得豁免。

---

## 7. 并发与 Worker

- 插件运行时可以有多个 Worker 线程；每个线程只属于该插件运行时。
- Host 的 Ktor handler 与事件泵是**两个执行者**，不需要合并：handler 用
  `suspendCancellableCoroutine` 把请求投给插件 inbox 并挂起，泵线程处理完
  `HTTP_RESPONSE` 后按 correlation resume。`ApplicationCall` / `Continuation`
  只留在 Host 运行时，绝不跨 ABI；跨边界只有快照与 correlation。
- **DEMO**：1 个 Worker + 协程多路复用，I/O 型请求可并发；CPU 密集 handler 会串行。
- **P0**：按插件配置 `workers = N` 启动 Worker 池：
  - 每个 Worker 一个 inbox，Host 按负载分发新请求；
  - 回复 / 服务调用回包必须投递回**发起请求的 Worker**（`replyTo`）；
  - ABI 增加 `worker_count` 与 `worker_inbox(i)`，`KeelPluginApi` 仍是 append-only 扩展。
- 共享状态需要线程安全（K/N 新内存模型允许跨线程访问，但竞态仍由业务负责）。

---

## 8. 请求体与大文件

- 已完成（2026-11-29，`cfe170a`）：大请求体 / 分块传输边收边处理。Host 只同步读
  ≤64 KiB 的小体；超过后立刻把在途句柄交给插件并分发，由独立接收协程按 64 KiB
  从网络通道搬进 8 块容量的有界队列，队列满时挂起接收协程，把背压传回客户端。
  `HttpRequest.streaming = true`、`bodyStreamId` 非空；插件用
  `ctx.bodyStream(): Flow<ByteArray>` 拉多少收多少（Host 单次回 1 MiB），
  暂时没数据时回 `pending`，插件隔 5ms 重试，不阻塞事件泵线程。
  分发载荷不再复制整包；带在途请求体的请求等待插件应答的上限放宽到 10 分钟。
- 小请求体（≤64 KiB）仍随 `HttpRouteRequest` 一次性下发；`ctx.body` 保持原语义；
  `ctx.bodyBytes(max)` 仍可把流聚合成整包，超过 `max` 抛 413。
- 1 GiB 硬上限：已知长度在分发前回 413，未知长度在接收中中断；客户端中途断开 /
  超限时接收协程带异常关闭队列，插件读取抛「请求体接收失败」，不会把截断当成正常 EOF。
- `multipart/form-data` 由 `ctx.multipart()` 公共解析：上游是 `bodyStream()`，默认总上限 16 MiB，
  逐 part 返回 `FormPart`（name / fileName / headers / bytes）；大文件仍建议直接用 `bodyStream()`。
- 响应流已接通：插件返回 `ResponseBody.Stream`，Host 先收 `streamId`，再用
  `KEEL_SUBJECT_HTTP_STREAM_PULL` 逐块拉取、`respondBytesWriter` 边拉边写，
  客户端断开 / 写完时发 `KEEL_SUBJECT_HTTP_STREAM_CLOSE` 释放 Flow。
  分块载荷是「1 字节标志 + 原始字节」，不走 CBOR（大块 CBOR 在 K/N 上开销明显）。
- 跨插件共享对象的 `Flow<T>` 不在这条链路上：`@PublicApi` 用 `SharedStreams` +
  `SHARED_STREAM_PULL/CLOSE`，Host 只做 `(handle, stream) → owner` 的转发与清理；
  见 [public-api-design.md](public-api-design.md) §8.4。

### 8.1 站点与资源挂载（2026-11-28）

三层模型，HTTP 语义全部归 Host：

| 层 | 位置 | 职责 |
| --- | --- | --- |
| `Resource` | `keel-api` `api/res` | 元数据（size / lastModified / etag / contentType）+ `open(offset, length): Flow<ByteArray>` |
| `ResourceResolver` | 插件 / 内置 | `suspend resolve(name): Resource?`，只做逻辑名映射 |
| `ResourcePolicy` | 挂载点 | `auth = none / bearer`（`signed` 预留）、可选 permission、Cache-Control |

- **路径模型**：`/` 纯 302，目标取 `server.root-redirect`，否则取权重最高的插件 `rootRedirect`。
  `/<ctx>/` 或任意绝对路径都可挂站点；`/res/<namespace>/` 只是资源文件的约定，站点可自由
  申请，但插件路由不得占用 `/res/`。
- **声明式**：`plugin.json.mounts`，字段 `path`（绝对）、`kind`（`files` / `web`）、
  `source`（`classpath` / `storage` / `file`）、`root`、`index`、`spa`、`exclude`、
  `auth`、`permission`、`cacheControl`。`files` 无 index / fallback；`web` 根路径回 index，
  `spa` 打开时缺失路径回 index，`exclude` 前缀与带扩展名的缺失路径直接 404。
  `classpath` 的 root 相对包内 `resources/`，`storage` 相对 `<dataRoot>/data/<id>/`，
  `file` 可写绝对路径或相对 dataRoot。
- **编程式**：`ctx.resources.mount(path, resolver, policy)`，必须在 `onLoad` / `onEnable`
  注册；固定 `files` 语义。相对路径映射 `/res/<manifest-id>/<path>/`，绝对路径原样使用。
  resolver 不跨 ABI，Host 只拿 `(pluginId, mountId)`，经
  `KEEL_SUBJECT_RESOURCE_RESOLVE/PULL/CLOSE` 逐块拉取。
- **匹配与仲裁**：Host 内建端点最高；普通路由其次（精确路由区分末尾 `/`）；站点按最长
  路径匹配，同路径按 `server.plugin-priority`（越靠前权重越高）与注册顺序。没有全局 fallback。
- **鉴权默认 none**：公开资源与 `<img>` 直接引用无需 token；`bearer` 显式用于 fetch /
  原生客户端，配置 permission 时 403、未装授权实现 503；`signed` 只预留枚举，注册时拒绝。
- Host 负责 GET/HEAD、单段 Range（206/416）、`ETag` / `If-None-Match`、
  `Last-Modified` / `If-Modified-Since`、`Content-Type`、`Content-Length`、路径归一化与
  `..` / 反斜杠 / 控制字符拒绝；不做目录列表。
- 已知边界：`classpath` 条目（尤其 DEFLATED）整条读入内存后再流式写出，适合前端资源；
  大媒体用 `storage` / `file`（真正 `fseek` + 分块读盘）。mingw 的 `file` 大小/偏移
  受 32 位 `long` 限制已用 `_fseeki64` 规避读取，但 `fileSizeOrNull` 仍按 2 GiB 内设计。
- hello 自检：`/` → 302 `/hello/`；`/hello/` 与 `/hello/users/123` → index；
  `/hello/assets/missing.js` → 404；`/res/hello/private/index.html`（bearer + permission）、
  `/res/hello/files/hello.txt`（storage）、`/res/hello/dynamic/hello.txt`（编程式）。

---

## 9. 错误、超时与热禁用

| 情况 | 行为 |
| --- | --- |
| 插件 handler 抛异常 | Host 返回 500，JSON 错误体（经 Envelope），日志带 `pluginId + traceId` |
| 请求超时（默认 30s） | 504，并向插件发 `HTTP_CANCEL` |
| 插件被 disable | 新请求 503；在途请求按 drain 超时取消 |
| 路由冲突 | 注册失败，插件启用失败并给出冲突路径 |
| 客户端断开 | `HTTP_CANCEL`，插件协程取消，Flow 停止 |

---

## 10. 构建期生成

`keel-router-ksp`（在 `impl` 子项目运行）生成：

1. `RouteDescriptor` 列表；
2. `dispatch(ctx, routeId)`：参数绑定 + 调用 handler；
3. 返回值适配：DTO → JSON / `HttpResponse` / `Stream`；
4. `registerGeneratedRoutes(router)`：Worker 启动时调用；
5. `@Permission` 提取，进入描述表由 Host 校验。

注解与 backend 同名同义（`@Controller` / `@GET` / `@Path` / `@Query` / `@Header` / `@Body` / `@Permission`），
控制器代码跨项目只需改 import。

---

## 11. 实施阶段

### DEMO

- Host：Ktor CIO + 同一端口 + catch-all + 路由表 + `HTTP_REQUEST/RESPONSE`；
  （Ktor 引擎与 `/healthz` 已在 mingwX64 验证，catch-all 与事件桥接待做）
- 插件：`@Controller` + `@GET` + `@Path` / `@Query`，返回 `@Serializable` DTO；
- 无中间件移植（先装最小 Auth / Envelope）；
- 单 Worker，body 内存上限。

### P0

- 完整中间件链与 `@Permission`；
- 流式响应 + ACK / CANCEL；
- 路由热注册 / 注销、冲突检测；
- Worker 池。

### P1

- 大 body 句柄、上传流；
- SSE / WebSocket 专用 API；
- 插件级拦截器；
- 每路由超时 / 限流。

---

## 12. 验收清单

- [ ] 插件只写 `@Controller` / `@GET`，不碰 Ktor 类型，就能在 Host 端口上提供服务。
- [ ] `ctx.userId` / `ctx.hasPermission` 与 Host 登录态、RBAC 一致。
- [ ] 返回对象自动 JSON + 信封；返回流时边收边写。
- [ ] 两个插件注册同一路径时，第二个注册失败并有清晰错误。
- [ ] 插件 disable 后新请求 503，在途请求被取消。
- [ ] 客户端断开后，插件侧协程与 Flow 停止，无残留任务。

---

*本文确认 Web 侧实现；`Context` / `HttpRequest` / `HttpResponse` / 注解已在 keel-api 落地，
Host 与 KSP 按阶段补充。*
