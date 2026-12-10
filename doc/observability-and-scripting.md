# 观测层、插件内嵌脚本与中间件设计（P0–P3）

> 状态：P0 / P1 已实现，P2 待开发；第二版方案，2026-11-30。
> 目标：给 dashboard 补齐请求/指标采样接口，并把「插件内嵌 Lua/JS 脚本 + 中间件」的宿主边界定清楚。
> 关联：[web-design.md](web-design.md)、[capability-design.md](capability-design.md)、[roadmap.md](roadmap.md)。

---

## 1. 结论

1. **dashboard 缺的是 Host 观测层，不是几个 endpoint。**
   现在唯一的指标实现是 `HostMetrics`，它是 Host 内部单例，只经 SSE 推给浏览器；插件既读不到，也没有请求级采样钩子。
2. **不引入独立的「脚本插件」。**
   Lua/JS 文件放在原生插件包内（`lua/**`），由插件动态 `load` / `unload`；`plugin.json` 可以声明默认装载项。脚本没有自己的 `.keel`、Worker 或生命周期。
3. **脚本引擎是 Host 加载的共享 C capability，不是插件自己的运行时。**
   `keel-plugin-lua` 以 `kind: capability` 提供 `KeelScriptApi`；Host 打开后把函数表挂到 `KeelHostApi`，原生插件通过 cinterop 直接调用。Host（中间件）和插件（业务调用）共用同一个引擎实例，脚本按 `(owner 插件, 名称, generation)` 归属。
4. **Host 是脚本生命周期的权威，`invoke` 是快路径。**
   `load` / `list` / `unload` / `registerMiddleware` 走 Host 请求，便于鉴权、清理中间件和统计；`invoke` 由插件直接调用 C 函数表，不经过事件泵。
5. **脚本的运行范围不止中间件。**
   `ctx.scripts.invoke(handle, "函数名", args)` 是通用入口；插件可以在事件、命令、定时任务、后台处理里调用。中间件只是 Host 的一个消费者。
6. **顺序：P0 观测层 → P1 中间件注册表 → P2 Lua → P3 JS（可选）。**
   观测层独立，先把 dashboard 填起来；中间件注册表是脚本中间件的宿主语义，先定可以避免 ABI 返工；Lua 构建和沙箱成本明显低于 QuickJS，先做 Lua。

---

## 2. 现状与缺口

| dashboard 需要 | backend 的做法 | keel 现状 |
| --- | --- | --- |
| todayRequests / topIps / origins | `AccessStatInterceptor` 在 `proceed()` 前记 IP + Host | [HostHttp.kt](../keel-host/src/nativeMain/kotlin/moe/lolosia/keel/host/HostHttp.kt) 的 `Monitoring` 拦截器只写日志与 `HostMetrics` 总数，IP / Host / route / user 全丢 |
| requests / 状态码 / 延迟 / SSE / DB 池 | `HostMetrics` 聚合 | `internal object`，只经 SSE `metric` 事件推给浏览器；`HostSubjects` 没有对应 subject，`keel-api` 没有接口 |
| cacheHits / todayTokens / totalCost | `CacheManager.stats()`、`TokenUsageService` | `ImageCacheStats` / `TokenUsageReader` 各自存在，但 dashboard 没依赖，`status` 直接返回 0 |
| onlineSessions | `SessionManager.size` | dashboard 直接 SQL 查 `sys_sessions`，Host 没有会话数接口 |
| uptime | `PROCESS_START_MS` | dashboard 用插件自己的单例初始化时间 |
| disk 容量 / 6h / 24h 曲线 | `sys_metric_sample` / `sys_access_stat` | `/proc` 只给累计值；磁盘容量没采；1h 环形缓冲没有持久化来源 |

关键代码位置：

- [HostMetrics.kt](../keel-host/src/nativeMain/kotlin/moe/lolosia/keel/host/HostMetrics.kt)：只有生命周期累计值，没有 per-route、没有时间桶，延迟只有 avg / max。
- [HostHttp.kt](../keel-host/src/nativeMain/kotlin/moe/lolosia/keel/host/HostHttp.kt)：`intercept(Monitoring)` 每请求必过，但只做日志与总数；`dispatch` / `handleRoute` 已经拿到 `RouteMatch(pluginId, routeId)`，却没有记录任何路由指标。
- [HttpRequest.kt](../keel-api/src/commonMain/kotlin/moe/lolosia/keel/api/web/HttpRequest.kt)：预留了 `remoteAddress` / `traceId`，但 Host 构造快照时没有填，全仓库没有赋值。
- [Routes.kt](../keel-api/src/commonMain/kotlin/moe/lolosia/keel/api/web/Routes.kt)：只有路由与 WebSocket 注册，没有 observer / filter / middleware。
- [web-design.md](web-design.md) §6 明确写了插件不能改全局中间件，§11 把插件级拦截器列为 P1；文档里的 `AccessStat` 中间件在代码里还没有实现。

---

## 3. 总体结构

```text
浏览器 / 客户端
      │
      ▼
HostHttp（Ktor，单端口）
      │  Monitoring
      │    ├─ [P0] RequestObserver.start（traceId / clientIp / host）
      │    ├─ [P1] ingress middleware（global / prefix）
      │    └─ body capture
      ▼
dispatch
      │  route match ──► [P0] route/plugin 维度计数
      ▼
handleRoute
      │  auth / permission
      │    ├─ [P1] preRoute middleware（global / prefix / owner）
      │    └─ HTTP event ──► 插件 Worker
      ▼
response ──► [P1] egress ──► [P0] RequestObserver.finish
      │
      ▼
HostStats ── STATS_SNAPSHOT(CBOR) ──► dashboard 插件

脚本部分：
插件包 lua/** ──► Host 启用时登记为模块
插件 Worker ── ctx.scripts.load/invoke/unload ──► Host ScriptHost
Host MiddlewareRegistry ── invoke(owner, handle, fn) ──► KeelScriptApi（C，共享）
插件 Worker ── ctx.scripts.invoke ──► KeelScriptApi（直接调用）
Lua msg.post ──► C outbox ──► Host 定时 drain ──► Messenger ──► 插件 onMessage
```

两条原则：

- **观测是只读旁路，不能改变请求。** 采样失败、统计溢出都只影响指标，不影响业务。
- **脚本执行在调用方线程，C 引擎不创建线程。** Host 中间件用自己的脚本 dispatcher，插件用 `ctx.dispatchers.compute`；Lua state 每线程一份，跨线程状态必须走 `shared`。

---

## 4. P0：Host 观测层

### 4.1 数据模型

在 `keel-api` 新增只读 DTO（CBOR 传输），字段按 dashboard 的需求最小化：

```kotlin
@Serializable
data class HostStatsSnapshot(
    val startedAtMs: Long,
    val uptimeMs: Long,
    val requests: RequestTotals,
    val latency: LatencyStats,
    val routes: List<RouteStats>,
    val topIps: List<IpCount>,
    val topHosts: List<HostCount>,
    val sseConnections: Int,
    val database: DatabasePoolStats?,
    val plugins: List<PluginStats>,
    val scripts: List<ScriptStats>,
)

@Serializable
data class RequestTotals(
    val total: Long,
    val inFlight: Int,
    val status2xx: Long,
    val status3xx: Long,
    val status4xx: Long,
    val status5xx: Long,
)

@Serializable
data class LatencyStats(val avgMicros: Long, val maxMicros: Long)

@Serializable
data class RouteStats(
    val pluginId: String,
    val routeId: String,
    val method: String,
    val path: String,
    val count: Long,
    val errors: Long,
    val avgMicros: Long,
    val maxMicros: Long,
)
```

`plugins` / `scripts` 是 P1 / P2 才填的字段，P0 先留空列表。CPU / 内存 / 磁盘不放进 HostStats：这些仍由 dashboard 自己的采样器读取 `/proc`，避免 Host 绑定 Linux 与 `/proc` 布局。

时间序列单独定义，避免快照膨胀：

```kotlin
@Serializable
data class HostSeries(
    val stepSeconds: Int,              // 2 或 60
    val requests: List<Long>,
    val errors: List<Long>,
    val avgLatencyMicros: List<Long>,
    val inFlight: List<Int>,
    val sseConnections: List<Int>,
)
```

Dashboard 只需要拉聚合结果，不需要逐请求事件。

### 4.2 采集点

| 位置 | 采集内容 | 说明 |
| --- | --- | --- |
| `Monitoring` 进入 | traceId、clientIp、Host、method、path、开始时间 | 写进 `call.attributes`，不要重复解析代理头 |
| `dispatch` 命中路由 | pluginId、routeId | `RouteMatch` 已有；未命中记为 `route = null` |
| `Monitoring` finally | status、耗时、请求/响应字节 | 与现有 `HostMetrics.requestFinished` 合并，避免两套计数 |
| `handleRoute` | `remoteAddress` / `traceId` 填进 `HttpRequest` | 插件在 handler 内自己采样时也能用 |

`clientIp` 解析顺序与 backend 保持一致：`X-Forwarded-For` 第一段 → `X-Real-IP` → `RemoteHost`。现有 [HttpLog.kt](../keel-host/src/nativeMain/kotlin/moe/lolosia/keel/host/HttpLog.kt) 的 `remoteInfoOf` 只取 socket 地址，需要新增 `clientIpOf(call)`。

`traceId` 用进程内单调序号 + 时间戳生成，长度固定；如果以后接入 OpenTelemetry，只替换生成器。

### 4.3 内存边界

观测层不能无界增长：

- 路由聚合：最多 256 条；超出后并入 `other`，或按最久未访问淘汰。
- Top IP / Top Host：各最多 1024 / 256 条；按小时衰减，跨天重置。
- 时间序列：2 秒粒度保留 1 小时（1800 点），60 秒粒度保留 24 小时（1440 点），每条 5 个字段，约 200 KB 级别。
- 快照：只返回 Top 50 路由、Top 20 IP / Host，单次响应控制在 64 KB 以内。
- 默认不保存逐请求明细；需要“最近请求”时用固定容量（如 256 条）的采样环，采样率可配。

### 4.4 Host 协议

在 [HostSubjects.kt](../keel-api/src/commonMain/kotlin/moe/lolosia/keel/api/host/HostSubjects.kt) 追加：

```kotlin
/** 请求：Host 运行时统计快照；载荷为空，应答是 CBOR 的 HostStatsSnapshot。 */
const val STATS_SNAPSHOT: Long = 0x1027L

/** 请求：拉取 Host 时间序列；载荷是 range（UTF-8），应答是 CBOR 的 HostSeries。 */
const val STATS_SERIES: Long = 0x1028L

/** 请求（Host → 插件）：拉取插件本地指标；载荷为空，应答是 CBOR 的 MetricsSnapshot。 */
const val METRICS_COLLECT: Long = 0x1029L
```

`keel-api` 提供扩展，插件不需要自己拼 subject：

```kotlin
suspend fun PluginContext.hostStats(): HostStatsSnapshot
suspend fun PluginContext.hostSeries(range: String): HostSeries
```

实现走 `host.request(...)` + `ServiceWire` 的 CBOR 编解码，与现有配置 / 存储接口一致。`HostStats` 只做只读快照，不提供修改入口。

### 4.5 dashboard 对接

| dashboard 字段 | P0 数据来源 |
| --- | --- |
| `status.todayRequests` | Host 累计请求数 + dashboard 自己持久化的“当天起点” |
| `status.onlineSessions` | 暂保持 SQL 查 `sys_sessions`；P1 后改 basic-biz 的会话数 API |
| `overview.topIps` / `origins` | Host 的 Top IP / Top Host |
| `overview.recentAdded` / `hotTags` 等 | 仍由 files / media 插件提供，不属本方案 |
| `system.uptimeMs` | Host `startedAtMs` / `uptimeMs`，不再用插件单例初始化时间 |
| `metrics` 的请求 / 延迟曲线 | Host `HostSeries` |
| `metrics` 的 CPU / 内存 / 磁盘 | dashboard 自己的采样器；补上 `df -Pk` 读磁盘容量 |
| `status.cacheHits` / `todayTokens` | P1 的插件指标汇总；过渡期可临时直接依赖 image / ai 的 `*-api` |

dashboard 自己负责把 Host 快照按分钟落库（`dashboard_request_sample` / `dashboard_system_sample`），Host 保持无状态。这样 Host 不依赖数据库，dashboard 没启动时只是丢样本，不影响业务。

### 4.6 验收

- `/api/dashboard/status` 的 `todayRequests`、`/overview` 的 `topIps` / `origins` 在有流量后非 0。
- `/api/dashboard/system` 的 `uptimeMs` 等于 Host 启动时长。
- 插件路由里 `ctx.request().remoteAddress`、`traceId` 非空。
- 无中间件注册时，每个请求只多一次轻量计数；用现有压测脚本记录改动前后的延迟基线。
- 快照大小不超过 64 KB，路由 / IP 聚合有明确上限。

---

## 5. P1：中间件注册表

### 5.1 为什么先于脚本

脚本引擎的价值是“在请求路径上执行策略”。如果先做 Lua，就必须在没有阶段、顺序、作用域、失败策略的情况下临时定一套 ABI，后面一定会改。先把 `MiddlewareRegistry` 的语义定下来，Lua/JS 只是它的一种 `Middleware` 实现，ABI 才能稳定。

同时，P0 的观测层可以先接住中间件的调用数、错误数、超时数；脚本一上线就有可观测性。

### 5.2 阶段

| 阶段 | 执行位置 | 能看到 | 能做什么 | 允许的 scope |
| --- | --- | --- | --- | --- |
| `ingress` | `Monitoring` 中、body capture 之前 | method / path / query / headers / clientIp / host | 短路（401 / 403 / 429 / 503）、拒绝 | global / prefix |
| `outbound` | 出站 HTTP / WebSocket 发出之前 | method / url / host / path / query / headers / pluginId | 改请求头、合成响应、拒绝（不发出网络请求） | global / prefix / owner |
| `preRoute` | 路由匹配与鉴权之后、handler 之前 | 以上 + user / routeId / pluginId | 短路、拒绝、按用户判定 | global / prefix / owner |
| `egress` | 响应写出之前（先覆盖插件路由） | status / headers / route / pluginId | 改状态码、改响应头 | global / prefix / owner |

约束：

- `ingress` 拿不到 user 和 route，也拿不到 body；脚本不能在这里“放行登录”，只能拒绝。
- `preRoute` 不能绕过 Host 的认证 / 权限；它在鉴权之后执行，返回 `reject` 只会更严格。
- `egress` 第一版只允许改状态码和响应头，不允许改 body；流式响应的 egress 另行设计。
- 不在请求路径上的阶段（启动、配置变更）不叫中间件，走事件 / 生命周期。

### 5.3 scope

```kotlin
sealed interface MiddlewareScope {
    data object Global : MiddlewareScope
    data class Prefix(val path: String) : MiddlewareScope
    data object Owner : MiddlewareScope
}
```

- `global`：所有请求；只有显式声明才生效，适用于限流、审计、统一响应头。
- `prefix`：路径前缀匹配，成本最低；用于“只拦某个路径段”。
- `owner`：命中路由的 `pluginId` 等于脚本的 owner 插件 id；`outbound` 阶段按「发起请求的插件 id」判断。
  脚本没有自己的路由，但它的 owner 插件有路由 / 出站，所以 P2 就能用。

因此“全局拦截”和“只拦截自己的请求”共用一套引擎，差异只是 `scope` 过滤，不是两套执行路径。

### 5.4 决策与失败策略

```kotlin
sealed interface MiddlewareResult {
    data object Continue : MiddlewareResult
    data class Respond(
        val status: Int,
        val headers: Map<String, String> = emptyMap(),
        val body: ByteArray = ByteArray(0),
        val contentType: String = "text/plain; charset=utf-8",
    ) : MiddlewareResult
    data class Reject(val status: Int = 403, val message: String) : MiddlewareResult
}
```

- `Continue`：继续下一个中间件。
- `Respond`：立即写响应并结束，不再进入后续中间件 / 路由。
- `Reject`：按统一错误信封返回，语义同 `Respond`，只是 body 固定。
- 失败策略在注册项上声明：`onError = "reject" | "continue"`。`ingress` / `preRoute` 默认 `reject`（503），`egress` 默认 `continue`。
- 连续 3 次错误 / 超时触发熔断：该中间件临时停用 30 秒并记日志；恢复后重新计数。

### 5.5 顺序与内置中间件

- Host 内建中间件（CORS、Auth、Envelope、观测）顺序固定，插件中间件不能重排它们。
- 插件中间件按 `order` 升序，同 `order` 按 pluginId 字典序，保证确定性。
- `ingress` 的插件中间件在 CORS 与观测之后、body capture 之前；`preRoute` 在鉴权之后。
- 同一插件同一阶段同名注册视为覆盖；不同插件同路径冲突不报错，按 order 执行。

内置中间件由 Host 从 `application.yaml` 装配（`MiddlewareSettings`），缺省关闭：

```yaml
middleware:
  headers:                  # egress：统一追加响应头
    enabled: true
    order: 900
    set:
      X-Content-Type-Options: nosniff
      X-Frame-Options: DENY
  rate-limit:               # 令牌桶限流
    enabled: true
    phase: ingress          # ingress | preRoute
    scope: global           # global | prefix
    prefix: /api
    order: 100
    key: ip                 # ip | path | host
    requests-per-second: 50
    burst: 100
    status: 429
    message: too many requests
```

内置项与插件中间件共用同一套注册表、顺序与熔断；owner 固定为 0，不占用真实插件 id。

### 5.6 HostHttp 接入点

- 在 [HostHttp.kt](../keel-host/src/nativeMain/kotlin/moe/lolosia/keel/host/HostHttp.kt) 的 `Monitoring` 拦截器里，算完 method / path / clientIp 之后、`HostHttpBodies.capture` 之前调用 `MiddlewarePipeline.ingress(...)`。
- 在 `dispatch` 命中 `HostRoutes.match` 之后、`handleRoute` 的鉴权流程中调用 `preRoute`。
- 在插件响应写回之前调用 `egress`；站点 / 静态资源 / 404 的 egress 放到后续阶段。
- `MiddlewareRegistry` 与 `HostRoutes` 一样使用不可变快照 + 原子替换；插件启用 / 停用时整批增删。

### 5.7 为什么原生插件没有 per-request 中间件回调

- 每个请求跨一次 ABI + 事件泵，成本远高于 Host 内进程内调用。
- 鉴权、权限、CORS 的顺序在 Host；让插件在任意阶段插入容易绕过或重复执行。
- 需要在请求路径上跑策略时，用**插件内嵌的 Lua 脚本**注册中间件；它由 Host 直接调用 C 引擎，不经过插件 Worker。

### 5.8 验收

- 全局 / `prefix` 中间件能在 ingress 返回 429，且 body 很大时不被读取。
- `prefix` 只命中自己的路径，其它路径完全不受影响。
- `scope=owner` 只命中脚本 owner 插件的路由。
- 停用插件后中间件立即消失，在途请求不被中断。
- 鉴权失败仍由 Host 先返回 401 / 403，脚本中间件不能改变这个顺序。
- 连续错误触发熔断，日志里能看到 pluginId、scriptName、错误原因。

---

## 6. P2：插件内嵌 Lua

### 6.1 形态：脚本属于插件，不是独立包

- 不新增 `kind: script`；脚本文件放在原生插件包内：

```text
plugins/lolosia-dashboard/
  plugin.json
  lib/<target>/lolosia_dashboard.so
  resources/
    lua/
      audit.lua
      lib/
        util.lua
```

- `plugin.json` 的 `scripts.defaults` 声明默认装载项；插件也可以在运行时自己 `load` / `unload`。
- `entry` 相对插件资源根，例如 `lua/audit.lua`；源码树里对应 `src/commonMain/resources/lua/audit.lua`。
- 脚本没有自己的 `.keel`、Worker、生命周期；它的 owner 是所在插件。
- 插件卸载 / 停用时，Host 统一撤销该 owner 的全部脚本与中间件注册。

### 6.2 Lua 还是 JS

| 维度 | Lua 5.4 | QuickJS / QuickJS-NG |
| --- | --- | --- |
| 构建难度 | 低：纯 C，源文件少，现有 clang + 三个 sysroot 可直接交叉编译 | 中高：需要处理 atomics / bignum / libm / Windows 线程兼容 |
| 体积 | 小（静态库数百 KB 级） | 大（运行时 MB 级） |
| 沙箱 | 天然简单：不打开 `os` / `io` / `package` / `debug` / `ffi` 即可 | 需要额外配置，`eval` 天然存在，GC 与中断处理更复杂 |
| JSON | 不自带，需要内置一个极小的解析器（如 jsmn） | 原生 `JSON` |
| 前端复用 | 无 | 可以复用 JS 工具链 |
| 适合场景 | 限流、头改写、简单鉴权、路径重写 | 需要复用前端逻辑或复杂 JS 生态时 |

**结论：P2 只做 Lua。** JS 用同一套 `KeelScriptApi` 与 `ctx.scripts`，作为独立 capability（`provides: ["js"]`）放到 P3；只有出现明确需求时再做。

### 6.3 能力边界：一个共享引擎，两个调用方

```text
                 ┌──────────────────────────────┐
                 │ Host                          │
                 │  MiddlewareRegistry           │
                 │  ScriptHost（load/list/unload）│
                 └───────────┬──────────────────┘
                             │ invoke(owner, handle, fn)
                             ▼
                 ┌──────────────────────────────┐
                 │ KeelScriptApi（纯 C，共享）     │
                 │  state / module / shared /    │
                 │  outbox / log / metrics       │
                 └───────────▲──────────────────┘
                             │ invoke / post
                 ┌───────────┴──────────────────┐
                 │ 原生插件 Worker               │
                 │  ctx.scripts.*                │
                 └──────────────────────────────┘
```

- `keel-plugin-lua` 是 `kind: capability` 包，`provides: ["lua"]`。
- Host 像打开 database 能力一样打开它，把 `KeelScriptApi` 指针挂到 `KeelHostApi`：

```c
typedef struct KeelHostApi {
    /* ...existing fields... */
    const KeelScriptApi *script_lua;  /* 未安装 lua 能力时为 NULL */
    const KeelScriptApi *script_js;   /* P2 为 NULL */
} KeelHostApi;
```

- 插件 `requires: ["lua"]`；Host 在启动插件前确保 `script_lua` 非空，否则拒绝启用并给出清晰错误。
- 同一脚本的标识是 `(owner 插件 id, script 名称, generation)`；Host 与插件都通过同一个 C 函数表操作它。
- Host 调 `invoke` 是为了中间件；插件调 `invoke` 是为了自己的业务逻辑。两条路径都直接进 C，不经过事件泵。

### 6.4 plugin.json

```json
{
  "id": "lolosia.dashboard",
  "version": "0.2.0",
  "requires": ["database", "basic-biz", "lua"],
  "scripts": {
    "runtime": "lua",
    "defaults": [
      {
        "name": "audit",
        "entry": "lua/audit.lua",
        "autoLoad": true,
        "middleware": {
          "phase": "preRoute",
          "scope": "owner",
          "order": 500,
          "onError": "continue"
        }
      }
    ]
  }
}
```

- `scripts.runtime` 默认 `lua`；P3 可写 `js`。
- `defaults[].autoLoad = false` 表示只随包分发、不默认装载；插件可以运行时再 `load`。
- `defaults[].middleware` 可选；有 `middleware` 时 Host 在装载后直接注册。
- `lua/**` 下的全部 `.lua` 文件都登记为模块，供 `require` 使用；只有 `defaults` 里的 `entry` 是入口脚本。
- `requires` 必须包含 `lua`；没有能力包时 Host 拒绝启用，不进入半可用状态。

schema 变更（[plugin.schema.json](../keel-api/src/commonMain/resources/keel/plugin.schema.json)）：

- 新增 `scripts` 对象：`runtime`、`defaults[]`。
- `defaults[]` 字段：`name`、`entry`、`autoLoad`、`middleware`。
- `kind` 保持 `native` / `capability`，不新增 `script`。

### 6.5 插件 API：`ctx.scripts`

```kotlin
interface Scripts {
    suspend fun load(
        name: String,
        source: String,
        runtime: ScriptRuntime = ScriptRuntime.LUA,
        options: ScriptOptions = ScriptOptions(),
    ): ScriptHandle

    suspend fun loadResource(
        name: String,
        path: String,                 // 相对插件资源根，如 "lua/audit.lua"
        runtime: ScriptRuntime = ScriptRuntime.LUA,
        options: ScriptOptions = ScriptOptions(),
    ): ScriptHandle

    suspend fun loadModule(name: String, source: String)

    suspend fun list(): List<ScriptInfo>

    suspend fun unload(handle: ScriptHandle)

    /** 通用调用：中间件之外的业务逻辑也走这里。 */
    suspend fun invoke(
        handle: ScriptHandle,
        function: String = "handle",
        args: JsonElement? = null,
    ): JsonElement?

    suspend fun registerMiddleware(handle: ScriptHandle, spec: MiddlewareSpec)
    suspend fun unregisterMiddleware(handle: ScriptHandle)

    /** 脚本 → 插件 / 其他插件；投递到 C outbox，由 Host 转发。 */
    fun post(handle: ScriptHandle, target: String, channel: String, payload: JsonElement?)
}
```

`ScriptInfo` 至少包含：

```kotlin
data class ScriptInfo(
    val handle: ScriptHandle,
    val name: String,
    val runtime: ScriptRuntime,
    val generation: Long,
    val sizeBytes: Int,
    val loadedAtMs: Long,
    val autoLoad: Boolean,
    val middlewares: List<MiddlewareSpec>,
)
```

语义：

- `load` / `loadResource` / `loadModule` / `list` / `unload` / `registerMiddleware` / `unregisterMiddleware` **走 Host 请求**；Host 校验 owner、维护中间件表、更新 `HostStats.scripts`。
- `invoke` **直接调用 C 函数表**；`suspend` 实现会切到 `ctx.dispatchers.compute`，避免阻塞插件 Worker 的事件泵。
- `post` 只写 C outbox，不等待；Host 定时 drain。
- `ScriptHandle` 对插件是不透明值；owner 由 Host 绑定，插件不能操作别人的脚本。
- `list()` 返回当前 owner 的脚本：`handle`、名称、runtime、generation、大小、装载时间、`autoLoad`、关联的中间件。
- `unload` 先移除该脚本的中间件注册，再让 C 引擎标记卸载；在途调用用旧 generation 完成。
- 插件可以卸载 `defaults` 里的脚本；也可以装载不在 `defaults` 里的脚本。
- Host 在 `onEnable` 之前装载 `autoLoad` 的默认脚本；插件若不想要某个默认脚本，在 `onEnable` 里 `unload`，或直接把该条改成 `autoLoad: false`。

`PluginContext` 增加：

```kotlin
val scripts: Scripts
```

### 6.6 `require` 与模块

- Host 在插件启用时扫描插件资源根下的 `lua/**/*.lua`，按相对路径登记为模块：
  - `lua/util.lua` → `require("util")`
  - `lua/lib/http.lua` → `require("lib.http")`
  - `lua/lib/init.lua` → `require("lib")`
- 模块源来自插件包资源，不读真实文件系统；`package.path` 不生效。
- 每个 Lua state 有自己的 `package.loaded`；模块代码在不同线程的 state 里各加载一次。
- 运行时新增模块用 `ctx.scripts.loadModule(name, source)`；同样登记到 owner 的模块表。
- 跨插件 import 不在 P2：如果以后需要，必须先在 `plugin.json.scripts.dependencies` 声明，Host 以 `@pluginId/module` 前缀登记，避免隐式耦合。

### 6.7 C ABI

新增 `keel-abi/src/nativeCpp/keel_script.h`：

```c
typedef struct KeelScriptApi {
    uint32_t abi_version;
    uint32_t struct_size;

    KeelStatus (*load_script)(void *instance, const char *owner,
                              const char *name, const char *source,
                              uint32_t source_len, uint64_t *out_handle);

    KeelStatus (*load_module)(void *instance, const char *owner,
                              const char *name, const char *source,
                              uint32_t source_len);

    KeelStatus (*unload_script)(void *instance, const char *owner,
                                uint64_t handle);

    KeelStatus (*list_scripts)(void *instance, const char *owner,
                               char **out_json, uint32_t *out_len);

    KeelStatus (*invoke)(void *instance, const char *owner, uint64_t handle,
                         const char *function,
                         const char *args_json, uint32_t args_len,
                         char **out_json, uint32_t *out_len);

    KeelStatus (*post)(void *instance, const char *owner, uint64_t handle,
                       const char *target, const char *channel,
                       const char *payload_json, uint32_t payload_len);

    KeelStatus (*poll_outbox)(void *instance, char **out_json, uint32_t *out_len);
    KeelStatus (*drain_logs)(void *instance, char **out_json, uint32_t *out_len);
    KeelStatus (*stats)(void *instance, const char *owner,
                        char **out_json, uint32_t *out_len);

    void (*free_result)(char *json);
} KeelScriptApi;
```

约束：

- `invoke` 同步执行，调用方是 Host 的脚本 dispatcher 或插件的 compute 线程；C 不创建线程。
- 入参 / 出参都是受限 JSON；大 body 不进 JSON，脚本默认读不到 body。
- `out_json` 由能力包分配，调用方用 `free_result` 归还，保证同一 CRT。
- `owner` 必须是脚本的 owner；Host 传真实插件 id，插件从 `ctx.metadata.id` 取。能力包按 owner 隔离，防止误用；插件本身是受信代码，这不是安全边界。
- `poll_outbox` / `drain_logs` / `stats` 只由 Host 调用；插件不接触全局 outbox。
- 脚本线程不回调 Kotlin：日志、指标、消息都先写 C 内部结构，由 Host drain。
- `KeelCapabilityDescriptor` 不改；`KeelScriptApi` 自带 `abi_version` / `struct_size`。
- `open` 的 config 由 Host 传入脚本配额（单脚本源码上限、模块数、单 state 内存、默认超时、outbox 上限），能力包发现 `config_size` 不匹配时返回 `KEEL_ERR_UNSUPPORTED`。

### 6.8 执行与线程

- **没有脚本专用线程时，脚本在调用方线程执行**：
  - Host 中间件：`ScriptDispatcher`（固定大小，默认 2 / 4）里调用 `invoke`，不阻塞 Ktor。
  - 插件：`ctx.scripts.invoke` 是 `suspend`，实现切到 `ctx.dispatchers.compute`，不阻塞 Worker 事件泵。
- Lua state 按 **OS 线程 + 脚本** 惰性创建（C 侧 TLS）；同一脚本在不同线程有独立全局变量。跨线程状态用 `shared`。
- 超时：`lua_sethook` 按指令数检查；超时抛错并销毁该线程的 state，下次调用重建。
- 内存：自定义 `lua_Alloc` 设上限；超限返回错误并重建 state。
- `load` 更新源码表与 generation；各线程下次 `invoke` 时懒加载新版本。
- 在途调用继续用旧 generation；新调用用新 handle。
- 没有任何脚本 / 中间件时，Host 与插件路径都不进入 C 引擎。

### 6.9 沙箱与配额

Lua 入口约定：

```lua
-- 中间件
function handle(req)
  if req.method == "GET" and req.path == "/api/health" then
    return { action = "continue" }
  end
  return { action = "respond", status = 403, body = "forbidden" }
end

-- 业务调用：ctx.scripts.invoke(handle, "summarize", { ... })
function summarize(args)
  return { text = "..." }
end
```

可用：

| API | 说明 |
| --- | --- |
| `req.method` / `req.path` / `req.query` / `req.headers` | 只读请求元数据（中间件） |
| `req.remote` / `req.userId` / `req.routeId` / `req.pluginId` / `req.traceId` | 只读上下文；ingress 阶段 userId / routeId 为空 |
| `require(name)` | 从 owner 的模块表加载，不访问文件系统 |
| `return { action = "continue" }` | 继续 |
| `return { action = "respond", status, headers, body }` | 短路 |
| `msg.post(target, channel, payload)` | 投递到 C outbox，由 Host 转发 |
| `log.info` / `log.warn` / `log.error` | 写入 C 环形缓冲，由 Host drain |
| `metrics.inc(name, delta)` | 当前脚本的本地计数，Host 汇总 |
| `shared.incr(key, ttl_seconds)` / `shared.get` / `shared.set` | 同一 owner 内跨线程共享，带 TTL；用于限流 |

不提供：`os`、`io`、`package`、`debug`、`ffi`、网络、文件系统。`coroutine`、`table`、`string`、`math`、`utf8` 可用。

默认配额（可配）：

- 单脚本源码 ≤ 256 KiB；单插件模块数 ≤ 64。
- 单 state 内存 ≤ 8 MiB。
- 单次调用超时 ≤ 5 ms（中间件默认），业务调用可配到 50 ms。
- 入参 JSON ≤ 32 KiB；返回值 / 消息 ≤ 16 KiB。
- 单 owner 的 outbox 队列有上限，满时丢弃并计数。

### 6.10 postmsg

Lua 侧：

```lua
msg.post("owner", "audit.hit", { path = req.path })
msg.post("lolosia.dashboard", "refresh", {})
```

- `target = "owner"`：发给 owner 插件；`target = "<plugin-id>"`：发给其他插件；`target = "host"`：保留给 Host 日志 / 事件。
- P2 的 `target` 是插件 manifest id；Lua 想找另一个 Lua 脚本，先发给它的 owner 插件，由插件决定是否再 `invoke` 目标脚本。
- C 把 `{owner, target, channel, payload}` 放进 outbox。
- Host 每 100 ms drain 一次，转成：

```kotlin
Message(
    target = resolvedTarget,
    channel = "lua/$scriptName/$channel",
    payload = payloadBytes,
    source = ownerPluginId,   // Host 填写
)
```

- 通过 `ctx.server.messenger.post` 投递；目标未启用 / 队列满时丢弃并告警（at-most-once）。
- 原生插件 → 脚本：用 `ctx.scripts.invoke(handle, "on_message", args)`；P2 不提供异步 mailbox。
- P2 不提供 Lua 的同步 request/reply；需要应答时由插件在 `onMessage` 里反向 `invoke`，或后续加 `msg.request`。

### 6.11 中间件集成

- `defaults[].middleware` 或 `ctx.scripts.registerMiddleware(handle, spec)` 注册。
- Host 存 `MiddlewareRegistration(ownerPluginId, scriptHandle, phase, scope, order, onError)`。
- 请求命中时：
  - `scope=owner`：`RouteMatch.pluginId == ownerPluginId` 才调用。
  - `scope=prefix`：path 前缀命中才调用。
  - `scope=global`：全部调用。
- Host 在 `ScriptDispatcher` 上调用 `invoke(owner, handle, "handle", requestJson)`；结果转成 `MiddlewareResult`。
- 脚本卸载时先移除它的中间件注册；插件停用 / 卸载时移除该 owner 的全部注册并 unload 脚本。
- 在途请求用旧 generation 完成；新请求不再进入已卸载的脚本。
- 脚本可以声明 `global`，即影响所有插件的请求；它仍然是某个插件的资源，owner 只决定生命周期、消息来源与配额。

### 6.12 生命周期与热更新

启用：

```text
扫描插件包 lua/**
  → load_module(owner, ...) 登记模块
  → 对 defaults 里 autoLoad 的脚本 load_script(owner, ...)
  → 有 middleware 的直接注册
  → 插件 onEnable
```

运行期：

- 插件 `load` / `loadResource` / `unload` / `list`。
- 插件可以卸载默认脚本；Host 从注册表移除对应中间件。

停用 / 卸载：

- Host 先移除该 owner 的中间件注册，再 `unload_script` 全部脚本。
- C 引擎标记删除；在途调用结束前保留 state。
- outbox 中该 owner 的未发送消息丢弃。

热更新：

- 源码 hash 进入 generation；文件变化 → 新 generation。
- 在途调用用旧 generation；新调用用新 handle；`list` 返回当前 handle。
- 新版本加载失败时保留旧版本并告警。

### 6.13 验收

- 原生插件资源根下放 `lua/audit.lua` + `defaults` 能自动装载；`ctx.scripts.list()` 能看到。
- `require("lib.util")` 正常工作，且脚本无法读真实文件系统。
- `ctx.scripts.invoke(handle, "summarize", args)` 返回 JSON；同一脚本多线程调用不串全局变量。
- `scope=owner` 只拦自己的路由；`scope=global` 拦所有请求；`prefix` 只拦指定前缀。
- Lua `msg.post("owner", ...)` 能在插件 `onMessage` 收到，`source` 是 owner 插件 id，`channel` 带脚本名。
- Lua `msg.post("other-plugin", ...)` 能在另一个插件收到；目标缺失时丢弃并告警。
- 死循环在超时内被中断，Host 与插件继续服务；超时后该线程的 state 重建。
- `ctx.scripts.unload` 后中间件立即失效，脚本从 `list` 消失。
- 插件停用 / 卸载后，脚本、模块、中间件、outbox 全部清理。
- dashboard 能看到脚本调用数、错误数、超时数。

---

## 7. P3：JS（可选）

- 独立 capability 包 `keel-plugin-quickjs`（`provides: ["js"]`），接口与 Lua 完全一致。
- Host 把第二个函数表挂到 `KeelHostApi.script_js`；`ctx.scripts` 按 `runtime` 选择。
- `plugin.json.scripts.runtime = "js"` 或单脚本覆盖；其余流程不变。
- 沙箱边界相同：不暴露 `os` / `std` / 文件 / 网络；`JS_SetMemoryLimit` + interrupt handler 做上限。
- 只有出现“复用前端 JS 逻辑”或“Lua 生态不够”的明确需求时再做。

---

## 8. 实施顺序

| 阶段 | 内容 | 依赖 | 完成标准 |
| --- | --- | --- | --- |
| P0 | HostStats 数据模型、采集点、`STATS_SNAPSHOT` / `STATS_SERIES`、填充 `remoteAddress` / `traceId`、dashboard 对接 | 无 | dashboard 的 status / overview / system 不再依赖空值；有请求后 topIps / origins 非空 |
| P1 | `MiddlewareRegistry` + 内置中间件 + 插件指标汇总（`METRICS_COLLECT`） | P0 | 全局 / prefix / owner 中间件可短路、可熔断；cache / token 指标可由插件上报 |
| P2 | 通用 capability SPI 重构、Lua capability、`ctx.scripts`、模块扫描 / `require`、postmsg drain、脚本中间件、热更新 | P1 | 插件内嵌 Lua 可加载 / 调用 / 卸载；owner / global / prefix 中间件；postmsg 与反向 invoke 验证通过 |
| P3 | QuickJS capability | P2 | 同一份插件脚本配置切到 `runtime=js` 即可运行 |
| P4 | 跨插件脚本依赖、Lua 同步 request/reply、egress body 改写、WASM / 独立进程隔离 | P2/P3 | 按需推进，不在本方案内承诺 |

P1 的内置中间件建议先做两个最小的：响应头改写、按 IP / 路径的令牌桶限流。它们用来验证注册表、顺序、熔断和观测，不替代后续 Lua 的通用策略。

---

## 9. 文件改动清单

### keel-api

- `src/commonMain/kotlin/moe/lolosia/keel/api/PluginContext.kt`：新增 `val scripts: Scripts`。
- `src/commonMain/kotlin/moe/lolosia/keel/api/scripts/Scripts.kt`（新）：`Scripts`、`ScriptHandle`、`ScriptInfo`、`ScriptOptions`、`ScriptRuntime`、`MiddlewareSpec`。
- `src/commonMain/kotlin/moe/lolosia/keel/api/host/HostSubjects.kt`：新增 `SCRIPT_LOAD`、`SCRIPT_LOAD_MODULE`、`SCRIPT_LIST`、`SCRIPT_UNLOAD`、`SCRIPT_MIDDLEWARE_REGISTER`、`SCRIPT_MIDDLEWARE_UNREGISTER`。
- `src/commonMain/resources/keel/plugin.schema.json`：新增 `scripts` 对象。
- `src/nativeMain/.../worker/PluginScripts.kt`（新）：`ctx.scripts` 的 C 调用实现。
- `src/nativeMain/.../worker/PluginWorker.kt` / `WorkerDispatcher.kt`：处理脚本生命周期请求。

### keel-host

- `capability/HostCapabilities.kt`：从 database 专用泛化为通用 capability 注册表；database 行为不变。
- `capability/ScriptCapability.kt`（新）：`dlopen` / `KeelScriptApi` 校验 / 生命周期。
- `script/ScriptHost.kt`（新）：脚本生命周期权威（load/list/unload/中间件绑定）。
- `script/ScriptDispatcher.kt`（新）：中间件脚本的固定线程池。
- `script/ScriptOutbox.kt`（新）：定时 drain `poll_outbox` / `drain_logs`，转发到 `Messenger` / `Log`。
- `script/ScriptDefaults.kt`（新）：读取 `plugin.json.scripts`，扫描 `lua/**`，装载默认脚本。
- `middleware/ScriptMiddleware.kt`（新）：把 `MiddlewareRegistration` 转成 C `invoke`。
- `HostAbi.kt`：新增 `setHostScript(lua, js)`，把函数表挂到 `KeelHostApi`。
- `HostHttp.kt`：P0 采集 + P1 中间件接入点。
- `HostMetrics.kt`：扩展为快照 + 时间序列 + Top IP / Host。

### keel-abi

- `src/nativeCpp/keel_script.h`（新）：`KeelScriptApi`。
- `src/nativeCpp/keel_abi.h`：`KeelHostApi` 追加 `script_lua` / `script_js`；导出符号不变。
- cinterop def：包含新头文件，只导出 `keel_capability_entry`。

### keel-thirdparty

- `manifest.json`：新增 `lua`（5.4.x，静态库，三目标）。
- `gradle/lua.gradle.kts`（新）：交叉编译 Lua 源码，排除 `lua.c` / `luac.c`，不链接 readline。
- `build.gradle.kts`：`compileAll` 增加 Lua。

### 新构建

- `keel-plugin-lua/`：纯 C shim（`keel_capability_entry` + `KeelScriptApi` 实现 + jsmn + 模块表 + shared / outbox / log 环形缓冲），产出 `.keel`，`kind: capability`，`provides: ["lua"]`。
- 根 `settings.gradle.kts` / `build.gradle.kts`：加入该构建与 `publishableBuilds`。

### lolosia-keel-plugins

- `lolosia-dashboard`：消费 `ctx.hostStats()` / `ctx.hostSeries()`，填 `status` / `overview` / `metrics` / `uptime`；补磁盘容量采集与按分钟落库。
- 可选示例：在 dashboard 或一个新插件的资源根下放 `lua/` 目录，验证默认装载、`require`、postmsg 与 `scope=owner` 中间件。

---

## 10. 风险与开放问题

1. **阻塞调用与调度器容量**：`invoke` 是同步的；Host 中间件必须走 `ScriptDispatcher`，插件必须用 `ctx.dispatchers.compute`。慢脚本会占满脚本线程，需要超时与熔断兜底。
2. **每线程独立全局变量**：同一脚本在不同线程的 Lua 全局不共享；限流这类状态必须用 `shared`。文档与示例要写清楚。
3. **postmsg 是异步且 at-most-once**：Host 按 100 ms drain；目标未启用 / 队列满会丢弃。P2 没有 Lua 同步 request/reply。
4. **跨插件 `require`**：P2 不支持隐式跨插件模块；需要时先声明 `scripts.dependencies`，由 Host 以 `@plugin/module` 前缀登记。
5. **卸载与在途调用**：`unload` 只标记删除，在途调用用旧 generation 完成；state 的最终回收依赖线程退出或下次调用，需要明确内存上限。
6. **全局脚本的信任级别**：`scope=global` 能影响所有请求。是否增加 `scripts.allowGlobal`（默认关闭）或签名校验，需要拍板。
7. **capability 崩溃**：Lua/JS 是进程内 C 引擎，脚本超时 / 内存超限能被拦截，但引擎自身 bug 仍可能带崩 Host；不可信逻辑留给 P4 的 WASM / 独立进程。
8. **ABI 追加**：`KeelHostApi` 新增 `script_lua` / `script_js` 属于 append-only；插件要检查 `struct_size`，Host / 插件的 `keel-abi` 版本必须一起发布。
9. **模块扫描与源码上限**：启用时扫描 `lua/**` 会一次性读取源文件；需要单文件 / 单插件上限，避免恶意包拖慢启动。
10. **插件停用清理**：中间件注册、脚本 state、模块表、outbox、日志 / 指标环形缓冲都要按 owner 清理；漏掉任何一个都会造成跨插件残留。
11. **观测数据隐私**：Top IP / Host 会暴露访问来源。dashboard 接口在 RBAC 落地前只有登录校验；需要决定是否给 HostStats 增加插件白名单，默认只给哈希或聚合值。
12. **dashboard 持久化**：Host 无状态，dashboard 自己落库；需要决定表结构、保留时长与清理策略（可复用 backend 的 `sys_metric_sample` / `sys_access_stat` 设计）。

---

*本文只确认方向与阶段边界，具体字段与 ABI 在实现时以代码为准；与代码冲突时回头修本文。*
