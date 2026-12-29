# JVM 调试运行时设计（方案 B：独立 ClassLoader + 字节协议）

> 状态：方案，未实现。
> 定位：**仅用于本地开发调试，不用于部署**。Native 仍是发布真源。
> 相关：[AGENTS.md](../AGENTS.md)、[前序讨论.md](前序讨论.md)、[roadmap.md](roadmap.md)、[abi-design.md](abi-design.md)、[runtime-performance.md](runtime-performance.md)。

---

## 0. 摘要

Native 编译 / 链接 / 优化是当前开发回路的主要成本。本方案增加一条 **JVM 调试回路**：

- JVM 只承载 Host + 插件，用于业务逻辑、HTTP、路由、配置、存储、RBAC、AI 等高层功能的快速迭代；
- 每个插件使用**独立 ClassLoader**，加载自己的一份 `keel-api` 与依赖，模拟 Native 下“每个 `.so` 静态链接一份运行时”的隔离；
- Host 与插件之间**不共享 Kotlin 对象**，只通过 `ByteArray` + 数字句柄通信，复用现有 `HostSubjects` / `ServiceWire` / `HttpWire` / `Shared*` 协议；
- `@KeelPluginMain` 改为 `RUNTIME` retention，JVM Host 运行时发现插件类；**不生成 JVM 入口类**，只通过极小的 `keel-abi-jvm` 字节通道与 Host 对接；
- 上游插件可以额外发布 **JVM 调试 jar**（`jvm-debug`）：单独丢进 `plugins/` 即可加载，**不进入 `.keel`**，行为与 `.keel` 一致，供下游插件联调；
- JVM 的普通库 publication 不进入 `publishAll` / 部署工件；`jvm-debug` 调试 jar 作为 Dev 工件随插件发布，但不进入 `.keel`；CI 仍必须编译 Native，防止 ABI 层漂移。

预期效果：

- 改插件业务代码不再触发 K/N 编译与链接；
- JVM 启动秒级，支持 JDWP 断点与方法体 HotSwap；
- 改类结构时丢弃整个 ClassLoader 重载插件，而不是重启整个 Host；
- Native 的 `dlopen`、C ABI、Worker 线程、`StableRef` 语义不变。

---

## 1. 目标与非目标

### 1.1 目标

1. `gradlew -p keel-example-hello keelRunJvm` 能启动 JVM Host 并加载示例插件。
2. 插件的 Controller / Service / DTO / 配置 / 存储 / RBAC / AI 代码与 Native 共享同一份源码。
3. 支持多个插件各自独立 ClassLoader、独立依赖版本、独立 `keel-api` 副本。
4. 支持 JDWP 断点；方法体修改可 HotSwap，类结构修改可整包重载。
5. 上游插件可发布独立的 `jvm-debug.jar`，下游插件把它丢进 `plugins/` 即可参与联调。
6. Native 构建、发布与运行时行为不受影响。

### 1.2 非目标

- 不做 JVM 生产部署、不做 JVM 单文件发行版、不做 JVM launcher。
- 不模拟 C ABI、不保证 JVM 与 Native 的线程 / GC / 性能完全一致。
- 不承诺 JVM 上可运行所有原生能力包（数据库、图片 codec、Windows 控制台等需要 JVM 替代实现或暂不支持）。
- 不把 `commonMain` 变成“什么都能写”的源集；`java.*` 只能出现在 `jvmMain`。

---

## 2. 现状与边界

### 2.1 源码分层统计

按当前源码统计（Kotlin 行数，粗略；按 import / `CPointer` / `@CName` / `memScoped` 分类）：

| 模块 | commonMain | nativeMain | 可上提 common | 必须 Native 或 JVM 双实现 |
|---|---:|---:|---:|---:|
| keel-api | 4.3k | 4.2k | ~0.7k | ~3.5k（worker / ABI / debug socket） |
| keel-host | 0.6k | 8.7k | ~7k | ~1.7k（HostPump / HostAbi / loader / posix / console） |
| keel-orm | 0 | 1.3k | 1.3k | 0，但被 database-api 卡住 |
| keel-database-api | 0 | 0.5k | ~0.15k | ~0.35k（C 指针 ABI） |
| keel-classpath | 0.2k | 0.4k | ~0.25k | ~0.15k（zip / file） |
| keel-image | 1.3k | 0.4k | 0 | 0.4k（codec） |
| basic-biz | 0.5k | 1.4k | ~1.3k | ~0.1k（BCrypt） |
| basic-rbac | 0.2k | 0.8k | 0.8k | 0 |
| plugin-ai | 1.2k | 0.5k | ~0.45k | ~0.05k（env / HTTP engine） |
| plugin-image | 0.4k | 1.2k | ~1.0k | ~0.2k（ImageFs） |

结论：

- 高层 API 已经在 `commonMain`：`PluginContext`、`KeelServer`、`HostLink`、`Routes`、`Config`、`Storage`、`Resources`、`EventBus`、`Messenger` 都是接口，平台无关。
- `keel-host` 的 `nativeMain` 里约 7k 行是 Ktor / HTTP / SSE / 路由 / 存储 / 配置 / 日志等可移植代码。例如 `HostHttp.kt` 的 631 行只 import 了 5 个 ABI 常量。
- 真正的 Native 边界集中在：`PluginWorker`、`HostPump`、`HostAbi`、`PluginLoader`、`NativeLibrary`、`capability` 加载、`Watchdog`、`Console`、`FileMeta`、`DebugSocket`。
- `basic-rbac` 与 `keel-orm` 是纯 Kotlin；`basic-biz` 只有 `BCrypt.kt` 依赖 cinterop；`plugin-ai` 只有 env 与 HTTP 引擎依赖平台（JVM actual 放 P2 处理）。

### 2.2 关键阻塞

1. **`keel-database-api` 是指针 ABI**：`KeelDatabase` 直接持有 `CPointer<KeelDbApi>`，`keel-orm` 无法上提。JVM 阶段要么先抽 common DB SPI + JDBC，要么暂不支持 ORM 插件。
2. **`keel-api` 的 `nativeMain` 是 ABI Worker 运行时**：不是“可平移代码”，而是需要 JVM 平行实现。
3. **KSP 的 C 入口是 Native 专用**：`keel-plugin-ksp` 生成 `@CName("keel_plugin_worker_main")` 的 C 入口；JVM **不需要第二个入口生成器**，改为运行时发现插件类。
4. **`KeelPluginMain` 目前是 `BINARY` retention**：JVM 不能运行时扫描注解。方案是改为 `RUNTIME`，或用 `plugin.json.mainClass` 显式指定；Native KSP 在编译期仍可正常工作。
5. **`Log.site()` 目前只由 Native 编译器插件改写**：JVM 需要把 `keel-logger-compiler-plugin` 扩展到 JVM 编译（IR 插桩），否则调用点为空。
6. **`Debug` / `DebugSocket` 是 Native 专用**：JVM 用 JDWP 替代，Keel 自己的断点 / 位置表不可用。

---

## 3. 总体架构

### 3.1 进程与 ClassLoader

```text
┌─────────────────────────────────────────────────────────────┐
│ Host JVM 进程                                                │
│                                                             │
│  App ClassLoader（parent-first 白名单）                      │
│   ├─ keel-abi-jvm（极小的跨 loader ABI）                    │
│   ├─ keel-host（JVM 版）                                     │
│   ├─ keel-api（Host 自己的一份）                              │
│   ├─ Ktor / kaml / kotlinx（Host 依赖）                       │
│   └─ JvmPump / JvmPluginManager                              │
│                                                             │
│  PluginClassLoader A（child-first）                          │
│   ├─ plugin A 的 classes / resources                         │
│   ├─ keel-api（插件自己的一份）                               │
│   ├─ kotlinx / Ktor client / 第三方依赖                      │
│   └─ 各 *-api 契约（插件自己的一份）                          │
│                                                             │
│  PluginClassLoader B（child-first）                          │
│   └─ ...                                                    │
└─────────────────────────────────────────────────────────────┘
```

这个结构刻意对应 Native 的模型：

| Native | JVM（方案 B） |
|---|---|
| 每个 `.so` 静态链接一份 `keel-api` | 每个 PluginClassLoader 加载一份 `keel-api` |
| `dlopen` / `dlsym` | `Class.forName` + 反射调用一次 `JvmPluginWorker.enterJvm` |
| C ABI + 不透明指针 | `ByteArray` + `Long` 句柄表 |
| 每插件专属 Worker 线程 | 每插件专属 `Thread` |
| Host / 插件不共享 Kotlin 对象 | Host / 插件不共享 Kotlin 对象（只有 `keel-abi-jvm`） |
| `dlclose` 不安全 | 可以关闭 ClassLoader，但线程 / 静态引用仍可能泄漏；调试期允许重启 |

### 3.2 启动时序

1. Host 扫描开发清单目录（`build/keel-dev/plugins/<id>/plugin.json`）。
2. 读取 `mainClass`（可选）、`protocolVersion`、`pluginId`、依赖 classpath。
3. 为插件创建专属 Worker `Thread`。
4. 创建 `PluginClassLoader`，父加载器是 Host App ClassLoader。
5. 在该 ClassLoader 中定位 `@KeelPluginMain` 类（优先 `plugin.json.mainClass`，否则扫描），并加载同包的 `KeelPluginRoutes` / `KeelPluginPublicApi` / `KeelPluginInjector`。
6. 在 Worker 线程上反射调用插件侧的 `JvmPluginWorker.enterJvm(bridge, mainClass, routes, publicApi, injector)`；插件完成初始化、读取元信息、执行 `onLoad` / `onEnable`。
7. 插件回 `COMPLETE`；Host 标记 enabled，开始转发 HTTP / SSE / 日志 / 配置 / 存储事件。
8. 停机：`onDisable` → 停止 Worker → 关闭队列 → `ClassLoader.close()` → 记录泄漏。

### 3.3 事件与协议

复用现有协议，不另造一套：

- `HostSubjects` / `KEEL_SUBJECT_*`：事件主题；
- `ServiceWire`：CBOR / JSON 编解码；
- `HttpWire` / `HttpStreamWire` / `WsWire`；
- `Shared*`（`SharedCall` / `SharedStreamRef` / `SharedHandleReply` 等）。

事件 envelope：

```kotlin
class JvmEvent(
    val type: Int,          // START / TASK / COMPLETE / LOG / ...
    val subject: Long,      // HostSubjects 或 KEEL_SUBJECT_*
    val correlation: Long,  // 请求 / 应答配对
    val payload: ByteArray, // ServiceWire / HttpWire 编码
)
```

与 Native 的差异只有“载体”：

- Native：C queue + `KeelEvent` 头 + 指针；
- JVM：`LinkedBlockingQueue<JvmEvent>` + `ByteArray`。

**协议版本**：`plugin.json` 增加 `protocolVersion`，启动握手时校验；Host 与插件的 `keel-api` 版本可以不同，但协议版本必须兼容。

---

## 4. ClassLoader 与依赖策略

### 4.1 parent-first / child-first

| 包前缀 | 策略 | 原因 |
|---|---|---|
| `java.*` / `javax.*` / `jdk.*` | parent-first | JDK 类 |
| `kotlin.*` | parent-first | 共享 stdlib，避免 `Unit` / `Intrinsics` 类身份分裂 |
| `moe.lolosia.keel.abi.jvm.*` | parent-first | Host 与插件唯一的共享 ABI |
| `moe.lolosia.keel.*`（其余） | child-first | 每个插件一份 `keel-api` / classpath / 契约 |
| `kotlinx.*` | child-first | 每个插件可带自己的序列化 / 协程版本 |
| 其他（`io.ktor.*`、插件业务依赖） | child-first | 插件私有依赖 |

示意实现：

```kotlin
class PluginClassLoader(
    urls: Array<URL>,
    parent: ClassLoader,
) : URLClassLoader(urls, parent) {

    override fun loadClass(name: String, resolve: Boolean): Class<*> {
        if (isParentFirst(name)) return super.loadClass(name, resolve)
        synchronized(getClassLoadingLock(name)) {
            findLoadedClass(name)?.let { return it }
            return try {
                findClass(name)
            } catch (_: ClassNotFoundException) {
                super.loadClass(name, resolve)
            }
        }
    }

    private fun isParentFirst(name: String): Boolean =
        name.startsWith("java.") ||
            name.startsWith("javax.") ||
            name.startsWith("jdk.") ||
            name.startsWith("kotlin.") ||
            name.startsWith("moe.lolosia.keel.abi.jvm.")
}
```

注意：

- `kotlin.*` 必须 parent-first，否则 `kotlin.Unit`、`kotlin.Intrinsics` 会随插件重复加载，和 Host 共享的 bootstrap 接口产生类身份问题。
- `kotlinx.*` 建议 child-first，保持“每插件一套协程 / 序列化运行时”，与 Native 的每 dll 一套运行时一致。
- 调用插件代码时设置 TCCL（Thread Context ClassLoader）为插件 loader，返回后恢复。

### 4.2 HostBridge ABI（keel-abi-jvm）

新增一个**独立、极小、无依赖**的工件 `keel-abi-jvm`，只放 Host 与插件共享的字节通道：

```kotlin
package moe.lolosia.keel.abi.jvm

/** Host 提供给插件的字节通道；只能使用 JDK 类型与 ByteArray。 */
interface KeelHostBridge {
    /** Host 分配给本插件的模块 id。 */
    val pluginId: Long
    fun post(type: Int, subject: Long, payload: ByteArray)
    fun request(subject: Long, payload: ByteArray): ByteArray
    fun respond(correlation: Long, payload: ByteArray)
    fun fail(correlation: Long, code: Int, message: String)
}

/**
 * Host → 插件的入站句柄，由 `JvmPluginWorker.enterJvm(...)` 返回。
 * `KeelHostBridge` 只覆盖「插件 → Host」，HTTP 等入站事件需要这个反向通道。
 */
interface KeelPluginRuntime {
    fun deliver(type: Int, subject: Long, correlation: Long, status: Int, source: Long, payload: ByteArray)
    fun shutdown()
    fun awaitTermination()
}
```

约束：

- `keel-abi-jvm` 必须 parent-first；插件打包时不得把它打进自己的 jar（或由 loader 强制父加载）。
- 接口签名只能出现 JDK 类型、`ByteArray`、基本类型；不能出现 `PluginContext`、`Plugin`、`Throwable` 等 Kotlin 业务类型。
- `request` 是阻塞语义，只在插件 Worker 线程调用；异步版本由插件侧用协程包装，不进入 ABI。
- **不需要 `KeelPluginBootstrap` 入口接口**：Host 通过反射直接调用插件侧 `keel-api` 的 `JvmPluginWorker.enterJvm(...)`（见 §4.3）。

### 4.3 插件发现与 JVM 入口

`@KeelPluginMain` 改为 `RUNTIME` retention，JVM 运行时可以发现插件类；Native 侧 KSP 仍在编译期读取注解，C 入口生成不变。

JVM **不生成** `KeelPluginWorkerJvm` 入口类，而是由 Host 反射调用插件侧 `keel-api` 的固定入口：

```kotlin
// keel-api jvmMain：固定的 JVM 入口契约
object JvmPluginWorker {
    /** 完成初始化后返回入站句柄；同一 Worker 线程随后调用 `awaitTermination()`。 */
    fun enterJvm(
        bridge: KeelHostBridge,
        mainClassName: String,
        routes: Any?,      // KeelPluginRoutes（可空）
        publicApi: Any?,   // KeelPluginPublicApi（可空）
        injector: Any?,    // KeelPluginInjector（可空）
    ): KeelPluginRuntime
}
```

Host 的每个插件线程：反射调用 `enterJvm` → 拿到 `KeelPluginRuntime` → 调用
`awaitTermination()` 阻塞在事件循环。`enterJvm` 初始化期间 Host 反向投递的事件
（例如插件在 `onEnable` 里发起跨插件调用）由 Host 侧先缓存，`attach` 后按序补发。

Host 固定按 `moe.lolosia.keel.api.worker.JvmPluginWorker`（插件 loader 内的 `keel-api` 副本）查找入口；`routes` / `publicApi` / `injector` 缺失时由 `JvmPluginWorker` 使用空实现。

插件类发现优先级：

1. `plugin.json.mainClass`（推荐）：构建期由 KSP 或 Gradle 写入，避免全量扫描；
2. 注解扫描兜底：用 ASM `ClassReader` 读取 class 文件注解（不初始化类），或 `ClassGraph`；只扫插件自己的 classpath，不扫 Host。

同包固定名注册表由现有 KSP 生成，Host 按名字从插件 loader 加载，缺失时传 `null`：

- `<pkg>.KeelPluginRoutes`（`keel-router-ksp`）
- `<pkg>.KeelPluginPublicApi`（`keel-plugin-ksp`）
- `<pkg>.KeelPluginInjector`（`keel-plugin-ksp`）

`plugin.json` 的开发字段：

```json
{
  "id": "hello",
  "entry": "keel_plugin_worker_main",
  "mainClass": "com.example.hello.HelloPlugin",
  "protocolVersion": 1,
  "lib": {
    "mingwX64": "lib/mingwX64/keel_example_hello.dll",
    "linuxArm64": "lib/linuxArm64/libkeel_example_hello.so",
    "linuxX64": "lib/linuxX64/libkeel_example_hello.so"
  }
}
```

`mainClass` 是可选字段：没有时 JVM 回退到 `entry`（把 `entry` 当作类名），再退到注解扫描。开发模式下不读 `lib`，而是读并列的 `classpath.txt`（见 §8.4）。

当插件来自 `plugins/*.jar`（`jvm-debug`）时，`plugin.json` 从 jar 根读取，`classpath` 就是该 jar 本身，不需要 `classpath.txt`。JVM Host 扫描 `.jar`（以及 `--dev-plugins` 的 classes 目录），Native Host 仍然只扫描 `.keel`；两种包共用同一套 `PluginPackage` / 生命周期 / 事件协议。

`nativeMain` 的 `PluginWorker` 保持不变；JVM 侧新增 `JvmPluginWorker`，避免同一个 `object` 同时承担两套运行时。`@KeelPluginMain` 的 retention 改动是 common 注解的全局改动：Native 二进制只会多保留注解元数据，KSP 与 C 入口生成不受影响。

### 4.4 重复类检测

启动时做三项检查，失败直接拒绝加载：

1. `KeelHostBridge::class.java.classLoader` 必须是 Host App ClassLoader；
2. 插件里的 `PluginContext::class.java.classLoader` 必须**不等于** Host 的 `PluginContext` 类加载器；
3. 插件 classpath 里出现两份 `keel-api` / 两份 bootstrap 时告警或拒绝。

这样可以尽早发现“插件 classpath 里出现两份 `keel-api`”或“bootstrap 被 child-first 加载”的问题。

### 4.5 依赖库矩阵

| 类别 | 例子 | 策略 |
|---|---|---|
| Host 共享 | JDK、`kotlin-stdlib`、`keel-abi-jvm` | parent-first，单一版本 |
| 插件私有 | `keel-api`、`keel-classpath`、`*-api` 契约、`kotlinx.*`、Ktor client、业务库 | child-first，每插件可不同 |
| Native 能力 | SQLite / MariaDB / 图片 codec / BCrypt / zstd | JVM 替代实现或暂不支持，见 §9 |

`jvm-debug` 的 fat jar 里**包含一份** `keel-api`、`keel-classpath`、`kotlinx.*`、Ktor client 与业务依赖；排除 `keel-abi-jvm` 与 `kotlin-stdlib`。包含一份 `keel-api` 是刻意的，对应 Native 每个 dll 静态链接一份运行时；重复检查只拒绝“两份”。

---

## 5. 源码集改造

### 5.1 分层规则

- `commonMain`：契约、DTO、wire、业务逻辑、纯 Kotlin ORM；**禁止** `java.*`、`platform.*`、`CPointer`、`@CName`、`System`、`Thread`、`File`。
- `nativeMain`：C ABI、Worker、`dlopen`、POSIX、控制台、Watchdog、单文件 classpath、`DebugSocket`。
- `jvmMain`：ClassLoader、JVM Pump、Java IO、JDBC、ImageIO、JDWP。

迁移方式：**逐文件上提**，每批上提后跑一次 `gradlew -p <module> build` 与 JVM 编译，避免一次性大迁移。

### 5.2 模块清单

#### keel-classpath

- `Classpath` 接口留在 common。
- `jvmMain` 实现：
  - `ZipClasspath`：`java.util.zip.ZipFile`；
  - `DiskClasspath`：`java.nio.file`；
  - `EmbeddedClasspath`：JVM 无单文件，返回 `null` / 空实现；
  - `RandomAccessFile`：`java.io.RandomAccessFile`。
- `keel-classpath-full` 的 `DefaultClasspathRegistry` 直接上提 common。

#### keel-api

- `commonMain` 保持契约不动。
- 可上提的 worker 辅助类（按依赖顺序逐批）：
  - `PluginConfig`、`PluginStorageImpl`、`PluginServer`、`PluginClasspath`、`PluginResources`、`PluginMessenger`、`PluginConsoleSender`、`PluginLogSource`、`LogSubscriptions`、`HostClasspathClient`；
  - `RequestContextImpl`、`WebSocketContextImpl`（依赖 `HttpWire` / `HostLink`，不依赖指针）；
  - `HttpStreams`、`SharedStreams`、`CallRegistry`、`PublicApiObjects`、`WorkerCalls` 需要先把 `StableRef` 换成“句柄表抽象”，再上提。
- `nativeMain` 保留：`PluginWorker`、`WorkerScheduler`、`NativeLock`、`NativeDispatchers`、`PluginThreads`、`NativePluginLogger`、`Debug*`、`PlatformSymbols.native`。
- `jvmMain` 新增：
  - `JvmPluginWorker.enterJvm(...)` 与事件循环；
  - `JvmPluginContext`、`JvmHostLink`、`JvmDispatchers`、`JvmScheduler`；
  - `JvmPluginLogger`；
  - `JvmDebug`（no-op，JDWP 接管）。
- `Log.site()` 在 JVM 由 `keel-logger-compiler-plugin` 的 IR 改写填充；JVM 只启用 LogSite 改写，`Debug` / `ExceptionTrace` 关闭。

#### keel-host

- 上提 common（约 7k 行）：
  - `HostHttp`、`HostHttpBodies`、`HostHttpSupport`、`HostSitesHttp`、`HostSites`、`HostSse*`、`HostRoutes`、`HostPermissionCatalog`、`HostStorage`、`HostConfigs`、`YamlConfig`、`YamlDocument`、`LogHub`、`HostLogSink`、`HostMetrics`、`HttpLog`、`KtorLogBridge`、`PluginResources`、`PluginPackage*`、`KeelPackageManifest`、`LibraryCache`、`PluginLoader` 的纯逻辑部分。
- 保留 native：
  - `HostPump`、`HostAbi`、`PluginRuntime`、`NativeLibrary`、`package.native`、`PluginFs`、`StoredRequestBody`、`BundleArchiveClasspath`、`HostRequestBodies`；
  - `HostBootstrap`、`Watchdog.native`、`ConsolePrompt`、`HostConsole`、`HostDirs.native`、`LogFile.native`、`LogArchive.native`、`FileMeta`、`FileResource`、`RemoteResource`、`AuthSettings`、`DatabaseSettings`、`DatabaseCapability`、`HostWebSockets`。
- 需要先做的小重构：
  - 把 `HostHttp` 等文件里 import 的 `moe.lolosia.keel.abi.c.KEEL_SUBJECT_*` 换成 common 的 `KeelProtocol` 常量对象；
  - Native 侧仍可用 cinterop 常量，但增加一个编译期 / 单测校验，保证两边数值一致。
- `jvmMain` 新增：
  - `JvmPluginManager`、`JvmPluginHandle`、`JvmPump`、`JvmHostBridgeImpl`；
  - `JvmHostDirs`、`JvmConsole`、`JvmLogFile`、`JvmLogArchive`、`JvmFileMeta`、`JvmFileResource`；
  - `JvmDatabaseCapability`（JDBC）与 `JvmCapabilityLoader`；
  - `JvmMain`（稳定 main class，供 `JavaExec` 使用）。

#### keel-plugin-ksp / keel-router-ksp

- `KeelPluginRoutes`、`KeelPluginPublicApi`、`KeelPluginInjector`、proxy / Key 等产物是纯 Kotlin，可生成到 common 或 jvm。
- `KeelPluginWorker`（C 入口）保持 native。
- **不生成 JVM 入口类**；JVM Host 通过 `plugin.json.mainClass` 或注解扫描 + 固定名注册表反射进入 `JvmPluginWorker.enterJvm`（见 §4.3）。
- 可选：KSP 额外写 `META-INF/keel/plugin-main` 元数据，省掉运行时扫描；这不是入口类。

#### 业务插件

| 插件 | 迁移 |
|---|---|
| basic-rbac | `nativeMain` 全部上提 `commonMain` |
| basic-biz | 除 `crypto/BCrypt.kt` 外全部上提；`BCrypt` 做 expect/actual；`BasicBizSettings` 的 env 用 actual |
| plugin-ai | 除 `AiSettings` 的 env 与 `HttpEngine` 外上提；JVM actual 用 Ktor CIO / OkHttp |
| plugin-image | 业务代码上提；`ImageFs` 做 expect/actual（JVM 用 `java.nio`）；codec 暂用 ImageIO 或先不支持 |
| plugin-console | JVM 不支持，构建时排除 |

#### keel-database-api / keel-orm（第二阶段）

1. 在 `keel-database-api` 抽 `commonMain` 接口：

```kotlin
interface Database : AutoCloseable {
    fun exec(sql: String, params: List<DbValue> = emptyList()): Long
    fun query(sql: String, params: List<DbValue> = emptyList()): QueryResult
    fun <T> transaction(block: (Database) -> T): T
    fun lastInsertId(): Long
    fun ping()
    fun poolStats(): DbPoolStats?
}
```

2. Native 实现保留 C ABI（`NativeDatabase`）；JVM 实现用 JDBC（`JdbcDatabase`）。
3. `DbValue` / `Row` / `QueryResult` 上提 common；Native 指针细节留在 `nativeMain`。
4. `keel-orm` 整体上提 common，方言差异由 `SqlDialect` 处理。
5. 第一阶段不阻塞：JVM 调试可以先只跑不依赖 ORM 的插件。

---

## 6. JVM 运行时实现

### 6.1 Host 侧

- `JvmPluginManager`
  - 扫描 `build/keel-dev/plugins/*/plugin.json`；
  - 维护 `pluginId -> JvmPluginHandle`；
  - 负责 load / enable / disable / unload。
- `JvmPluginHandle`
  - `pluginId`、`metadata`、`loader`、`workerThread`、`inbound` / `outbound` 队列、状态。
- `JvmPump`
  - Host 侧事件循环；从各插件 outbound 队列取事件；
  - 分派 `KEEL_SUBJECT_HTTP`、`KEEL_SUBJECT_LOG`、`KEEL_SUBJECT_CONFIG`、`KEEL_SUBJECT_STORAGE`、`KEEL_SUBJECT_RESOURCE`、`KEEL_SUBJECT_SSE`、WebSocket 等；
  - 反向请求（插件 → Host）通过 `JvmHostBridgeImpl` 进入 Host 服务，回包写回插件 inbound。
- `JvmHostBridgeImpl`
  - 实现 `KeelHostBridge`；
  - `post` 入队，`request` 阻塞等待 correlation，`respond` / `fail` 唤醒。
- Host 服务复用上提后的 `HostHttp`、`HostSites`、`HostSse`、`HostStorage`、`HostConfigs`、`HostRoutes`。
- 停机：
  - 先停 HTTP，再逐个 `onDisable`；
  - 等插件 Worker 退出；
  - `loader.close()`；
  - 记录未退出线程与未释放句柄（调试用途）。

### 6.2 Plugin 侧

- `JvmPluginWorker.enterJvm(bridge, mainClassName, routes, publicApi, injector)`
  - 标记当前线程为 Worker；
  - 通过反射实例化 `mainClassName` 对应的 `@KeelPluginMain` 类；
  - 读取元信息（`HostSubjects.PLUGIN_INFO`）；
  - 构造 `JvmPluginContext`；
  - 执行 `onLoad` / `onEnable`；
  - 进入 `inbound` 队列循环，直到 `DISABLE` / `STOP`。
- `JvmPluginContext`
  - 与 `PluginContextImpl` 对齐：`metadata`、`host`、`server`、`config`、`classpath`、`storage`、`routes`、`resources`、`scheduler`、`dispatchers`、`scope`、`materialize`。
- `JvmHostLink`
  - 基于 `KeelHostBridge` 实现 `post` / `request` / `requestAsync`；
  - `request` 只能在 Worker 线程调用；`requestAsync` 用 `CompletableFuture` + 协程 `suspendCancellableCoroutine` 包装。
- `JvmDispatchers`
  - `worker`：绑定 Worker 线程的单线程 dispatcher；
  - `compute`：`Dispatchers.Default`；
  - `io`：有界 `Dispatchers.IO`；
  - `onWorkerThread`：`Thread.currentThread() === workerThread`。
- `JvmScheduler`
  - 基于 Worker dispatcher 与协程 `delay`；
  - 取消时确保任务不再投递到已关闭的队列。

### 6.3 句柄与流

Native 的 `StableRef` 在 JVM 上换成句柄表：

```kotlin
class HandleTable {
    private val next = AtomicLong(1)
    private val values = ConcurrentHashMap<Long, Any>()

    fun create(value: Any): Long = next.getAndIncrement().also { values[it] = value }
    fun get(id: Long): Any? = values[id]
    fun release(id: Long): Any? = values.remove(id)
}
```

- `RequestContext`、`PublicApi` 远端对象、`HttpStream`、`SharedStream`、`ResourceStream` 都走句柄。
- retain / release 语义与 Native 对齐；归零时向拥有方投递 `DISPOSE`。
- 插件卸载时检查未归零句柄，打印泄漏列表。

### 6.4 HTTP / SSE / WebSocket

- HTTP：
  - Host Ktor 收到请求 → `HttpWire` 编码 → 投递插件 → `PluginRoutes` 分发 → 响应编码回 Host；
  - 大 body / 流式响应用 `streamId` 句柄 + 分块事件。
- SSE：
  - `HostSse` 直接在 Host 侧维护连接；插件通过 `HostSubjects.SSE_BROADCAST` 广播。
- WebSocket：
  - Host 用 Ktor WebSocket 维护连接与帧；
  - 帧事件投递插件，`PluginWebSockets` 回调；
  - 关闭 / 错误与 Native 保持同一组 subject。

### 6.5 日志 / 控制台 / 路径

- 日志：
  - 插件 `JvmPluginLogger` 把日志编码为事件投递给 Host；
  - Host `LogHub` / `HostLogSink` 落文件 / stdout；
  - `Log` 是每个 ClassLoader 一份，互不干扰。
- 控制台：
  - JVM 只提供普通 stdin 行读取（或 IDE 控制台），不做 `ConsolePrompt` 的终端控制；
  - `HostConsole` 的业务命令逻辑上提 common，输入输出走 JVM actual。
- 路径：
  - `HostDirs` 用 `KEEL_DATA_HOME` / `KEEL_CACHE_HOME` + 用户目录；
  - `FileMeta` / `FileResource` 用 `java.nio.file.Files`；
  - 日志文件与归档用 Java IO。

### 6.6 调试

- 启动参数：

```text
-agentlib:jdwp=transport=dt_socket,server=y,suspend=n,address=*:5005
```

- IDE 使用 Remote JVM Debug 连接。
- `KEEL_DEBUG_PORT` / `Debug.attach` 在 JVM 上忽略；`Debug.poll` no-op。
- `Log.site()` 由 `keel-logger-compiler-plugin` 在 JVM IR 阶段改写；未挂该插件的模块退化为 `null`。
- HotSwap 限制：只支持方法体；改类结构后在 JVM 控制台执行 `reload <id>`（重新编译后）丢弃 ClassLoader 重新加载。
- 整包重载会丢失插件静态状态；调试期接受，生产 Native 仍按“不可卸载”处理。

### 6.7 日志调用点实现：复用 IR 编译器插件，不用 ASM

结论：**复用现有 `keel-logger-compiler-plugin` 的 IR 改写，把它挂到 JVM 编译**；不引入 ASM。

理由：

- 现有 `KeelLoggerIrExtension` / `LogSiteTransformer` 是纯 IR 层实现，本身不依赖 Native 后端；当前只是 `KeelLoggerGradlePlugin.isApplicable` 限定了 `KotlinNativeCompilation`。
- `LogSiteTransformer` 已经把 `Log.<level>(...)` 原地改成 `Log.of(file, line, class, function, ...).<level>(...)`，JVM IR 同样可用。
- Kotlin 默认参数会生成 `$default` 合成方法，ASM 在字节码层匹配调用点非常脆弱；IR 层还能直接拿到源文件、行号、包名、类名、函数名。
- ASM 方案需要 Gradle transform 或 Java Agent 对每个插件 / keel-api 做后处理，额外依赖、启动成本和调试复杂度都更高。
- ASM 只在“必须插桩预编译 jar / 第三方插件”时才有优势；本项目所有插件都由本仓库编译，不需要。

实施：

1. `KeelLoggerGradlePlugin.isApplicable` 放开 JVM 编译（`KotlinPlatformType.jvm`）。
2. JVM 编译只启用 LogSite 改写：
   - `enabled = true`；
   - `debug = false`（`DebugSocket` / 位置表是 Native 专用）；
   - `exceptionTrace = false`（JVM 用标准堆栈，暂不改写）；
   - `debugValues = false`。
3. Native 编译保持现有配置不变，避免 JVM 选项污染 Native。
4. 验证：JVM 冒烟日志中出现正确的文件 / 行号；Native 的 `keel-debug` 位置表仍正常生成。

兜底方案（不进入 P1）：如果某个模块无法挂编译器插件（例如外部预编译插件），再在 `Log.emit` 里用 `StackWalker` 取调用帧；它不需要 ASM，但每次日志有栈遍历开销，默认关闭。

注意：ASM 在本文档里只作为可选的“注解扫描”工具（§4.3），**不用于日志改写**。

---

## 7. KSP 与生成物

| 产物 | 生成位置 | 说明 |
|---|---|---|
| `keel_plugin_worker_main`（C 入口） | native 目标 | 保持现状 |
| JVM 入口 | 不生成类 | 运行时发现 `@KeelPluginMain`，反射调用 `JvmPluginWorker.enterJvm` |
| `KeelPluginRoutes` | common / jvm | 纯 Kotlin，可只生成一次 |
| `KeelPluginPublicApi` | common / jvm | 纯 Kotlin，可只生成一次 |
| `@PublicApi` proxy / Key | common | 纯 Kotlin |
| 提供者 dispatcher | common / jvm | `RequestContextImpl` 上提后可用 |
| `@Tool` 的 `generatedTools()` | 各目标 | JVM 需要 `actual` |
| `OrmMetaBootstrap` | 第二阶段 | 依赖 ORM 上提 |

改造点：

1. `KeelPluginMain` 的 retention 从 `BINARY` 改为 `RUNTIME`。
2. `keel-logger-gradle-plugin` 的 `isApplicable` 扩展到 JVM；JVM 编译只启用 LogSite 改写，关闭 Native 专用 Debug / ExceptionTrace。
3. `keel-plugin-gradle-plugin` 把 KSP 处理器挂到 `kspJvm`，生成 `KeelPluginRoutes` / `KeelPluginPublicApi` / `KeelPluginInjector`；不生成 JVM 入口类。
4. 可选：KSP 写 `META-INF/keel/plugin-main`，记录 `@KeelPluginMain` 的类名。
5. 可选优化：把 target 无关的生成物收敛到 common，只让 C 入口按 target 生成，减少 Native KSP 次数。
6. `keel-ai-ksp` 的 `generatedTools()` 在 JVM 上生成 actual。

---

## 8. Gradle 接入

### 8.1 jvm target

- 在 `keel-api`、`keel-classpath`、`keel-classpath-full`、`keel-host`、`keel-database-api`、`keel-orm`、业务插件中加入：

```kotlin
kotlin {
    jvm()
}
```

- 统一 `jvmToolchain(21)`。
- cinterop 只声明在 native 目标，JVM 不受影响。
- `kotlin.mpp.enableCInteropCommonization` 保持不变。

### 8.2 发布与 buildAll 隔离

JVM 是 dev-only，但有两类产物需要区分：

- **普通 KMP `jvm` 库 publication**：不进 `publishAll`，禁用或从 `:publish` 任务图剔除；
- **`jvm-debug` 调试 jar**：作为 `.keel` publication 的附加工件（classifier `jvm-debug`）随正常发布一起推送，供下游联调；它不是部署产物，也不进入 `.keel`。需要只发调试包时用 `publishJvmDebug`。

- `publishAll` 包含 `jvm-debug` 附加工件，但不包含普通 JVM 库 publication；
- `buildAll` 不编译 JVM（避免给聚合构建增加配置与编译时间）；
- CI 的 Native 构建保持不变；JVM smoke 可选。

已落地（选择做法 1 的按仓库过滤版本）：

- `gradle/publishing.gradle.kts` 里把 publication 名为 `jvm` 的 `PublishToMavenRepository`
  统一置 `enabled = false`：远程 `publish` 不含 jvm 变体，`publishJvmPublicationToMavenLocal`
  仍然保留，供本地调试回路消费；
- `keel-abi-jvm` 是纯 JVM 工件，作为调试回路的公共 ABI 照常发布（`keel-abi-jvm` 已加入根
  `settings.gradle.kts` 的 `includeBuild` 与 `publishableBuilds`）；
- 冒烟：`scripts/smoke-jvm.ps1`（发布 jvm 变体 → `keelRunJvm` → 请求 hello 接口）。

### 8.3 keelRunJvm

新增一个 `JavaExec` 任务：

```kotlin
val keelRunJvm by tasks.registering(JavaExec::class) {
    group = "keel"
    description = "启动 JVM 调试 Host 并加载当前插件"
    mainClass.set("moe.lolosia.keel.host.jvm.JvmMainKt")
    classpath = /* keel-host 的 jvmRuntimeClasspath */
    args("--dev-plugins", layout.buildDirectory.dir("keel-dev/plugins").get().asFile.absolutePath)
    args("--http=7191")
    // 可选 JDWP
    jvmArgs("-agentlib:jdwp=transport=dt_socket,server=y,suspend=n,address=*:5005")
}
```

要点：

- Host classpath 只包含 Host 侧依赖，不包含插件依赖；
- 插件依赖通过 `classpath.txt` 交给 Host，由 `PluginClassLoader` 加载；
- 不打包 `.keel`，直接使用 `build/classes/kotlin/jvm/main` + `runtimeClasspath`；
- 如果调试下游插件，`keelRunJvm` 依赖 `keelSyncDevPlugins`，把上游 `jvm-debug.jar` 同步到 `--dev-plugins` 目录；
- 改插件代码后只需 `gradlew -p <plugin> classes`，然后 HotSwap 或 `keelReload`。

### 8.4 开发清单

`build/keel-dev/plugins/<id>/`：

```text
plugin.json          # 含 mainClass（可选）/ protocolVersion / id
classpath.txt        # 每行一个绝对路径：classes 目录或 jar
config/              # 可选，插件配置模板
resources/           # 可选，插件资源目录
```

`plugin.json` 示例：

```json
{
  "id": "hello",
  "mainClass": "com.example.hello.HelloPlugin",
  "protocolVersion": 1
}
```

`mainClass` 缺省时，Host 会读取插件 jar / classes 目录里的 `META-INF/keel/plugin-main`（如果 KSP 生成了），最后才退回注解扫描。

`classpath.txt` 由 Gradle 任务生成：

```kotlin
val keelDevManifest by tasks.registering {
    val runtime = configurations.getByName("jvmRuntimeClasspath")
    val classes = kotlin.targets.getByName("jvm")
        .compilations.getByName("main").output.allOutputDirectories
    // 写 plugin.json + classpath.txt
}
```

### 8.5 localHost

现有 `localHost()` 用于联调本仓库 Host 源码。JVM 版需要：

- 解析本仓库 `keel-host` 的 JVM 输出目录；
- 让 `keelRunJvm` 的 classpath 指向该目录，而不是 Maven 上的 dev Host 包；
- Native 的 `keelPrepareHost` / `keel-host-dev-<target>.zip` 逻辑不变。

### 8.6 JVM 调试 jar（jvm-debug）

#### 目标

- 上游插件可以发布一个独立的 `jvm-debug.jar`；
- 下游插件开发时，把上游 jar 丢进 `plugins/`（或 `--dev-plugins` 目录）即可参与联调；
- jar **不进入 `.keel`**：`.keel` 仍然只装 Native 动态库；
- 加载后的生命周期、路由、配置、存储、日志、跨插件调用与 `.keel` 完全一致。

注意：能加载 `jvm-debug.jar` 的是 **JVM 调试 Host**；Native Host 仍然只加载 `.keel`。

#### 产物与坐标

- 坐标：`moe.lolosia.keel.plugins:<plugin>:<version>`，classifier `jvm-debug`，extension `jar`；
- 文件名示例：`keel-plugin-basic-biz-0.2.0-SNAPSHOT-jvm-debug.jar`；
- 可选：`jvm-debug-sources.jar`，供 IDE 进入上游插件源码；
- 作为 `.keel` publication 的附加工件随正常发布一起推送；需要单独重发时用 `publishJvmDebug` / `publishJvmDebugToMavenLocal`。

不要直接把 KMP 的普通 `jvm` 库 jar 当插件包：它是 thin library，没有 `plugin.json`、没有资源归位，也没有插件生命周期所需的入口信息。`jvm-debug` 是“可加载的插件包”，普通 `jvm` publication 是“给代码引用的库”。

#### jar 内容

```text
plugin.json                     # 与 .keel 同一份 schema，额外含 mainClass / protocolVersion
moe/lolosia/...                 # 插件 classes
resources/...                   # 插件资源，与 .keel 的 resources/ 对齐
META-INF/keel/plugin-main       # 可选，KSP 生成
META-INF/services/...           # 合并后的 ServiceLoader 文件
```

两种打包方式：

1. **fat jar（推荐，首版采用）**：把 `jvmRuntimeClasspath` 展开进 jar。
   - 包含一份 `keel-api`、`keel-classpath`、`kotlinx.*`、Ktor client、业务依赖；
   - 排除 `keel-abi-jvm`（Host parent-first 提供）与 `kotlin-stdlib`（parent-first）；
   - 合并 `META-INF/services`（Shadow `mergeServiceFiles()` 或等价逻辑），避免 ServiceLoader 丢失；
   - 排除签名文件 `META-INF/*.SF` / `*.DSA` / `*.RSA`。
2. **thin jar + sidecar**：jar 只含插件 classes / resources，依赖放在同名 `lib/jvm/` 目录或 `META-INF/keel/classpath.txt`；丢入 `plugins/` 时需要同时放依赖。适合依赖特别大的插件。

首版用 fat jar，满足“单个 jar 丢进 `plugins/` 就能加载”。

#### Gradle 任务

```kotlin
val keelJvmDebugJar by tasks.registering(Jar::class) {
    group = "keel"
    description = "打包 JVM 调试插件 jar（不进入 .keel）"
    archiveClassifier.set("jvm-debug")
    from(kotlin.targets.getByName("jvm").compilations.getByName("main").output)
    from(layout.buildDirectory.dir("generated/keel/dev")) // plugin.json
    from(configurations.getByName("jvmRuntimeClasspath").map { zipTree(it) }) {
        exclude("META-INF/*.SF", "META-INF/*.DSA", "META-INF/*.RSA")
        exclude("moe/lolosia/keel/bootstrap/**")
        exclude("kotlin/**")
    }
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    manifest {
        attributes(
            "Keel-Plugin-Id" to project.name,
            "Keel-Protocol-Version" to "1",
        )
    }
}
```

发布：

```kotlin
publishing {
    publications {
        // 附加到已有的 .keel publication，避免同坐标两个 publication
        named<MavenPublication>("keel") {
            artifact(keelJvmDebugJar) {
                classifier = "jvm-debug"
                extension = "jar"
            }
        }
    }
}
```

`.keel` 的 `keelPackageRelease` 明确排除 `jvm` 产物，避免调试代码进入生产包。如果某个插件还没有 `.keel` publication，就新建一个；调试 jar 作为它的 classifier 附件。

#### Host 加载

- JVM Host 扫描 `plugins/` 下的 `*.jar`，以及 `--dev-plugins` 的 classes 目录；
- 用 `JarFile` 读取 jar 根 `plugin.json`；没有根 `plugin.json` 的 jar 直接跳过并记一条 debug 日志，避免把普通依赖 jar 当插件；
- 校验 `id` / `protocolVersion` / `mainClass` / `requires`；
- 一个 jar 对应一个 `PluginClassLoader`，URL 就是 jar 本身（fat jar 无需额外 classpath）；
- `JarPluginPackage` 实现与 `.keel` 相同的 `PluginPackage` 视图：
  - `read(path)` / `list(prefix)` 读 jar 条目；
  - `classpath` 读 `resources/` 前缀；
  - `ctx.materialize` 把 jar 条目解到 cache 目录；
- 加载顺序与 `.keel` 一致：能力包 → 被依赖插件 → 当前插件；`requires` 解析同一套规则；
- `requires` 里的能力（如 `database`）在 JVM 上由 JVM 能力实现提供；P1 只跑不依赖能力的插件，P2 再接 JDBC；
- ID 重复、`requires` 缺失、`protocolVersion` 不匹配时，按现有 `.keel` 的失败隔离策略记录并跳过；
- JVM 模式下遇到 `.keel` 只记一条“请使用 jvm-debug jar”的警告，不尝试解包 Native 库。

#### 行为一致性

- 同一份 `plugin.json` schema、同一套 `HostSubjects` / `ServiceWire`、同一套生命周期；
- 唯一区别是“从哪里加载代码”：`.keel` 解出 `.dll/.so` 后 `dlopen`；`jvm-debug.jar` 直接 `URLClassLoader`；
- 下游插件对上游的编译期依赖仍走 `*-api` 工件；运行期由 `jvm-debug.jar` 提供上游实现，跨插件调用走字节协议，不共享对象；
- 上游 jar 与下游 jar 各自独立 ClassLoader，依赖版本互不污染。

#### 下游调试

- 把上游的 `jvm-debug.jar` 丢进 `plugins/`（或 `--dev-plugins` 目录）；
- **不要**把上游 `jvm-debug.jar` 加到下游插件的 `implementation` / `runtimeOnly` classpath：那会把上游 classes 并进下游 loader，破坏插件隔离。用独立 configuration + `Sync` 任务把它复制到 `plugins/`：

```kotlin
val keelDevPlugins by configurations.creating
dependencies {
    keelDevPlugins("moe.lolosia.keel.plugins:keel-plugin-basic-biz:0.2.0-SNAPSHOT:jvm-debug@jar")
}

val keelSyncDevPlugins by tasks.registering(Sync::class) {
    from(keelDevPlugins)
    into(layout.buildDirectory.dir("keel-dev/plugins"))
}
```

- IDE 里给上游 jar 附加 `jvm-debug-sources.jar`，即可断点进入上游源码；
- 下游插件自己的代码仍然通过 JVM dev 目录 / `keelRunJvm` 走 HotSwap；
- 如果要固定一组插件版本，在 `plugins/` 下放多个 `jvm-debug.jar` 即可，Host 按 `requires` 与文件名顺序加载。

---

## 9. 原生能力包的 JVM 策略

| Native 能力 | JVM 替代 | 阶段 |
|---|---|---|
| SQLite / MariaDB C ABI | JDBC：`sqlite-jdbc` / `mariadb-java-client`；先抽 common DB SPI | P2 |
| PNG / JPEG / WebP codec | `ImageIO`（PNG/JPEG）；WebP 用 TwelveMonkeys / scrimage 或先不支持 | P3 |
| BCrypt C | `at.favre.lib:bcrypt` 或等价 JVM 库 | P2 |
| zstd C | `zstd-jni`（构建期已依赖） | P2 |
| WinHTTP / libcurl client | Ktor CIO / OkHttp | P2 |
| Windows 控制台 helper | 不做；普通 stdin | — |
| 单文件 launcher | 不做；JVM 只跑目录模式 | — |
| Watchdog / 崩溃报告 | JVM shutdown hook + 未捕获异常处理器 | P2 |
| DebugSocket / 断点表 | JDWP + HotSwap；`Log.site()` 由 JVM IR 插件补齐 | P1 |

原则：

- **能力包不进入 `commonMain`**；只把“能力接口”放 common。
- Native 能力实现留 native；JVM 能力实现放 `jvmMain` 或独立的 `*-jvm` 模块。
- 插件业务代码只依赖接口，不直接依赖 SQLite / codec 的底层句柄。

---

## 10. 分阶段计划

### P1：最小 JVM 闭环

范围：

- `keel-classpath` / `keel-classpath-full` 加 jvm；
- `keel-api` 加 jvm 骨架（`JvmPluginWorker.enterJvm` + context + host link）；
- `KeelPluginMain` retention 改为 `RUNTIME`；
- `keel-host` 加 jvm loader + pump + 首批可移植代码上提；
- `keel-example-hello` 加 JVM 发现 / 反射入口与 `keelRunJvm`；
- `keel-logger-gradle-plugin` 支持 JVM 编译（只启用 LogSite 改写），保证 `Log.site()` 可用；
- 本地 `keelJvmDebugJar` 任务，以及 Host 对 `plugins/*.jar` 的扫描；
- 不碰数据库、图片、ORM。

完成标准：

- `gradlew -p keel-example-hello keelRunJvm` 启动成功；
- `curl http://localhost:7191/...` 得到 hello 响应；
- 修改 hello 的方法体，HotSwap 后生效；
- 把 hello 的 `jvm-debug.jar` 丢进 `plugins/` 能加载并响应；
- 整个回路不触发 Native 编译 / 链接。

### P2：业务插件

范围：

- `basic-rbac` 全部上提；
- `basic-biz` 业务代码上提 + BCrypt JVM actual；
- `plugin-ai` 上提 + JVM HTTP engine；
- `keel-database-api` 抽 common SPI + `sqlite-jdbc`；
- `keel-orm` 上提（如时间允许）；
- `jvm-debug` / `jvm-debug-sources` 随 `.keel` publication 一起发布，并提供 `publishJvmDebug` 单独重发，供下游插件联调。

完成标准：

- basic-biz 的登录 / 用户查询 / 设置接口在 JVM + SQLite 上跑通；
- rbac 的鉴权流程与 Native 一致；
- 多插件同时加载，各自的依赖版本互不干扰；
- 下游插件只靠 `plugins/` 里的上游 `jvm-debug.jar` 就能完成一次跨插件调用。

### P3：收尾

范围：

- ImageIO / WebP；
- ORM JDBC 完整映射；
- 整包热重载与 `keelReload` 命令；
- CI Native 门禁；
- 文档与 AGENTS.md 更新。

完成标准：

- JVM 调试覆盖主要业务插件；
- Native `buildAll` / `publishAll` 无回归；
- 团队日常开发默认使用 JVM 回路，Native 只做发布前验证。

---

## 11. 验收标准

1. **开发回路**
   - 改插件代码到看到效果，不触发 `link*` 任务；
   - JVM 启动 < 5s（不含 Gradle 配置）。
2. **隔离**
   - 两个插件使用不同版本的 `kotlinx-serialization` 不冲突；
   - 插件 A 的 `keel-api` 类加载器不等于 Host 的 `keel-api` 类加载器；
   - 插件 A 的静态状态不影响插件 B。
3. **协议**
   - 握手校验 `protocolVersion`；
   - HTTP / SSE / WebSocket / 配置 / 存储 / 日志与 Native 行为一致；
   - 句柄泄漏可检测。
4. **调试**
   - JDWP 断点可用；
   - 方法体 HotSwap 可用；
   - 类结构变更可通过重载插件恢复；
   - 日志能显示正确的文件 / 行号（`Log.site()` 非空）。
5. **调试 jar**
   - 上游插件的 `jvm-debug.jar` 丢进 `plugins/` 可直接加载，行为与 `.keel` 一致；
   - 下游插件只靠 `plugins/` 里的上游 jar 就能调用上游能力；
   - `.keel` 包内不出现 JVM classes / `jvm-debug` 产物。
6. **Native 不回归**
   - `gradlew buildAll` 通过；
   - `gradlew -p keel-example-hello keelRun` 仍可运行。

---

## 12. 风险与对策

| 风险 | 影响 | 对策 |
|---|---|---|
| JVM 通过、Native 崩溃 | 调试结果不可信 | 同 wire / 同 worker / 同隔离；CI 必编 Native；关键路径双跑 |
| ClassLoader 泄漏 | 反复重载后内存上涨 | 关闭 loader、停止线程、检查静态引用；调试期允许重启 |
| 重复 `keel-api` / bootstrap | `ClassCastException` | 启动检查 + 打包排除 + parent-first |
| 依赖版本冲突 | 插件启动失败 | child-first + 每插件独立 loader |
| fat jar 的 ServiceLoader / 重复条目冲突 | 插件启动失败或能力缺失 | `mergeServiceFiles` + `DuplicatesStrategy.EXCLUDE` + 启动重复类检测 |
| `.keel` 误带 JVM 产物 | 生产包变大、行为漂移 | `keelPackageRelease` 排除 `jvm` 产物 + 包校验 |
| 调试 jar 与本地 classes 行为不一致 | 下游联调结果不可信 | 两者共用同一份 `plugin.json` / 入口 / 资源归位，由同一构建产出 |
| 协议漂移 | JVM 与 Native 行为不一致 | `protocolVersion` 握手；`HostSubjects` 常量化并校验 |
| 运行时发现与固定名注册表 | 类名 / 包名变更导致找不到 | `plugin.json.mainClass` 显式优先 + 启动报错清晰 |
| JVM 日志插桩与 Kotlin 版本耦合 | 升级 Kotlin 后 IR 改写失效 | 复用现有 IR 插件；JVM 只在 LogSite 改写上启用，升级时跑 JVM 冒烟 |
| `Debug` 能力缺失 | Keel 断点 / 位置表不可用 | JDWP 替代；文档明确 |
| ORM / DB 阻塞 | 业务插件跑不起来 | P1 不依赖 ORM；P2 用 JDBC |
| Gradle 配置时间 | 每次启动仍有几秒成本 | JVM 目标不进 `buildAll`；后续开配置缓存 |

---

## 13. 待决问题

1. `keel-abi-jvm` 是独立工件，还是放在 `keel-api` 的独立包里？本文建议独立工件，避免被插件 fat jar 污染。
2. `kotlinx.*` 是否统一 parent-first？本文建议 child-first，保持每插件独立运行时；如果实际调试发现类身份问题，再收紧。
3. `protocolVersion` 与 `keel-api` 版本的关系：是独立整数，还是复用 `abiVersion`？
4. JVM SQLite 选 `sqlite-jdbc` 还是 H2？前者更接近生产 SQLite，建议优先。
5. WebP 是否在 JVM 阶段支持？可先只支持 PNG/JPEG/GIF。
6. ~~JVM publication 的禁用方式~~：已用任务图过滤（`PublishToMavenRepository` 中
   `publication.name == "jvm"` 置 `enabled = false`），保留本地发布任务，见 §8.2。
7. 整包重载的触发方式：控制台命令、IDE 动作，还是文件监听？
8. ~~是否需要在 `AGENTS.md` 中增加“JVM 仅调试”的约束与目录说明~~：已补构建/冒烟命令与
   `scripts/smoke-jvm.ps1` 条目。
9. JVM 是否也启用 `ExceptionTrace`？建议 P1 关闭，P3 再评估。
10. 插件发现优先级：本文建议 `plugin.json.mainClass` 优先、`META-INF/keel/plugin-main` 次之、注解扫描兜底。
11. `jvm-debug` 用 fat jar 还是 thin jar + sidecar？本文建议首版 fat jar，满足“单 jar 丢入 `plugins/`”。
12. 坐标用 classifier `jvm-debug`，还是独立 artifactId `...-jvm-debug`？本文建议 classifier，保持插件坐标稳定。
13. `plugin.json` 放 jar 根还是 `META-INF/keel/`？本文建议根，与 `.keel` 完全一致。
14. 是否发布 `jvm-debug-sources.jar`？建议发布，方便下游在 IDE 里进入上游插件源码。
15. JVM Host 是否接受带 `lib/jvm` 的 `.keel`？本文建议不接受，调试统一用 `jvm-debug.jar`。

---

## 14. 决策记录

- **D1**：JVM 只用于调试，不作为部署目标；Native 是发布真源。
- **D2**：采用方案 B：每插件独立 ClassLoader + 字节协议，而不是共享 loader 直接调用。
- **D3**：新增 `keel-abi-jvm` 作为唯一的跨 loader ABI（只含 `KeelHostBridge`）。
- **D4**：JVM 开发模式直接加载 classes 目录 + runtimeClasspath，不打包 `.keel`。
- **D5**：`commonMain` 不允许出现平台类型；平台差异用 expect/actual。
- **D6**：ORM / 数据库能力放到 P2/P3，不阻塞 P1 最小闭环。
- **D7**：`@KeelPluginMain` retention 改为 `RUNTIME`；JVM 不生成入口类，运行时发现 + 反射 `JvmPluginWorker.enterJvm`。
- **D8**：JVM `Log.site()` 复用 `keel-logger-compiler-plugin` 的 IR 改写，不用 ASM；JVM 关闭 Debug / ExceptionTrace。
- **D9**：插件发现优先级为 `plugin.json.mainClass` → `META-INF/keel/plugin-main` → 注解扫描。
- **D10**：上游插件发布独立的 `jvm-debug.jar`（classifier `jvm-debug`），下游把它丢进 `plugins/` 即可联调；它不进入 `.keel`。
- **D11**：`jvm-debug` 首版用 fat jar，包含一份 `keel-api` 与插件私有依赖，排除 `keel-abi-jvm` / `kotlin-stdlib`；与 `.keel` 共用 `plugin.json` schema 和生命周期。
- **D12**：`KeelHostBridge` 增加 `pluginId`；入站事件由 `JvmPluginWorker.enterJvm` 返回的 `KeelPluginRuntime` 承载，避免把 Host→插件方向塞进 bridge。
- **D13**：开发期用 Gradle 属性 `keel.jvmDebug=true` 开启 jvm 目标；`keelJvmDevManifest` 生成 `plugin.json + classpath.txt`，`keelRunJvm` 以 `moe.lolosia.keel:keel-host` 的 jvm 变体启动 Host。
- **D14**：Public API 路由按 `PublicApiType.hasBase` 区分：`hasBase=true` 的 `owner=false` 调用先到声明方影子；纯接口 / 无基类类型直接到实例所有者。

---

## 15. 修订记录

- 2026-12-10（缺口补齐）：出站 HTTP / WebSocket 落地——插件侧 `JvmWebClient` 复用
  `PluginWebClient` 的线协议，Host 侧 `JvmHostOutbound` 用 Ktor CIO 承载连接 / 并发 /
  长轮询 / 上行回执；`OutboundEngine.jvm.kt` 不再抛异常。SSE 复用 common 的
  `HostSse` / `HostSseContent`，JVM `JvmHttpServer` 注册三步协议并接 `SSE_BROADCAST`。
  新增 `JvmConsole`（help / stop / plugins list|info）、`JvmMetrics`
  （`STATS_SNAPSHOT` / `STATS_SERIES`）、`server.plugins`（`HostSubjects.PLUGIN_LIST`）、
  YAML 插件配置（`application.yaml` / `config/plugins/<id>.yaml`）。
  构建侧新增 `keelJvmDebugJar` / `keelJvmDebugSourcesJar`：fat jar 只带一份 `keel-api`，
  排除 `keel-abi-jvm` / `kotlin-stdlib`，资源按 `resources/` 前缀入包；已在仅含该 jar 的
  plugins 目录下加载 hello 并完成 greeting / 站点冒烟。
  `scripts/smoke-jvm.ps1` 增加出站、统计与 SSE 校验。
  仍未做：EventBus / CallbackRegistry（Native 同样未实现）、脚本（Lua）、JDBC / ORM、
  jvm-debug 的 Maven publication、热重载、业务插件上提。

- 2026-12-10（P0 发布隔离）：`keel-abi-jvm` 接入根 composite 与 `publishableBuilds`；
  KMP `jvm` 变体的远程 publication 统一禁用、本地保留；新增 `scripts/smoke-jvm.ps1`
  （运行通过）；`keel-api` / `keel-host` 的 mingwX64 编译回归通过。
- 2026-12-10（P1 HTTP 面）：Host 侧补上 Ktor WebSocket 转发、authn/authz 中间件、
  `plugin.json.mounts` 站点（web / files / storage / 编程式 `/res/`）、LOG_FETCH 真实分页；
  插件侧补上 WebSocket 会话上下文与 Context / WebRequestComponent 的共享分发器。
  hello 冒烟覆盖：WS 回显、200/401/403、根 302、index / private / storage 挂载、
  `context-bridge` 的 `handle=… components=keel.web.request path=…`。
- 2026-12-10（合并 master 原始字节帧）：JVM 侧改用 `StorageWire` / `ClasspathWire` /
  `MessageWire` / `WsFrameWire` / `WsSendWire` / `ResourcePullWire`；补充
  `applyLogConfig` / `createOutboundClient` 的 JVM actual（出站 HTTP 仍显式未实现）。
  合并后 `keel-host` mingwX64 编译与 JVM 冒烟均通过。
- 2026-12-10（P1 落地）：完成最小闭环并验证：
  - `keel-classpath` / `keel-classpath-full` / `keel-api` / `keel-host` 增加 jvm 目标；
  - `keel-abi-jvm` 与插件侧 JVM 运行时（worker / context / routes / config / storage / classpath / resources / log / public API / shared stream）已实现；
  - Host 侧独立 ClassLoader、Ktor HTTP、配置 / 存储 / 资源 / 日志 / Public API 路由已实现；
  - `keel-example-hello` 的 `/api/hello/greeting`、`/echo`、`/plain`、`/stream` 已跑通；
  - `keel-example-animal` + `keel-example-dog` 的构造、初始化门禁、基类影子、`Flow<Int>` / `Flow<ByteArray>` 已跑通；
  - 记录 D12-D14；`@KeelPluginMain` retention 改为 `RUNTIME`。
- 2026-12-10：按评审意见调整：
  - JVM 不生成 `KeelPluginWorkerJvm` 入口类，`@KeelPluginMain` 改为 `RUNTIME`，运行时发现插件类；
  - `Log.site()` 改为复用现有 IR 编译器插件，明确不用 ASM；
  - `plugin-ai` 的 JVM actual（env / HTTP engine）标注为 P2 处理；
  - 增加 `jvm-debug` 调试 jar：独立发布、丢入 `plugins/` 加载、不进入 `.keel`，供下游插件联调。
