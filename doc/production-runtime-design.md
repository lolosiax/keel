# 生产级运行时设计

> 状态：讨论稿。目标是把 Keel 从「玩具 / DEMO 可跑」推进到「能承载 lolosia 这类真实后端」。
> 本文只定方向与接口形态，不承诺一次性实现；分阶段落地见 §12。
> 关联：[abi-design.md](abi-design.md)、[web-design.md](web-design.md)、[database-orm-plan.md](database-orm-plan.md)、
> [codegen-design.md](codegen-design.md)、[capability-design.md](capability-design.md)。

## 0. 前提与硬约束

- Kotlin/Native 运行时**不可卸载**；插件停用只回收逻辑资源，不 unmap。
- 一个线程只能进入一个 Kotlin/Native 运行时。插件 Worker 是该插件唯一的 **ABI 入口线程**；插件内部可以有自己的线程池 / 协程调度器，但它们始终属于插件自己的运行时，不进入 Host 运行时。
- 跨运行时只传 blittable 结构与字节；Kotlin 对象、协程、`ApplicationCall` 永不跨界。
- Host 独占 Ktor 引擎与端口；插件不 install Ktor 特性。
- 热路径用 CBOR / Protobuf，不用 JSON。
- **背压优先**：默认让生产者 / 调用方挂起等待；只有在准入上限处才返回 503 / 429。拒绝是最后手段，丢弃只允许发生在白名单低优先级事件上。

因此「弹性」不能理解为「给一个插件多开几个 Worker」。可弹性的是 Host 与插件各自的**线程池、Kotlin 协程调度器（并发度 / 并行度）**，以及各层队列的准入、信用窗口与有界资源池（数据库连接、流信用、脚本引擎实例等）；但不包括给同一插件增加运行时入口线程。

## 1. 目标

1. **事件泵不积压死**：有水位线、可观测、满时背压而不是静默丢弃；消费者（线程池与协程调度器的并发度）可动态伸缩。
2. **流式传输**：请求体与响应体都支持 `Flow<ByteArray>`，并在此之上提供 SSE。
3. **中间件通用注入点**：插件可声明中间件；除 Kotlin ABI 外，允许 Lua / JS 能力包在同一注入点执行。
4. **ORM 联查**：保持单表为默认，显式支持 JOIN 与结果映射。
5. **EventBus**：`@Subscribe` 标注 Kotlin 函数，事件本身是 `@PublicApi` 类型。
6. **DI**：默认构造注入 `@Singleton`，同名去重，编译期生成解析图，无反射。
7. **SSE / WebSocket**：纳入运行时，而不是靠插件自己拼 Ktor。

非目标：插件热替换；跨运行时传递对象；Host 内运行插件字节码；把 Ktor 中间件能力直接暴露给插件。

## 2. 现状基线

| 位置 | 现状 | 影响 |
| --- | --- | --- |
| `keel_queue.c` | 固定容量环形队列，push 满时返回 `KEEL_ERR_FULL` | 无水位、无峰值统计 |
| `HostAbi.kt` | Host 收件箱 256 | 日志与请求共用，突发即满 |
| `keel_plugin.c` | 插件收件箱 256 | 一个慢插件挡住同一插件的所有事件 |
| `HostPump.dispatch` | 推插件 inbox 失败直接返回 false，载荷丢弃 | **静默丢事件**；调用方只能等超时 |
| `HostPump.incoming` | `Channel.UNLIMITED` | 慢插件 + 高并发时 Host 侧无界堆积 |
| `HostPump.serve` | 单线程 pop + 内联处理全部 subject | 配置 / 存储 / DB 的慢请求会卡住整条泵 |
| `HostLinkImpl` | 反向请求依赖 Worker 泵循环 | 非 Worker 线程无法直接使用 `ctx.*` |
| `HttpRequest.body` | `ByteArray`，Host 一次性 `readRemaining()` | 大上传撑爆内存 |
| `HttpRouteResponse.body` | `ByteArray`；`ResponseBody.Stream` 无消费方 | 大下载、SSE、WebDAV PUT 不可用 |
| `HostHttp` | `/healthz`、`/ping`、`/api/sse*`、插件路由与站点分发 | 无目录列表与错误页 |
| `PluginWorker.handleHttp` | 在 Worker 上 `runBlocking` 执行 handler | 单插件 HTTP 串行，1000 并发必然排队 / 丢失 |
| `keel-orm` | 单表查询 / CRUD / 分页 | 无 JOIN、关联、批量装载 |
| `event/*` | 只有接口；`PluginServer.events` 直接 `error(...)` | EventBus 不可用 |
| `@Singleton` | 只用于 `@PublicApi` 实现登记 | 没有通用 DI |
| 实时通道 | 无 WebSocket / SSE | 实时通道缺失 |

## 3. 总体模型

### 3.1 三条通道

```text
控制面   START / COMPLETE / SHUTDOWN / DISPOSE / TIMER
数据面   HTTP / 配置 / 存储 / Classpath / 数据库 / PublicApi 调用
流面     STREAM_OPEN / PULL / CHUNK / ACK / CLOSE（SSE、WebSocket、大文件）
```

三条通道共用 C 队列，但**分级与水位策略不同**。控制面永不被数据面阻塞；流面按信用窗口限流；数据面按水位背压。

### 3.2 背压的四层

| 层 | 机制 | 满时行为 |
| --- | --- | --- |
| C 队列 | 固定容量 + 水位统计 | 生产者阻塞 / 超时；不静默丢 |
| Host 调度 | 有界分片执行器 + 协程并发许可 + 准入信号量 | 暂停从 C 队列取新事件，压力回传到插件 |
| 插件 Worker | 单入口 + 内部业务线程池 / 协程调度器 | HTTP 分发只入队，不在入口做长任务 |
| HTTP 边缘 | 每插件在途请求上限 | 超限返回 429 / 503，不再读请求体 |

核心原则：**任何一层都不允许「满了就丢且不告警」**。默认背压（挂起 / 阻塞），拒绝只发生在准入上限，丢弃只允许用于明确标注为可丢的低优先级事件（TRACE/DEBUG 日志、指标采样），并且必须计数。

## 4. 事件泵：水位、弹性、背压

### 4.1 队列统计 ABI

在 `keel_abi.h` 增加只读统计（additive，不改现有结构布局）：

```c
typedef struct KeelQueueStats {
    uint32_t size;          /* sizeof(KeelQueueStats) */
    uint32_t capacity;
    uint32_t count;
    uint32_t peak;
    uint64_t enqueued;
    uint64_t dequeued;
    uint64_t rejected;
    uint64_t wait_micros;   /* push 累计等待时间 */
} KeelQueueStats;

KeelStatus keel_queue_stats(KeelQueue *queue, KeelQueueStats *out);
```

计数字段用原子自增，`peak` 在 push 路径更新。`keel_queue_push` 保持现有签名；新增不阻塞的 `keel_queue_try_push` 便于丢弃策略使用。

### 4.2 水位定义

每个队列三档水位，按 `count / capacity` 计算：

| 水位 | 默认阈值 | Host → 插件 | 插件 → Host |
| --- | --- | --- | --- |
| NORMAL | < 50% | 正常投递 | 正常投递 |
| HIGH | ≥ 50% | 新请求排队等待，不丢；日志降到 WARN 以上 | 暂停产生可丢事件 |
| HARD | ≥ 85% | 拒绝新请求（503 / 429），保留在途 COMPLETE | push 阻塞并上报，不允许丢弃控制面 |

`KEEL_EVENT_COMPLETE`、`KEEL_EVENT_DISPOSE`、`KEEL_EVENT_SHUTDOWN` 永不丢；即使 HARD 也优先保留。

### 4.3 Host 调度器拆分

现在 `serve()` 单线程处理所有 subject。改为：

```text
C host inbox
   │
   ▼
Reactor（1 线程）
   ├─ 控制面：START / COMPLETE / WAKE / SHUTDOWN → 内联
   ├─ 日志：LogHub 批量渲染，低优先级
   └─ 数据面：按 source 分片投递到有界执行器
                 ├─ shard 0..N-1（N 可调，默认 4）
                 └─ 每片独立计数 / 水位 / 拒绝策略
```

- **顺序**：同一 `source` 固定落到同一 shard，保证单插件事件 FIFO；`correlation` 只在同一 shard 内配对，`pending` / `forwards` 也按 shard 拆分，消除共享表竞争。
- **慢操作隔离**：配置、存储、Classpath、数据库请求在执行器里跑，不再占住 reactor。
- **背压**：执行器队列满时 reactor 停止 pop；C 队列随之变满，插件的 push 阻塞，压力自然回到插件 Worker。这是「不丢事件」的关键闭环。

### 4.4 弹性算法：线程池、协程调度器与资源预算

弹性对象不只有线程数，分三类：

| 维度 | 弹性对象 | 控制量 | 满载行为 |
| --- | --- | --- | --- |
| Host 执行器 | 线程池 threads | `min..max` | 有界队列；满时 reactor 停 pop |
| Host HTTP | Ktor 协程调度器 / 在途许可 | `limitedParallelism`、connection permits | 429 / 503，不再读 body |
| 插件 CPU | `ctx.dispatchers.compute` | `min..max` 线程 | 有界队列；优先挂起，超出准入才拒绝 |
| 插件 IO | `ctx.dispatchers.io` | `min..max` 线程 + 并发许可 | `withContext(io)` 挂起等待，不扩线程 |
| 每插件在途 | 请求许可 | `maxInflight` | 503，保护 Worker |
| 流 | 信用窗口 | `credits × chunkSize` | 生产者等 ACK |
| 数据库 | 连接池 | `min..max` | 请求排队 / 超时 |
| Lua / JS | 引擎实例池 | 每 Host 线程实例数 | 排队 / 503 |

同一控制器作用于「线程数」与「并发许可」：

```text
输入：queue 深度、push 等待时间 EWMA、处理延迟 EWMA、拒绝率
规则：
  若 depth > high 且 latency > target，扩容 +1 许可 / +1 线程，冷却 2s
  若 depth < low 且 latency < target / 2，缩容 -1，冷却 10s
约束：
  min ≤ 控制量 ≤ max
  扩容优先于缩容；两次调整之间保留迟滞，避免抖动
```

对 Kotlin 协程调度器，「扩容」优先调**并发许可**而不是加线程：K/N 的线程创建成本高，且插件协程只能跑在插件自己的 dispatcher 上，不能跨运行时。只有 CPU 密集型任务才扩 `ctx.dispatchers.compute` 的线程数。

默认值：

| 项 | 默认 |
| --- | --- |
| Host 执行器 threads | `2..8` |
| Host 在途请求许可 | `256` |
| 插件 compute 线程 | `1..4`（默认上限 = 核数） |
| 插件 io 线程 | `4..16` |
| 插件 io 并发许可 | `32..256` |
| 插件线程空闲回收 | `60s` |
| 每插件在途请求 | `64` |
| 流信用 | `4 × 64 KiB` |
| DB 连接池 | `2..8` |

所有参数走 `application.yaml` 的 `runtime.pump` / `runtime.plugin`，可在运行期热更新（通过 Host 配置监听）。

插件侧并发细节见 §4.5；入口只提交，不在 Worker 上执行业务。

### 4.5 插件内并发：KeelDispatchers、线程亲和与背压

#### 4.5.1 调度器目录

Kotlin/Native 没有 `Dispatchers.IO`（JVM 专有），所以调度器由 keel-api 定义，插件只使用 `ctx.dispatchers`：

| 调度器 | 语义 | 默认 |
| --- | --- | --- |
| `worker` | 单线程，插件运行时入口；`ctx.*` 的合法线程 | 1 |
| `compute` | CPU 并行 | 1..核数 |
| `io` | 有界阻塞池，DB / 文件 / 同步 HTTP | 4..16 |

```kotlin
interface KeelDispatchers {
    val worker: CoroutineDispatcher
    val compute: CoroutineDispatcher
    val io: CoroutineDispatcher
}
```

插件不得直接用 `Dispatchers.Default` 执行阻塞调用；运行期检查 dispatcher 标识并告警。

#### 4.5.2 入口非阻塞

`PluginWorker.handleHttp` 不再 `runBlocking` 执行 handler：

```text
Worker: 解码 → 路由匹配 → ctx.scope.launch { handler() } → 返回事件循环
handler: withContext(io) { db.query(...) } / withContext(compute) { thumbnail() }
完成: replyComplete 直接 push Host inbox（线程安全），不要求回 Worker
```

`ctx.scope` 绑定插件级调度器（默认 compute + supervisor job），不再是 `WorkerDispatcher`；定时任务同样只把到期回调投到 scope，长任务自行 hop。

#### 4.5.3 线程模型：HostLink broker 与少量 WorkerOnly

线程亲和不能加到整层 `ctx` 上。按“是否真的需要 Worker”分三类：

| 类别 | API | 可调用线程 | 实现 |
| --- | --- | --- | --- |
| 任意插件线程 | `Log`、`ctx.config.read`、`ctx.scheduler`、`ctx.dispatchers`、池化 DB | 任意 | 本地快照 / 锁 / 连接池 |
| 任意插件线程（经 broker） | `ctx.classpath`、`ctx.storage`、`ctx.server.config`、`ctx.publicApi`、`ctx.host.request` | 任意 | HostLink broker |
| WorkerOnly | `ctx.routes.register`、`ctx.materialize`、生命周期 / 关闭操作 | Worker | 线程 token 检查 |

**HostLink broker**：把反向请求从“Worker 私有循环”改成任意线程可提交。

```text
任意线程：pending[correlation] = CompletableDeferred()
          keel_queue_push(host_inbox, COMMAND)
Worker 泵：收到 COMPLETE(correlation)
          pending.remove(correlation)?.complete(event)
调用方：await() 在自己原来的 dispatcher 上恢复
```

- C 队列本身线程安全；`pending` 用互斥锁保护，只在 Worker 泵里配对回包；
- 回包仍只由 Worker 消费，但**唤醒**可以发生在任意插件线程；
- 不需要“线程 → 调度器”映射：`await()` / `withContext` 会恢复到调用方原来的 `ContinuationInterceptor`；
- 已经在本 Worker 上时先比较 thread token，直接执行，跳过 hop；
- `ctx.classpath` / `ctx.storage` / `ctx.publicApi` 因此不再要求 Worker，只付一次跨运行时往返。

**API 形态**：网络型 / Host 型 API 统一 `suspend`；同步重载只允许 Worker 调用。裸线程（非协程）调用时 WARN，并 `runBlocking { onWorker { ... } }` 兜底：

```kotlin
suspend fun <T> PluginContext.onWorker(block: suspend PluginContext.() -> T): T =
    if (PluginThreads.isWorker()) block()
    else withContext(dispatchers.worker) { block() }
```

`WrongThreadException`（类似 COM 的 `RPC_E_WRONG_THREAD`）只用于 WorkerOnly API；消息给出 `ctx.onWorker { }` 的写法。debug 附带当前线程与调用栈，release 只带错误码；违规计数进指标。

**并发约束**：

- 跨 hop / 跨 broker 调用时不得持有事务连接、锁或其它稀缺资源，否则可能池耗尽或死锁；
- Worker 不等待业务线程完成；业务协程等待 Host 回包时只是挂起；
- broker 不保证多线程之间的全局顺序，只保证单次请求 / 回包的 correlation 配对；需要顺序的写入由插件自己串行化；
- 停用时 `pending` 全部以 `Cancelled` 完成，避免业务协程永久挂起。

#### 4.5.4 背压优先

- `withContext(io)` 在许可耗尽时**挂起**，不新建线程；等待超过 `io.waitTimeout`（默认 5s）才返回 503。
- 每插件在途请求超过 `maxInflight` 时，Host 在准入处直接 503，避免把压力堆进插件。
- `compute` 队列满同样挂起；CPU 任务不设无限队列，超过准入上限直接拒绝。
- HTTP 请求协程在等待期间不占线程；客户端断开则取消整个协程链。

#### 4.5.5 数据库线程安全

`currentDatabase()` 是插件本地 C 句柄，**同一个连接不能跨线程并发使用**。DB 访问统一走连接池：

```kotlin
val user = withContext(ctx.dispatchers.io) {
    db.pool.use { conn -> conn.query(...) }
}
```

- 池大小 ≤ `io` 线程数，避免线程等连接；
- 事务必须固定在同一连接上：`withContext(io) { db.transaction { ... } }`，事务内禁止再 `withContext` 切线程；
- 非事务查询可以按调用借还。

#### 4.5.6 线程池生命周期

- 懒创建：首次启用插件时建立 `compute` / `io` 线程池；
- 停用：取消 `ctx.scope`，停止接收新任务，排空或取消在途任务；空闲线程保留 `keepAlive`（默认 60s），到期退出；
- 再次启用：按需重建，不依赖上一次的线程状态；
- K/N 不可卸载，线程必须由插件自己停掉，不能留后台任务跨停用运行。

### 4.6 可观测性

- `/metrics`（Host 内置，可选）：每队列 depth / capacity / peak / rejected / wait EWMA；每个执行器 / 调度器的 active、queued、permits、线程数；broker 的 pending、hop 次数、hop 等待时间、WrongThread 违规数。
- 水位跨档、拒绝、丢弃（仅白名单事件）都输出 WARN，并按插件聚合，避免刷屏。
- `--inspect` 输出当前水位快照，便于现场排查。

### 4.7 验收

- 10k events/s 持续 5 分钟：`rejected=0`，`peak/capacity < 0.85`，p99 分发 < 20ms。
- 单插件故意阻塞 5s：其它插件事件延迟 < 50ms；阻塞插件的请求返回 503，不拖垮 Host。
- 进程 RSS 在 1k 并发短请求下稳定在 ±10%。
- 1k 并发打到同一插件：io 许可耗尽后请求挂起而非建线程；超过 `maxInflight` 的请求快速 503；无静默丢事件。

## 5. 流式传输

### 5.1 API 形态

```kotlin
data class HttpRequest(
    val method: String,
    val path: String,
    val query: Map<String, List<String>>,
    val headers: Map<String, String>,
    val body: ByteArray,              // 保留：小请求体
    val streaming: Boolean = false,   // 新增：true 时 body 为空，改用 bodyStream()
)

interface HttpRequestStream {
    fun bodyStream(): Flow<ByteArray>
}
```

响应沿用已有契约，Host 补上消费方：

```kotlin
sealed interface ResponseBody {
    data object Empty : ResponseBody
    data class Text(val text: String, val contentType: String) : ResponseBody
    data class Bytes(val bytes: ByteArray, val contentType: String) : ResponseBody
    data class Stream(val flow: Flow<ByteArray>, val contentType: String) : ResponseBody
}
```

`Flow<T>` 的泛型版本由插件侧适配器序列化成分块字节流：

- JSON 流：`Flow<T>` → 每块 `encodeToString(T)` + `\n`（NDJSON）；
- CBOR 流：长度前缀 + CBOR；
- ABI 永远只看到 `Flow<ByteArray>`，Host 不关心 T。

### 5.2 流事件与信用窗口

新增 subject：

```text
STREAM_OPEN     插件 → Host：响应流已就绪，携带 streamId + contentType
STREAM_PULL     Host → 插件：请求下一块，携带 credits
STREAM_CHUNK    插件 → Host：seq + bytes + flags(FIN / ERROR)
STREAM_ACK      Host → 插件：已写入 N 块，归还信用
STREAM_CLOSE    双向：取消 / 客户端断开 / 超时
```

默认 `chunkSize=64 KiB`，`credits=4`，即单流在途最多 256 KiB。插件只有在收到 credit 后才能继续产生下一块；Host 写 Ktor 的 `respondBytesWriter` 后再归还。任何一端超时都发 `STREAM_CLOSE`，插件必须释放文件句柄 / 查询游标。

### 5.3 请求流

```text
Ktor 协程读 body chunk（不占泵线程）
   → Host 为每个请求建 streamId
   → 先发给插件 credits 个 CHUNK
   → 插件 ACK 后继续读，直到 FIN 或客户端断开
```

关键点：

- 读取循环在 Ktor 的 I/O 协程上，不在 reactor 上；reactor 只负责事件。
- 插件若处理慢，ACK 延迟，Ktor 读循环自然暂停，TCP 反压生效。
- 插件断开 / 超时：Host 发 `STREAM_CLOSE` 并停止读 body。
- `multipart` 不特殊处理：插件自己按字节流解析；后续可提供 `FormPart` 辅助。

### 5.4 响应流

`ResponseBody.Stream` 不再被序列化成 `HttpRouteResponse.body`。插件先回一条 `STREAM_OPEN`，Host 记下 `streamId` 并与 correlation 关联，然后用 `respondBytesWriter` 边拉边写。非流响应仍走现有单块路径。

> 当前落地（2026-11-28）：`STREAM_OPEN` 由 `HttpRouteResponse.streamId` 表达；
> Host 用 `KEEL_SUBJECT_HTTP_STREAM_PULL` 逐块拉取，客户端断开 / 写完时发
> `KEEL_SUBJECT_HTTP_STREAM_CLOSE`；分块载荷是「1 字节标志 + 原始字节」。
> 信用窗口暂未使用，每次拉取一块（默认 1 MiB）。请求体方面，Host 对 ≤64 KiB 的小体
> 一次读完随事件下发；更大的请求体与分块传输在 Monitoring 阶段就交出在途句柄，
> 由接收协程边收边投进有界队列（8 块 × 64 KiB，满了形成背压），插件用
> `ctx.bodyStream()` 边收边处理，见 [web-design.md](web-design.md) §8。
>
> 站点出口（2026-11-28）：`/` 只做 302，目标由 `server.root-redirect` 或插件
> `rootRedirect` 决定。声明式 `plugin.json.mounts`（`kind: files | web`，classpath /
> storage / file）与编程式 `ctx.resources.mount`（固定 files）共用 `Resource` /
> `ResourceResolver`；Host 统一鉴权、Range、ETag、条件请求、Content-Type 与
> index / SPA 回退，编程式内容经 `KEEL_SUBJECT_RESOURCE_RESOLVE/PULL/CLOSE` 分块拉取。
> 同路径按 `server.plugin-priority` 仲裁。详见 [web-design.md](web-design.md) §8.1。

### 5.5 SSE

SSE 只是 `contentType=text/event-stream` 的流：

```kotlin
@GET("/events")
suspend fun events(): HttpResponse = HttpResponse(
    status = 200,
    headers = mapOf("Cache-Control" to "no-cache"),
    body = ResponseBody.Stream(flow = events(), contentType = "text/event-stream"),
    envelope = false,
)
```

Host 负责：不缓冲、不包信封、禁用压缩、客户端断开时取消流。心跳由插件按业务产生（Host 可选每 15s 注入 `: ping`）。

### 5.6 验收

- 1 GiB 上传 / 下载：RSS 增长 < 32 MiB，传输完成后回到基线。
- 客户端中途断开：1s 内插件收到 `STREAM_CLOSE`，文件句柄 / 游标释放。
- 1k 条 SSE 连接、每条 10 msg/s：内存线性可控，慢客户端按策略断开。

## 6. 中间件通用注入点

### 6.1 阶段

```text
BEFORE_AUTH → AUTHN → AUTHZ → BEFORE_ROUTE → HANDLER → AFTER_ROUTE → ERROR → AFTER_RESPONSE
```

- `AUTHN` / `AUTHZ` 仍由 `provides: ["authn"]` / `["authz"]` 的 SPI 提供，不走普通中间件链；
- 普通插件中间件只能挂在其余阶段，避免绕过认证。

### 6.2 Kotlin API

```kotlin
@Middleware(phase = Phase.BEFORE_ROUTE, order = 100, paths = ["/api/**"])
class ApiGuard : HttpMiddleware {
    override suspend fun handle(ctx: MiddlewareContext): MiddlewareResult {
        if (ctx.header("X-Trace") == null) {
            return MiddlewareResult.Respond(HttpResponse(status = 400))
        }
        return MiddlewareResult.Continue
    }
}
```

`MiddlewareContext` 提供只读请求快照 + 有限的可变操作（增删请求头、改写路径前缀）。不允许直接持有 `ApplicationCall`。

### 6.3 执行模型

- 启用时插件把 `MiddlewareDescriptor(id, phase, order, paths, methods)` 随路由注册一起交给 Host。
- Host 按 `(phase, order, pluginId, id)` 排序；同一插件的连续中间件**合并成一次跨运行时调用**，避免每个中间件一次往返。
- 插件内按顺序执行，返回 `Continue` / `Respond` / `Error`；Host 最多允许 3 次重入（中间件改写路径后重新匹配），超过则 508。
- 超时：单插件批次默认 50ms，可配；超时视为 `Error` 并记录。

### 6.4 线格式

```text
MIDDLEWARE_REGISTER   plugin → Host: 描述符列表
MIDDLEWARE_CALL       Host → plugin: 请求快照 + 本插件负责的中间件 id 列表 + 已改写次数
MIDDLEWARE_REPLY      plugin → Host: decision + 可选响应 + 改写后的请求头 / 路径
```

载荷用 CBOR；`MiddlewareContext` 只投影必要字段，避免整包请求反复序列化。

### 6.5 Lua / JS 能力包

中间件注入点本身是通用的：实现者可以是 Kotlin 插件，也可以是纯 C 能力包。

在 `keel_abi.h` 增加能力表：

```c
typedef struct KeelMiddlewareResult {
    uint32_t decision;      /* 0=continue 1=respond 2=error */
    const uint8_t *payload; /* CBOR：响应或错误 */
    uint32_t payload_size;
} KeelMiddlewareResult;

typedef struct KeelMiddlewareEngine {
    uint32_t abi_version;
    uint32_t struct_size;
    int (*init)(const char *config_json, void **out_engine);
    int (*load)(void *engine, const char *id, const uint8_t *source, uint32_t size);
    int (*handle)(void *engine, const uint8_t *request, uint32_t size,
                  KeelMiddlewareResult *out, uint32_t timeout_ms);
    void (*close)(void *engine);
} KeelMiddlewareEngine;
```

- Lua 用 Lua C API，JS 用 QuickJS；都编成 `kind: capability` 的 `.keel`，由 Host `dlopen`。
- 脚本在**Host 地址空间**执行，不进入任何 Kotlin 运行时；因此可以安全地跑在 HTTP 线程上。
- 插件在 `plugin.json` 声明：`middlewares: [{ id, engine: "lua", script: "mw/auth.lua", phase, order }]`。
- 初始版本只提供纯请求 / 响应变换：不开放文件、网络、环境变量；需要宿主能力时由 Host 注入受控函数（后续）。
- 每个脚本有内存上限与 `timeout_ms`；超时直接 `error`，不影响其它请求。

### 6.6 与现有认证的关系

`authenticator()` / `authorizer()` 仍是确定性的 SPI，在中间件链的固定位置调用。普通中间件可以看到认证后的 `UserSnapshot`，但不能替代认证。这样保留了「无 Authorizer 时带权限路由 fail closed」的现有保证。

### 6.7 验收

- 3 个 Kotlin 中间件 + 1 个 Lua 中间件串联：本地开销 < 1ms，跨运行时 < 3ms（p99）。
- 中间件抛错 / 超时：请求返回 500 / 504，Host 不崩，后续请求正常。
- 重入超过 3 次：返回 508 并记录插件与路径。

## 7. ORM 联查

### 7.1 原则

- DDL 仍由版本化 SQL 管理，ORM 不建表。
- 单表查询保持现有 API，不强制 join 元数据。
- JOIN 是显式 API，不搞隐式 N+1 的懒加载。
- 实体映射与结果投影分开：`findList()` 仍返回根实体；联查结果用 `Joined` / DTO。

### 7.2 API 草案

```kotlin
val d = alias<SysDept>("d")

val page = db.query<SysUser> {
    leftJoin(d) { SysUser.deptId eq d.id }
    where { SysUser.status eq 1 and d.name eq "研发" }
    orderBy(SysUser.id.desc())
    limit(20).offset(0)
}.findPage()
```

需要新增：

- `Alias<T>`：带别名的表引用，生成的列访问器是 `Alias<SysDept>.name`；
- `JoinType`：INNER / LEFT；
- `join(alias) { on }`：把 `ON` 表达式复用现有 `Expr` 渲染，列自动加别名前缀；
- `SqlRender` 支持表别名与列限定；
- `findCount()` 在存在 join 时改为 `count(distinct root.id)`。

### 7.3 结果形态

分三档，按需实现：

1. **只过滤**：join 只参与 `WHERE`，结果仍是根实体；
2. **投影**：`selectAs<Dto>(...)`，用列表达式列表映射到 DTO；
3. **关系装载**：`@ManyToOne(fetch = EAGER)` / `@OneToMany`，`with<Order>()` 批量装载。实现方式是「先查根，再按主键 `IN` 批量查子表」，避免笛卡尔积与 N+1；需要单 SQL 时再提供 `fetchJoin`。

### 7.4 验收

- 两表 LEFT JOIN + 分页 + count：与手写 SQL 结果一致，count 不因一对多膨胀。
- 1000 条根实体 + 每条 5 条子实体：`with<Order>()` 只发 2 条 SQL，总耗时 < 单表查询的 3 倍。
- 生成的列访问器在别名下仍然类型安全，编译期拒绝跨实体误用。

## 8. EventBus 与 `@Subscribe`

### 8.1 事件契约

事件本身是 `@PublicApi` 类型，跨插件只传 id + 字节：

```kotlin
@PublicApi
@Serializable
class UserLoginEvent(
    val userId: Long,
    val at: Instant,
) : Event()
```

事件 id 由 KSP 生成：优先取 `@PublicApi(typeId = "...")`，否则用 `包名.类名`。Native 上没有类身份，id 就是唯一契约。

### 8.2 订阅

```kotlin
@Subscribe
fun onLogin(event: UserLoginEvent) {
    Log.info("login ${event.userId}")
}
```

- KSP 扫描带 `@Subscribe` 的函数，要求恰好一个 `Event` 子类型参数；
- 生成 `EventSubscriptionTable`，在插件启用时把 `(eventId, handlerId)` 注册给 Host；
- 本地发布走同步快路径（同 Worker 直接调用）；跨插件由 Host 异步投递，保持「每个发布者 FIFO」；
- 订阅者停用 / 重载时注销，Host 清理路由表。

### 8.3 投递语义

- 默认 **at-most-once**，异步、无全局顺序；
- 可选 `@Subscribe(durable = true)`：先落 `ctx.storage` 再投递，接收方成功后 ack（P2 再实现）；
- 发布失败（目标队列 HARD）时返回 `PublishResult.Rejected`，由调用方决定重试；不静默丢。
- 事件大小上限默认 256 KiB；超限编译期 / 运行期报错。

### 8.4 与水位的关系

EventBus 事件属于数据面可丢级别以下：HIGH 水位时暂停投递并告知发布方；HARD 时拒绝。控制面事件不经过 EventBus。

### 8.5 生命周期

- `ContextCreated` / `ContextDestroyed` 等生命周期事件在 EventBus 可用后补上（见 contract-first 文档的暂缓项）。
- 插件 `onDisable` 前先注销订阅，避免投递到正在关闭的运行时。

## 9. DI

### 9.1 注解与解析

```kotlin
@Singleton
class UserService @Inject constructor(
    private val repo: UserRepository,
    @Named("cache") private val cache: Cache,
)
```

规则（顺序固定）：

1. 显式绑定：`@Provides` 模块；
2. `@Singleton` 登记实例：同一类型只允许一个无名单例；
3. 同类型唯一构造：自动解析；
4. `@Named`：同名同类型去重；
5. 仍不唯一 → **编译期报错**，不等到运行期。

KSP 生成 `PluginInjector`，按拓扑序构造；循环依赖在编译期报错。运行期没有反射、没有类名查找。

### 9.2 作用域

- 插件内单例：`@Singleton`，随插件启用创建、停用释放；
- 每次请求：`@RequestScoped`（P2），只允许出现在 Controller / 中间件；
- 跨插件不做 DI：需要共享时用 `@PublicApi`，避免把对象图跨运行时。

### 9.3 可注入对象

`Plugin`、`@Controller`、`@Subscribe` 所在类、`Authenticator`、`Authorizer` 都由 `PluginInjector` 构造，而不是无参 new。`ctx` 作为内建绑定注入（`PluginContext`），`Scheduler`、`KeelDispatchers`、`EventBus` 同理。

### 9.4 验收

- 同一类型两个无名 `@Singleton`：构建失败，报出两个类路径；
- `@Named` 正确区分；
- 启动时无反射调用；插件停用后单例按反序释放（实现 `AutoCloseable` 的可选）。

## 10. SSE 与 WebSocket

### 10.1 传输层

两者都建立在 §5 的流通道上：

- SSE：`STREAM_OPEN` + `text/event-stream`，Host 不缓冲；
- WebSocket：Host 安装 Ktor WebSockets；路由描述符增加 `websocket = true`；升级成功后发 `WS_OPEN(connId, path, headers)`，之后双向 `WS_FRAME(connId, flags, bytes)`，关闭用 `WS_CLOSE(code, reason)`。

### 10.2 背压

- 每连接独立信用窗口，默认 4 块 × 64 KiB；
- 慢客户端：SSE 超过水位丢弃最旧事件（可配）或断开；WebSocket 超过水位直接以 1013 关闭；
- 连接数上限按插件配置，超限在升级阶段返回 503。

### 10.3 与 EventBus 联动

典型用法：业务事件 → `@Subscribe` → 向本插件的连接表广播。连接表必须活在插件运行时内（`connId → session`），Host 只保存 `connId` 与插件 id 的映射。

### 10.4 部署注意

- 反向代理必须关闭响应缓冲（SSE）与升级头转发（WebSocket）；
- 心跳：SSE 建议 15s，WebSocket 由 Host 处理 ping/pong，插件只看数据帧；
- 客户端断开必须触发 `STREAM_CLOSE` / `WS_CLOSE`，插件清理订阅。

## 11. ABI 变更清单

当前 `KEEL_ABI_VERSION = 1`，尚未发布正式版本，按「发布前可调整」处理；若发布后再加，必须提升版本并保留 `struct_size` 兼容。

新增（均 additive）：

| 类型 | 用途 |
| --- | --- |
| `KeelQueueStats` + `keel_queue_stats` | 水位与吞吐观测 |
| `keel_queue_try_push` | 可丢事件的非阻塞投递 |
| `KeelMiddlewareEngine` | Lua / JS 能力包函数表 |
| `KeelStreamFlags` | FIN / ERROR / TEXT / BINARY |
| subject `STREAM_*` / `WS_*` | 流与实时通道 |
| subject `MIDDLEWARE_*` | 中间件注册与调用 |
| subject `EVENT_PUBLISH` / `EVENT_DELIVER` | EventBus 跨插件投递 |
| subject `INJECT_*`（可选） | 跨插件 DI 解析（默认不做） |

事件结构体保持布局不变；新增能力都走 `subject` + 载荷，避免再次改结构。

## 12. 分阶段落地

| 阶段 | 内容 | 依赖 | 验收 |
| --- | --- | --- | --- |
| A | 队列统计 + 水位 + 严格背压 + 拒绝计数 + Host 执行器 / 调度器拆分与预算 | 无 | §4.7 |
| A2 | 插件并发基线：`KeelDispatchers`、入口非阻塞、HostLink broker、`ctx` API suspend 化、WorkerOnly 标注、DB 连接池、线程池生命周期 | A | §4.5、§4.7 |
| B | 流式请求 / 响应 + SSE | A + A2 | §5.6 |
| C | Kotlin 中间件注入点 + 请求/响应改写 | B 的流式响应（中间件可直接返回流） | §6.7 |
| D | Lua / JS 中间件能力包 | C 的线格式 + capability ABI | 脚本超时 / 沙箱 |
| E | EventBus `@Subscribe` | A 的队列分级 + D 的序列化 | §8、§9 |
| F | DI（构造注入 / 命名 / 生命周期） | E 的 KSP 基础设施 | §9.4 |
| G | ORM JOIN + 批量关系装载 | 无（可并行） | §7.4 |
| H | WebSocket | B 的流通道 | §10 |

建议顺序：**A → A2 → B → C → G → D → E → F → H**。A、A2、B 是 lolosia 数据面的前置条件；G 可与 B 并行。

## 13. 风险与取舍

- **跨运行时往返成本**：中间件按插件分组批量调用，但仍有一次 CBOR 编解码；热路径应尽量用 Host 内建能力，而不是每请求多跳。
- **WorkerOnly 边界**：只有 `routes.register` / `materialize` / 生命周期 API 要求 Worker；其余 `ctx.*` 若被误加亲和，会迫使业务频繁 hop，属于性能与可用性回退。
- **broker 生命周期**：停用时必须让所有 pending 以 `Cancelled` 完成；否则业务协程会永久挂起。
- **跨线程顺序**：broker 不保证多线程之间的写入顺序；需要顺序的场景必须显式串行化。
- **DB 连接不是线程安全的**：必须池化并绑定事务连接；否则并发查询会串包或崩溃。
- **线程池生命周期**：停用后必须取消任务并回收空闲线程；K/N 不可卸载，不能留下跨停用的后台任务。
- **背压的代价**：慢 DB / 慢客户端会占住在途名额；必须配套等待超时与准入上限，否则延迟会整体抬升。
- **水位抖动**：扩容 / 缩容必须带迟滞与冷却；否则高并发下线程数会来回跳。
- **流取消**：K/N 不可卸载，流未关闭会泄漏文件句柄与内存；所有流路径必须有超时与 finally 清理。
- **Lua / JS 沙箱**：纯 C 引擎跑在 Host 线程，必须限内存、限时、禁止默认 IO；否则一个脚本可以拖垮整机。
- **ORM JOIN 复杂度**：别名、列限定、count distinct、分页与一对多映射容易出错；先做「只过滤 + DTO 投影」，再做关系装载。
- **EventBus 语义**：at-most-once 足够大多数 UI 通知；不要一开始承诺 exactly-once。

## 14. 待决问题

1. 中间件批次超时后，已执行的中间件副作用是否需要补偿？建议：禁止中间件产生不可回滚副作用。
2. EventBus 是否允许插件发布「非 `@PublicApi`」的本地事件？建议：允许本地，跨插件必须 `@PublicApi`。
3. DI 的 `@Named` 是否允许运行期覆盖？建议：不允许，保持编译期确定性。
4. WebSocket 二进制帧是否走与流相同的信用窗口？建议：是，避免大帧撑爆队列。
5. `io` 许可耗尽时的最长等待：建议默认 5s，超时返回 503，并按插件配置。
6. `compute` 任务是否允许调用 `ctx.*`：建议允许任意线程 API（经 broker），但禁止 WorkerOnly；CPU 任务仍不应持有连接或锁。
7. 事务内是否允许 `withContext` 切线程：建议禁止，事务连接必须绑定同一线程直到提交 / 回滚。
8. 同步 API 是否保留：建议只保留 Worker 版；裸线程调用走 `runBlocking` 兜底并 WARN，不进入高频路径。
9. 静态资源 / SPA 托管是否作为 Host 内建能力，还是独立 `web-static` 插件？**已定**：Host 内建
   `/res/` 最小静态出口（挂载表 + Range / ETag / 鉴权），不做目录列表；SPA fallback 与复杂缓存
   策略留给插件 resolver。
