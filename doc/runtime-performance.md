# 运行时性能：实测、成本拆解与链接模式设想

> 状态：讨论稿。记录阶段 A / A2 落地后的实测数据、成本归因，以及「把插件静态链接进单体 exe」这条
> 性能路线的可行性判断。数据来自 `mingwX64` 开发机，**不是**流水线基准；结论用于定方向，不用于对外宣传。
> 关联：[production-runtime-design.md](production-runtime-design.md)、[abi-design.md](abi-design.md)、
> [codegen-design.md](codegen-design.md)、[plugin-contract-discussion.md](plugin-contract-discussion.md)。

## 0. 口径说明

- 后文所有「总耗时」都是**整批请求跑完的墙钟时间**，不是单请求延迟。
  1000 个请求 588ms 不等于「每个请求 588ms」；单请求服务时间是 2–3ms 量级。
  并发压测时，排在队尾的请求观测到的延迟会接近总耗时，那属于**排队**，不是处理慢。
- 横向对比（Spring WebFlux / Ktor）是**公开评测量级的同机估算**，只用于判断数量级，
  不是在同一台机器、同一份代码上跑出来的。
- 所有百分比都标了基准，读表前先看基准是谁。

## 1. 实测数据（mingwX64，48 长连接）

测试对象：`keel-example-hello` 的 `/api/hello/probe`，纯管道 + 可选 `delay(ms)`，
HTTP keep-alive，无鉴权、无 DB。Host 为 debug 构建。

| 场景 | 请求数 | 总耗时 | 吞吐 | 备注 |
| --- | --- | --- | --- | --- |
| `ms=0` | 1000 | 457 ms | 2188 rps | 纯管道基线 |
| `ms=20` | 1000 | 588 ms | 1700 rps | `peak=48`，handler 确实并行 |
| 串行单请求 | 20 | 55 ms | 2.75 ms/次 | 无限排队时的服务时间 |

其它已验证项：

| 项 | 结果 |
| --- | --- |
| 1000 请求 `probe?ms=20` | 1000 OK / 0 失败，677–689ms，peak=48 |
| 200 请求 `probe?host=true`（每次读 Host 配置） | 200 OK，233–251ms，handler 全部 `onWorkerThread=false` |
| 超 64 在途请求 | Host 日志与客户端均 503「在途请求已达上限」 |
| WorkerOnly 违规（`worker-only` 探针） | 正确抛 `WrongThreadException` |

环境已知限制：Windows 上 Ktor CIO selector 在同时 >64 个 socket 时抛
`WSAWaitForMultipleEvents ... error 87`，与本次改动无关，所以并发度固定用 48。
Linux 不受此限，板子上应能跑满更多连接。

## 2. 成本拆解

把 457ms / 1000 请求拆开，**每请求管道成本约 0.46ms**。这是动态插件模式的吞吐地板。

| 成本项 | 占比（估） | 说明 |
| --- | --- | --- |
| 4 次 JSON 编解码 | ~35% | Host 编码请求 / 解码响应，插件解码请求 / 编码响应 |
| 2 次跨界载荷分配 + 拷贝 | ~20% | `keel_payload_alloc` + `keel_payload_copy` 各一次，方向相反 |
| 两个单线程串行点 | ~30% | `HostPump` 每请求碰两次（转发、回包），插件 Worker 碰一次 |
| Ktor CIO / 客户端 / 其他 | ~15% | 串行单请求 2.75ms 说明 HTTP 引擎侧本身不便宜 |
| Kotlin 业务代码 | <10% | 探针里几乎没有业务逻辑 |

关键判断：**瓶颈在「跨运行时边界」，不在 Kotlin/Native 的计算能力**。
`ms=0` 时 `peak` 只有 2，说明 compute 线程根本不是瓶颈；把 compute 并行度调大不会有收益。

`host=true` 那组额外慢约 0.4ms/请求，原因是 `ctx.server.config.read` 是同步 API，
在 compute 线程上 `runBlocking` 会占住线程；48 并发下核数不够用，排队明显。
这一项是**独立可修的缺陷**，不属于架构成本。

## 3. 横向量级对比（同机估算）

口径：8 vCPU Linux，hello-world JSON，keep-alive，无鉴权 / 无 DB。

| 形态 | 吞吐（估） | 相对 Ktor | 相对 WebFlux | p50 | p99 |
| --- | --- | --- | --- | --- | --- |
| Spring WebFlux | ~60K rps | 133% | 100% | 0.5 ms | 3 ms |
| Ktor (JVM) | ~45K rps | 100% | 75% | 0.7 ms | 4 ms |
| Ktor Native 单体（估） | ~25–35K rps | 55–78% | 42–58% | 0.8–1.2 ms | 4–6 ms |
| Keel 链接模式（估） | ~15–25K rps | 33–55% | 25–42% | 1–1.5 ms | 6–10 ms |
| Keel 优化后的动态模式（估） | ~10K rps | ~22% | ~17% | 1.2 ms | 10 ms |
| Keel 当前（实测折算） | ~2.5K rps | 5.6% | 4.2% | 2.5 ms | 20 ms |

`Keel 当前` 的折算方式：mingwX64 实测 2.2K rps，按 Linux CIO + wrk 通常高 1.5–2.5 倍，取 2.5K。
`Keel 优化后` 假设 HTTP 信封换 CBOR、序列化直写 payload、Host 泵分片，理论提升 3–4 倍。

这个对比天然不完全公平：WebFlux / Ktor 的 hello-world 是同进程直调，Keel 是
「Host 运行时 + 独立插件运行时 + ABI 边界 + 插件清单」。更合理的同类参照是
「WebFlux + 独立插件进程 + IPC」，那一档的损耗通常也是数量级的。

## 4. 三条优化路线

### 4.1 路线一：留在动态模式，削边界成本

| 项 | 做法 | 预估收益 |
| --- | --- | --- |
| 序列化 | HTTP 路由信封换 CBOR / Protobuf，热路径不再用 JSON | 1.5–2× |
| 载荷 | 直接写进 `keel_payload_alloc` 的 buffer，去掉中间 `ByteArray` | 1.2–1.3× |
| 泵 | Host reactor + 按 source 分片的有界执行器 | 1.3–1.5× |
| 配置读 | 改 suspend 或请求级快照，避免 compute 线程 `runBlocking` | 修掉 `host=true` 的额外开销 |

合计约 3–4 倍，到 ~10K rps。**不改变产品形态**，第三方插件、可替换能力、热安装全部保留。
这是默认应走的路。

注意：Host 的配置 / 存储 / 共享对象注册表目前都没有锁，把 handler 挪到多线程前必须先加锁，
否则分片执行器会引入数据竞争。这一项单独一轮做。

### 4.2 路线二：链接模式（klib 静态链接，直通）

设想：发布时 Maven 工件额外带 klib，用户在自己的构建里 `include` 插件，
最终链接成一个单体 exe。原本走事件泵的部分改为**同运行时直调**。

```text
动态模式：HTTP → Host → C 队列 → 插件 Worker → compute → 回包 → Host → HTTP
链接模式：HTTP → Host →（同运行时）插件 handler → HTTP
```

理论上吞吐提升到 15–25K rps（约现在的 6–10 倍），p50 降到 1–1.5ms。
新的天花板会变成 **Ktor CIO native 单体本身**，而不是 Keel 的泵。

需要改的东西：

1. **KSP 双后端**：`@PublicApi` 在动态模式生成代理 + 句柄，在链接模式生成直接接口调用；
   `keel.runtime.mode = LINKED` 决定生成哪一套。
2. **`ctx` 双实现**：直通版（本地对象）与 HostLink broker 版，同一 `PluginContext` 接口。
3. **资源打包**：`ctx.classpath` 从 `.keel` zip 变成编译期嵌入的资源表；
   `ctx.materialize` 仍然保留。
4. **生命周期**：插件 `onEnable` / `onDisable` 直接调用，不再有 Worker 线程与 ABI 入口。
5. **路由注册**：`@Controller` 走同一条 KSP 路由表生成路径，不经 `keel_event` 注册。

### 4.3 路线三：混合模式

第一方、可信、性能敏感的插件走链接模式；第三方插件仍以 `.keel` 动态加载。
技术上可行（两套 `PluginContext` 并存，按插件来源选择），但「一次调用走哪条路径」
会让调试、日志、权限判定都变复杂。建议作为第二步，不要一开始就做。

## 5. 链接模式的代价

| 方面 | 影响 |
| --- | --- |
| klib 不是稳定 ABI | 跨编译器版本不保证兼容；所有插件基本必须同一 Kotlin 版本编译 |
| 依赖冲突 | K/N 没有 classloader 隔离，同一库不同版本只能在链接期报错或强制统一 |
| 分发形态 | 用户必须在自己构建里链接插件，不能发版后丢一个 `.keel` 进去；失去 drop-in 安装与单插件重启 |
| 隔离 | 崩溃、死循环、内存泄漏、GC 压力全部影响整个进程；权限沙箱与缓存目录还在，运行时隔离没了 |
| 构建 | 全量静态链接，二进制变大、增量构建变慢，whole-program 链接对插件数量敏感 |
| 语义 | 从「插件容器」变成「单体应用」；热替换、按需安装、可替换能力的价值下降 |

## 6. 建议

- 默认仍是 `.keel` 动态模式：第三方插件、可替换能力（rbac）、需要隔离的场景。
- 先把路线一做掉（CBOR / 零拷贝 / 泵分片 / 配置读），这是**无条件收益**。
- 链接模式定位成**可选 release flavor**，只链接第一方可信插件；
  与动态模式共用同一套 `keel-api` 契约与同一份插件源码，差异只在 KSP 生成的后端与打包任务。
- 只有在「确定要交付高性能单文件发行版」时才投入链接模式；否则 3–4 倍已经够用。

## 7. 待确认

1. 链接模式的插件源码是否需要单独的 `linkedMain` 源集，还是靠 `keel.runtime.mode` 在 `nativeMain` 内分支？
   建议：后者，避免插件作者维护两套代码。
2. 统一 Kotlin 版本这条约束，是通过 `keel` Gradle 插件强校验，还是只在文档里声明？
   建议：构建期强校验并在错误信息里给出当前版本。
3. 混合模式下，链接插件调用动态插件（例如第一方业务插件调 rbac）走哪条路径？
   建议：一律经 Host 路由，链接只省掉「调用方在插件侧」的那一次跨界。
4. 链接模式的资源是否继续用 zip 内嵌（只是去掉了动态库），还是生成编译期常量表？
   建议：先保留 zip，读写路径不变，减少变量。
5. 是否需要把本文的估算做成可重复的基准脚本（固定连接数、预热、多次取中位数）？
   建议：等路线一落地后再做，避免基准跑在会变的实现上。
