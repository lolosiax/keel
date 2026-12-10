<div align="center">

<img src="doc/logo/keel-icon-hollow.svg" width="112" alt="Keel" />

# Keel

**Kotlin/Native 模块化 Web 框架**

提供组件化插接能力：组件可独立构建、动态装卸与在线热更新，宿主统一管理生命周期、路由与跨运行时边界。

[中文](README.zh.md) · [English](README.md)

[快速开始](#快速开始) · [架构](#架构) · [编写插件](#编写插件) · [构建任务](#构建任务) · [延伸阅读](#延伸阅读)

[![Kotlin](https://img.shields.io/badge/Kotlin-2.4.20-7F52FF?logo=kotlin&logoColor=white)](https://kotlinlang.org)
[![Kotlin/Native](https://img.shields.io/badge/Kotlin%2FNative-3%20targets-7F52FF)](https://kotlinlang.org/docs/native-overview.html)
[![Ktor](https://img.shields.io/badge/Ktor-3.4.2-087CFA?logo=ktor&logoColor=white)](https://ktor.io)
[![KSP](https://img.shields.io/badge/KSP-2.3.12-4285F4)](https://github.com/google/ksp)
[![Gradle](https://img.shields.io/badge/Gradle-9.5.1-02303A?logo=gradle&logoColor=white)](https://gradle.org)
[![License](https://img.shields.io/badge/License-MIT-3DA639)](LICENSE)

</div>

- **目标平台**：`mingwX64`、`linuxArm64`、`linuxX64`，不提供 JVM 目标
- **交付形态**：宿主可执行文件与若干 `.keel` 插件包；单文件发行版将宿主、插件与资源装配为一个可执行文件
- **运行时模型**：宿主与每个插件各有一个 Kotlin/Native 运行时，通过 C ABI 的事件队列与不透明句柄通信
- **构建方式**：每个顶层目录都是独立的 Gradle 构建，由根构建以 composite build 聚合

> 代码风格与硬性约定见 [AGENTS.md](AGENTS.md) · 分阶段目标见 [doc/roadmap.md](doc/roadmap.md) · 第三方组件许可见 [THIRD-PARTY-NOTICES.md](THIRD-PARTY-NOTICES.md)

## 设计目标

Keel 的核心能力是组件化插接：组件以独立部署单元交付，可以在运行时添加、删除与热更新。Kotlin/Native 没有 JVM 的类加载器，动态库无法安全卸载，Kotlin 对象与协程不能跨动态库传递；Keel 以这些事实为前提设计插件体系：

1. **容器与业务分离**：宿主负责端口、路由、生命周期、上下文、调度与日志，插件只实现业务能力。
2. **插件独立交付**：每个插件产出 `.keel` 包，包含清单、按目标划分的动态库与资源，可单独安装、启停与升级。
3. **边界显式化**：跨运行时只允许定宽整数、指针、C 结构体与纯 C 函数指针，所有异步能力退化为事件投递与回调通知。
4. **失败可定位**：单个插件加载、启动或请求失败不扩散到宿主与其它插件，错误链跨运行时保留创建点与抛出点。
5. **代码生成前移**：路由表与 Worker 入口在构建期生成，运行期不依赖反射。

## 特性

**宿主与生命周期**

- 扫描插件目录，校验清单，解出动态库，注册资源，加载并启动插件
- 按 `requires` 拓扑启动、反序停止；停用会破坏依赖方时直接拒绝
- 单个插件失败隔离为一条加载记录，不中断其它插件
- 控制台支持查看、启用、停用、安装与卸载插件
- 优雅停机先停止 HTTP，再逐个投递 `SHUTDOWN`，最后清空收件箱
- 看门狗进程与崩溃处理器在异常退出时保存现场与报告

**跨运行时通信**

- 每个插件拥有独立事件泵线程与有界收件箱
- 事件携带 `kind`、`source`、`target`、`correlation`、`subject`、`status` 与载荷
- 宿主以 `COMMAND` 发起请求，插件以相同 `correlation` 回 `COMPLETE`
- 载荷由发送方分配并附带归还函数，接收方复制后归还
- 句柄是引用计数表中的槽位，引用归零时向拥有者投递 `DISPOSE`
- 插件可向宿主投递通知或发起带 correlation 的请求（权限目录、配置、存储、缓存失效）

**Web 服务**

- 宿主独占 Ktor CIO 引擎与端口，插件不创建服务器
- 插件在启用时注册路由描述表，宿主以 method 与 path 匹配
- 支持精确段与 `{name}` 路径参数
- 请求以 `HttpRequest` 快照跨边界传递，响应以 `HttpRouteResponse` 返回
- 注解控制器（`@Controller`、`@GET` 等）在构建期生成路由表；宿主在分发前校验路由权限
- 认证与授权来自 `authn` / `authz` 插件 SPI，带短 TTL 缓存与 fail-closed 的 401 / 403 / 503
- HTTP 入站与出站日志复用统一日志格式，包含客户端地址、状态码、耗时与截断后的请求体与响应体

**配置与存储**

- 主线 `application.yaml` 与每插件 `config/plugins/<id>.yaml` 通过 `Config` 读写，写回保留注释与空行
- 每个插件有独立的存储命名空间（`read` / `write` / `delete`），由宿主代理
- `application.yaml` 的 `log.level` 设置全局最低级别（`trace` / `debug` / `info` / `warn` / `error` / `fatal`，默认 `info`）；`log.levels.<module>` 单独覆盖模块，`KEEL_LOG_LEVEL` 环境变量优先

**数据库与 ORM**

- `keel-database-api` 是业务插件唯一的查库依赖；驱动是 `plugins/` 下的 `kind: capability` 包
- SQLite 以静态 amalgamation 并入；MariaDB 带 Connector/C（由 `keel-thirdparty` 从源码构建）
- `@Table` 实体生成 `EntityMeta`、类型安全列与 `OrmMetaBootstrap`；查询 DSL、CRUD、分页与事务走 `db.query<T> { ... }`
- DDL 仍是版本化 SQL，ORM 不建表

**资源层**

- `.keel` 资源不解包，按 zip 中央目录随机读取
- 资源层提供自身优先、缺失回落宿主的组合视图
- 跨插件访问只暴露带代次的不透明引用
- 卸载后旧引用读取立即失败

**日志与诊断**

- `Log` 统一日志门面，提供六个级别与结构化调用点
- 编译器插件在 IR 阶段注入类名、文件、行号、包与函数
- 插件日志编码为 `LOG` 事件回投宿主，由宿主统一渲染
- 异常创建点与抛出点记录在侧表，输出 `Created at`、`Throwed at` 与 `Printed at`
- `--inspect` 读取插件包清单与资源条目，并验证卸载后读取失效

**构建工具链**

- `moe.lolosia.keel.classpath`：合并资源并嵌入可执行文件
- `moe.lolosia.keel.plugin`：打包 `.keel`，自动挂载 ABI、日志与 KSP
- `moe.lolosia.keel.abi`：解出 C ABI 静态库并注入链接参数
- `moe.lolosia.keel.logger`：把日志编译器插件挂到 Kotlin/Native 编译
- `moe.lolosia.keel.publish`：注册自建 Maven 发布仓库
- `moe.lolosia.keel.database`：接线 `keel-orm-ksp`、ORM 依赖与构建期方言
- `moe.lolosia.keel.thirdparty`：消费按目标的原生库 zip，并做许可门禁
- `moe.lolosia.keel.bundle`：把预编译 launcher 与插件 bundle 注入单文件
- `keel-plugin-ksp`：从 `@KeelPluginMain` 生成 Worker 入口，并生成 `@PublicApi` api 工件

## 架构

### 总览

<p align="center">
  <img src="doc/diagrams/architecture.zh.svg" alt="Keel 运行时架构" width="100%" />
</p>

### 组件职责

| 组件 | 职责 |
| --- | --- |
| `keel-api` | 插件契约：生命周期、上下文、路由、调度、日志、事件与消息 |
| `keel-host` | 宿主：插件加载、生命周期推进、事件泵、Ktor 引擎、路由表、控制台与停机 |
| `keel-launcher` | 单文件发行版入口：静态链接宿主并打开内嵌插件 bundle（mingwX64 已验证，Linux 待验证） |
| `keel-abi` | C ABI 头文件与每目标静态库：队列、事件、bootstrap、控制台与崩溃处理 |
| `keel-classpath` | 只读资源层：zip、目录、前缀视图与流式读取 |
| `keel-classpath-full` | 宿主注册表、带代次的资源引用与跨模块代理 |
| `keel-database-api` | 数据库能力 ABI 与插件侧 Kotlin 门面（`KeelDatabase` / `Row` / `Context.database`） |
| `keel-orm` | ORM 运行时：注解、`EntityMeta`、SQL 方言、查询 DSL、CRUD 与分页 |
| `keel-orm-ksp` | 实体生成器：`@Table` → `EntityMeta` / 类型安全列 / `OrmMetaBootstrap` |
| `keel-database-sqlite` / `keel-database-mariadb` | `kind: capability` 驱动包；SQLite 静态并入，MariaDB 带 Connector/C（当前 mingwX64） |
| `keel-thirdparty` | 第三方原生库的源码构建：6 个 codec、SQLite amalgamation、MariaDB Connector/C、bcrypt、zstd |
| `keel-plugin-basic-biz` / `keel-plugin-basic-rbac` | 默认用户 / 账户 / 设置插件，以及可原位替换的 RBAC 实现（`provides: ["authz"]`） |
| `keel-plugin-*` | 业务插件，顶层平铺，每个插件一个独立 Gradle 构建 |
| `keel-*-gradle-plugin` | 构建期 Gradle 插件：资源嵌入、`.keel` 打包、ABI 注入、日志挂载与发布 |
| `keel-router-ksp` | 路由表代码生成器 |
| `keel-plugin-ksp` | 插件 Worker 入口代码生成器 |

### 运行模型

宿主与每个插件都是独立的 Kotlin/Native 运行时。宿主通过 `dlopen` 或 `LoadLibrary` 打开插件动态库，只解析 `keel_plugin_bootstrap` 与清单声明的 Worker 入口地址，不直接调用插件导出的 Kotlin 函数。`keel_plugin_bootstrap` 由 C 实现，负责创建 Worker 线程、收件箱与事件泵。Worker 线程收到 `START` 后才第一次进入插件 Kotlin 运行时，构造 `@KeelPluginMain` 标注的实例并推进生命周期。宿主线程与插件线程因此不会同时进入对方的运行时。

每个插件的事件泵线程是该插件唯一的 Kotlin 执行入口。宿主投递事件到插件收件箱，泵线程取出事件并分发；插件返回结果时，把 `COMPLETE` 投回宿主收件箱。宿主主线程周期性消费宿主收件箱，按 `correlation` 完成挂起的请求。队列为定长环形缓冲，插件收件箱与宿主收件箱各 256 条，满时拒绝入队，不做无限堆积。

### 生命周期

| 阶段 | 执行者 | 行为 |
| --- | --- | --- |
| 扫描 | 宿主 | 按文件名排序列出插件目录中的 `.keel` |
| 校验 | 宿主 | 检查 `id`、`abiVersion`、`entry`、当前目标的库条目与重复 id |
| 解包 | 宿主 | 把动态库写入缓存目录，按 `id/version` 分层 |
| 注册资源 | 宿主 | 把包内 `resources/` 注册进 classpath 注册表 |
| 加载 | 宿主 | `dlopen` 或 `LoadLibrary`，解析 bootstrap 与入口 |
| 启动 | C 与插件 Worker | bootstrap 创建线程与队列，投递 `START`，执行 `onLoad` 与 `onEnable` |
| 服务 | 插件 Worker | 处理 HTTP、控制台、定时任务与健康检查事件 |
| 停用 | 插件 Worker 与宿主 | 插件执行 `onDisable` 并清空调度器，宿主清理该插件的路由 |
| 停机 | 宿主 | 停止 HTTP，逐个投递 `SHUTDOWN`，清空收件箱，进程退出 |

### 跨运行时边界

跨边界的唯一载体是 C ABI。头文件 [`keel_abi.h`](keel-abi/src/nativeCpp/keel_abi.h) 是结构体布局与符号导出的唯一来源。Kotlin 侧通过 cinterop 生成绑定，C 侧实现队列、事件释放、bootstrap 与平台线程原语。每个二进制各自链接一份静态库，队列与句柄表因此天然按二进制隔离。

| 不变量 | 约束 |
| --- | --- |
| 单线程单运行时 | 一个线程只能进入一个 Kotlin/Native 运行时 |
| 宿主不直接调用插件 | 宿主只解析插件入口地址，由 bootstrap 在事件泵线程上调用 |
| 对象不跨边界 | Kotlin 对象留在拥有者运行时，另一边持有句柄与本地代理 |
| 协程不跨边界 | `suspend` 只在本地使用，完成结果通过事件回投 |
| 回调使用标识 | 注册数字回调 id，调用时投递事件，由拥有者查表执行 |
| 载荷所有权明确 | 发送方分配并挂载归还函数，接收方复制后归还 |
| 热路径使用二进制编码 | 目标格式为 CBOR 或 Protobuf，HTTP 边界当前使用 JSON |
| 卸载不回收地址空间 | 卸载只释放引用与停止事件泵，动态库在进程重启时回收 |
| 缺失即拒绝 | 权限、资源或服务不可用时返回失败，不降级为放行 |

### 请求处理流程

<p align="center">
  <img src="doc/diagrams/request-flow.zh.svg" alt="HTTP 请求处理流程" width="100%" />
</p>

Ktor 的 handler 运行在宿主协程中。它不直接调用插件，而是通过 `HostPump.request` 把请求放入通道并挂起；泵线程负责投递与回投；挂起由 `CompletableDeferred` 完成。`ApplicationCall`、`Continuation` 与 Ktor 上下文始终留在宿主运行时。

### 插件加载流程

<p align="center">
  <img src="doc/diagrams/plugin-load.zh.svg" alt="组件加载与启动流程" width="100%" />
</p>

### 资源与卸载语义

`.keel` 是 zip 包，包含根 `plugin.json`、按目标划分的动态库与 `resources/` 目录。资源不解包，宿主与插件按中央目录随机读取。宿主为每个插件维护带代次的 `ClasspathRef`，插件卸载时代次失效，旧引用读取会抛出 `ClasspathNotFoundException`。跨插件访问只能获得不透明引用，真实包路径保留在宿主。

Kotlin/Native 运行时无法安全卸载。`dlclose` 之后 TLS 与 GC 可能延迟崩溃，因此卸载只停止事件泵、注销路由与资源引用，动态库继续留在进程地址空间，最终由进程重启回收。

### 日志与诊断

`Log` 是统一日志门面。`moe.lolosia.keel.logger` 在 IR 阶段把 `Log.info(...)` 改写为携带调用点的形式，来源包含类名、文件、行号、包与函数。插件日志编码为 `LOG` 事件投回宿主，由宿主按同一行格式渲染。终端支持 ANSI 时按级别、模块名与来源类名着色；模块名默认使用清单中的插件名，`plugin.json.color` 可以指定插件模块列的 truecolor。

同一个编译器插件还为异常构造与 `throw` 插桩，记录创建点与抛出点。日志渲染时在异常头后输出 `Created at`、`Throwed at` 与 `Printed at`，跨运行时通过 `KeelErrorEntry` 传递创建时间与抛出点，宿主不再追加载体栈。

## 快速开始

### 环境要求

- JDK 21，用于运行 Gradle 与 KSP 处理器；产物本身不依赖 JVM
- 首次构建会下载 Kotlin/Native 工具链到 `~/.konan`；交叉编译 `linuxArm64` / `linuxX64`
  使用其中的 clang 与 sysroot，不需要 WSL
- 只有构建 `keel-thirdparty`（MariaDB Connector/C 与 codec）时才需要 CMake 与 Ninja
- 使用 `.keel` 打包与控制台插件管理不需要额外服务

### 构建宿主与示例插件

```powershell
gradlew -p keel-host linkDebugExecutableMingwX64
gradlew -p keel-example-hello keelPackage
```

产物位置：

```text
keel-host/build/bin/mingwX64/debugExecutable/keel-host.exe
keel-example-hello/build/keel/keel-example-hello-0.3.0-SNAPSHOT.keel
```

构建全部独立构建：

```powershell
gradlew buildAll
```

### 启动宿主

```powershell
.\keel-host\build\bin\mingwX64\debugExecutable\keel-host.exe `
    --plugins .\keel-example-hello\build\keel `
    --http=7180 `
    --serve
```

`--plugins` 指向包含 `.keel` 的目录；数据目录默认为启动工作目录（`config/`、`data/`、`logs/`），缓存目录默认为其中的 `.cache`。宿主会打印启动横幅、插件加载结果、健康检查结果与 HTTP 监听地址。停止时在控制台输入 `stop`，或按 `Ctrl+C` 触发优雅停机。

### 冒烟验证

```powershell
curl.exe -s http://127.0.0.1:7180/healthz
curl.exe -s http://127.0.0.1:7180/ping
curl.exe -s http://127.0.0.1:7180/hello
curl.exe -s -X POST -H "Content-Type: application/json" --data '{"name":"keel","count":1}' http://127.0.0.1:7180/echo
```

预期结果：

```text
ok
ok
hello from keel plugin
{"name":"keel","count":1}
```

`/healthz` 由宿主直接响应，不经过插件。`/ping` 走完整的事件泵往返：宿主投递 `PING`，插件回 `COMPLETE`，宿主再返回 HTTP 响应。

### 控制台命令

```text
help
plugins list
plugins info hello
plugins disable hello
plugins enable hello
plugins remove hello
stop
```

`help`、`stop` 与 `plugins` 是宿主内置命令。其它输入按插件启用顺序交给插件的 `onCommand`，插件返回 `false` 时继续询问下一个插件。

### 一次性验证

```powershell
.\keel-host\build\bin\mingwX64\debugExecutable\keel-host.exe `
    --plugins .\keel-example-hello\build\keel `
    --once
```

`--once` 在插件启动与健康检查后退出，适合自动化流水线。

### 检查插件包

```powershell
.\keel-host\build\bin\mingwX64\debugExecutable\keel-host.exe `
    --inspect .\keel-example-hello\build\keel\keel-example-hello-0.3.0-SNAPSHOT.keel
```

`--inspect` 读取清单与资源条目，并验证卸载后资源读取立即失效。

## 编写插件

### 1. 创建独立构建

在顶层新建 `keel-plugin-<id>/` 目录，并为它准备独立的 `settings.gradle.kts`、`build.gradle.kts`、源码与资源。插件构建必须声明依赖的构建期插件：

> 仓库内的最小完整示例是 `keel-example-hello/`；`keel-example-animal/` + `keel-example-dog/` 演示跨插件的 `@PublicApi`。示例目录不发布，只作为模板与编译校验。

```kotlin
pluginManagement {
    includeBuild("../keel-plugin-gradle-plugin")
    includeBuild("../keel-abi-gradle-plugin")
    repositories {
        maven("https://maven.aliyun.com/repository/public")
        gradlePluginPortal()
        mavenCentral()
    }
}

dependencyResolutionManagement {
    repositories {
        maven("https://maven.aliyun.com/repository/public")
        mavenCentral()
    }
    versionCatalogs {
        create("libs") { from(files("../gradle/libs.versions.toml")) }
    }
}

rootProject.name = "keel-plugin-myplugin"
```

在仓库内开发时，还需要把新目录加入根 [`settings.gradle.kts`](settings.gradle.kts) 的 `includeBuild` 列表，根构建才能替换 Maven 坐标并聚合任务。

### 2. 配置构建脚本

```kotlin
import moe.lolosia.keel.gradle.common.*

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    id("moe.lolosia.keel.plugin")
}

group = "moe.lolosia.keel.plugins"
version = libs.versions.keel.get()

keel {
    plugin {
        target("mingwX64")
    }
}

kotlin {
    mingwX64 { binaries.sharedLib { baseName = "keel-plugin-myplugin" } }
    linuxArm64 { binaries.sharedLib { baseName = "keel-plugin-myplugin" } }
    linuxX64 { binaries.sharedLib { baseName = "keel-plugin-myplugin" } }

    sourceSets {
        commonMain.dependencies {
            api("moe.lolosia.keel:keel-api:${libs.versions.keel.get()}")
        }
    }
}
```

`moe.lolosia.keel.plugin` 自动应用 ABI 静态库注入、日志编译器插件与 KSP，并注册 `keelPackage` 任务。插件工程只需要保留生命周期实现与 `plugin.json`。

### 3. 编写插件清单

清单放在 `src/commonMain/resources/plugin.json`，打包时复制到 `.keel` 根部：

```json
{
  "id": "hello",
  "name": "Hello Plugin",
  "color": "#FF8800",
  "version": "0.1.0",
  "abiVersion": 1,
  "entry": "keel_plugin_worker_main",
  "lib": {
    "mingwX64": "lib/mingwX64/keel_example_hello.dll"
  },
  "resources": "resources/",
  "requires": [],
  "authors": ["lolosia"],
  "description": "最小示例插件"
}
```

| 字段 | 必填 | 说明 |
| --- | --- | --- |
| `id` | 是 | 全局唯一标识，建议使用小写点分或短横线命名 |
| `version` | 是 | 插件版本，参与缓存目录分层 |
| `abiVersion` | 是 | 与宿主 ABI 兼容的主版本，当前为 `1` |
| `entry` | 是 | Worker 入口符号名，由 KSP 生成 |
| `lib` | 是 | 目标名到包内动态库路径的映射 |
| `resources` | 否 | 资源在包内的前缀，默认 `resources/` |
| `name` | 否 | 展示名，用于日志模块列 |
| `logTag` | 否 | 日志模块列覆盖值；缺失时回落 `name`，再回落 `id` |
| `provides` | 否 | 本插件提供的 SPI 能力，当前为 `authn` / `authz` |
| `color` | 否 | 日志模块列的 truecolor，支持 `#RRGGBB` 与 `#RGB` |
| `requires` | 否 | 依赖的能力名或插件 id；参与拓扑启动顺序，启用前校验 |
| `authors` | 否 | 作者列表 |
| `sha256` | 否 | 动态库或包的校验值，当前只读取不校验 |

### 4. 实现生命周期

```kotlin
package moe.lolosia.keel.plugins.hello

import moe.lolosia.keel.api.*
import moe.lolosia.keel.api.annotation.KeelPluginMain
import moe.lolosia.keel.api.command.*
import moe.lolosia.keel.api.web.*

@KeelPluginMain
class HelloPlugin : Plugin {

    private lateinit var context: PluginContext

    override fun onLoad(context: PluginContext) {
        this.context = context
        context.routes.register(RouteDescriptor("GET", "/hello", "hello#hello")) {
            HttpResponse(body = ResponseBody.Text("hello from keel plugin"))
        }
        context.routes.register(RouteDescriptor("POST", "/echo", "hello#echo")) { ctx ->
            HttpResponse(
                body = ResponseBody.Text(
                    text = ctx.request().body.decodeToString(),
                    contentType = "application/json; charset=utf-8",
                ),
            )
        }
        Log.info("loaded ${context.metadata.id}")
    }

    override fun onEnable() {
        Log.info("enabled")
        var ticks = 0
        var handle: TaskHandle? = null
        handle = context.scheduler.schedule(0, 1_000) {
            ticks++
            Log.info("tick $ticks")
            if (ticks == 3) handle?.cancel()
        }
    }

    override fun onDisable() {
        Log.info("disabled")
    }

    override fun onCommand(
        sender: CommandSender,
        command: Command,
        label: String,
        args: List<String>,
    ): Boolean {
        if (label != "hello") return false
        sender.sendMessage("hello ${args.joinToString(" ")}")
        return true
    }
}
```

`@KeelPluginMain` 标注的类必须实现 `Plugin` 并提供无参构造器。KSP 会生成固定的 C 入口 `keel_plugin_worker_main`，由 bootstrap 在事件泵线程上调用，开发者不需要手写入口胶水代码。

### 5. 打包与安装

```powershell
gradlew -p keel-example-hello keelPackage
```

产物结构：

```text
keel-example-hello-0.3.0-SNAPSHOT.keel
  plugin.json
  lib/mingwX64/keel_example_hello.dll
  resources/hello.txt
```

把 `.keel` 放入 `--plugins` 指定的目录，或在控制台执行：

```text
plugins install <keel 路径>
```

宿主会复制包、分配 `plugin_id` 并启动插件。`plugin_id` 只在当前进程内有效，持久化标识一律使用清单中的 `id`。

### 6. 注册路由

当前路由由插件在 `onLoad` 中手工注册：

```kotlin
context.routes.register(
    RouteDescriptor(
        method = "GET",
        path = "/user/{id}",
        routeId = "hello#user",
        permissions = listOf("hello.user.read"),
    ),
) { ctx ->
    val id = ctx.pathParameters()["id"]
    HttpResponse(body = ResponseBody.Bytes(ByteArray(0)))
}
```

路由匹配支持精确段与 `{name}` 段。请求进入插件时携带 `HttpRequest` 快照，字段如下：

| 字段 | 说明 |
| --- | --- |
| `method` | HTTP 方法 |
| `path` | 请求路径 |
| `query` | 查询参数，值为列表 |
| `headers` | 请求头 |
| `body` | 原始请求体字节 |
| `remoteAddress` | 客户端地址，当前未由宿主填充 |
| `traceId` | 追踪标识，当前未由宿主填充 |

响应使用 `HttpResponse`：

| 字段 | 说明 |
| --- | --- |
| `status` | HTTP 状态码 |
| `headers` | 响应头。`Content-Type` / `Content-Length` 由宿主统一写；插件给的其它头会以 `safeOnly = false` 转发 |
| `body` | `ResponseBody.Empty`、`Text`、`Bytes` 或 `Stream` |
| `envelope` | 对 `HttpResponse` 不生效：响应体原样写出；生成的控制器负责给普通业务对象包信封 |

注解式控制器由 `keel-router-ksp` 生成，注解包括 `@Controller`、`@GET`、`@POST`、`@PUT`、`@DELETE`、`@PATCH`、`@Path`、`@Query`、`@Header`、`@Body` 与 `@Permission`。处理器会生成路由表、参数绑定、JSON 信封与权限节点；手工 `ctx.routes.register` 仍然可用。Host 分发前会校验路由声明的 `RouteDescriptor.permissions`。

### 7. 使用调度器

```kotlin
val handle = context.scheduler.schedule(delayMillis = 100, periodMillis = 1_000) {
    Log.info("periodic task")
}
handle.cancel()
```

调度器绑定插件 Worker 线程。延时与周期任务只在该线程执行，取消不会提前唤醒事件泵，最多空跑一次。长耗时任务应拆成多次短任务，避免占住事件泵。

### 8. 读取资源

`keel-classpath` 可以直接读取目录或 zip：

```kotlin
val classpath = classpathFromDirectory("src/commonMain/resources")
val text = classpath.read("hello.txt")?.decodeToString()
```

插件上下文中的 `ctx.classpath` 已声明为同一个只读接口。插件侧读取已经接通：经反向请求 Host，自身 `.keel` 优先、缺失回落宿主；跨插件用 `ctx.classpath.of("other")`，拿到不透明引用，卸载后旧引用立即失效。

### 9. 输出日志

```kotlin
Log.info("plugin started")
Log.warn("configuration is missing")
Log.error("request failed", cause = exception)
```

`Log` 会经过编译器插件改写，日志行包含类名与行号。`context.logger` 保留为兼容入口，不带调用点信息。插件模块列默认取 `plugin.json.logTag`，缺失时回落 `name`，再回落 `id`。

## 构建期工具链

| 工具 | 类型 | 作用 |
| --- | --- | --- |
| `moe.lolosia.keel.classpath` | Gradle 插件 | 把各源集资源合并为 `classpath.zip`，经 `windres` 或 `objcopy` 嵌入可执行文件 |
| `moe.lolosia.keel.plugin` | Gradle 插件 | 生成 `.keel` 包，自动应用 ABI、日志与 KSP |
| `moe.lolosia.keel.abi` | Gradle 插件 | 解出 `libkeel_abi.a` 与头文件，挂接链接参数与导出列表 |
| `moe.lolosia.keel.logger` | Gradle 插件 | 把日志编译器插件挂到 Kotlin/Native 编译 |
| `moe.lolosia.keel.publish` | Gradle 插件 | 注册自建 Maven 发布仓库 |
| `moe.lolosia.keel.database` | Gradle 插件 | 接线 `keel-orm-ksp`、ORM 依赖与构建期方言 |
| `moe.lolosia.keel.thirdparty` | Gradle 插件 | 解包按目标的原生库 zip，挂接 cinterop / linkerOpts，并做许可门禁 |
| `moe.lolosia.keel.bundle` | Gradle 插件 | 由 `keel.plugin` 自动应用；把预编译 launcher 与插件 bundle 注入单文件 |
| `keel-plugin-ksp` | KSP 处理器 | 从 `@KeelPluginMain` 生成 `keel_plugin_worker_main` |
| `keel-router-ksp` | KSP 处理器 | 从控制器注解生成路由表 |

### 资源嵌入

```kotlin
import moe.lolosia.keel.gradle.common.*

keel {
    classpath {
        target("mingwX64")
        compressed = false
        windows {
            productName = "Keel Modular Web Framework"
        }
    }
}
```

普通的可执行文件、动态库与共享库使用这条链路。插件不使用 `classpath.zip`，资源作为 `.keel` 包的一部分交付。

### 插件打包

```kotlin
import moe.lolosia.keel.gradle.common.*

keel {
    plugin {
        target("mingwX64")
        buildType = "RELEASE"
        autoAddClasspathFull = true
    }
}
```

`buildType` 决定打包 `DEBUG` 还是 `RELEASE` 动态库。`target` 为空时按宿主平台选择 `mingwX64`、`linuxArm64` 或 `linuxX64`。

### ABI 注入

```kotlin
import moe.lolosia.keel.gradle.common.*

keel {
    abi {
        export("my_worker_entry")
    }
}
```

默认导出 `keel_plugin_bootstrap`、`keel_plugin_shutdown` 与 `keel_plugin_worker_main`。只有使用自定义 Worker 入口名时才需要追加导出符号。Windows 上 Kotlin 的 `@CName` 符号不会自动进入 PE 导出表，打包过程依赖 ABI 插件生成的 `.def` 文件。

### 日志改写

```kotlin
import moe.lolosia.keel.gradle.common.*

keel {
    logger {
        enabled = true
        exceptionTrace = true
    }
}
```

`exceptionTrace` 控制是否为异常构造与 `throw` 插桩。关闭后日志不再输出创建点与抛出点。

### 单文件产出

`moe.lolosia.keel.bundle` 由 `moe.lolosia.keel.plugin` 自动应用。开启后产出单个可执行文件，内嵌预编译 launcher、本插件与 `include(...)` 的包：

```kotlin
keel {
    plugin {
        executable {
            enabled = true
            name = "myapp"
            dataMode = KeelDataMode.PROGRAM
            include(file("libs/keel-database-mariadb-0.2.0.keel"))
            include(project(":keel-example-hello"))
        }
    }
}
```

Windows 写进 PE 资源，Linux 追加 32 字节文件尾 trailer。`.keel` 与资源都在内存里打开，只有动态库会物化到缓存目录。

## 命令行

| 参数 | 说明 |
| --- | --- |
| `--plugins <目录>` | 扫描目录中的 `.keel` 并启动插件 |
| `--once` | 启动与健康检查后退出 |
| `--serve` | 常驻运行，直到控制台 `stop` 或中断信号 |
| `--serve-ms=<毫秒>` | 运行固定时长后优雅停机 |
| `--http=<端口>` | 启动 Ktor CIO 监听端口 |
| `--inspect <路径>` | 检查单个 `.keel` 的清单与资源 |
| `--watchdog` | 内部看门狗进程入口，通常由宿主自动拉起 |

`--plugins` 的第二个位置参数是缓存目录，缺省值为 `<数据目录>/.cache`，动态库按 `<id>/<version>/` 存放。

### 运行期目录

| 目录 | 内容 |
| --- | --- |
| `dataRoot` | `application.yaml`、`config/plugins/<id>.yaml`、插件存储 `<dataRoot>/data/<id>/`、按日日志 `<dataRoot>/logs/` |
| `cacheRoot` | 物化的动态库与每次加载独占的资源目录；可以整体删除 |

两者默认都落在程序目录：`--plugins` 模式取启动工作目录（`keelRun` 是 `build/keel-run`），
单文件模式取可执行文件所在目录。桌面应用可以在构建期设
`dataMode = KeelDataMode.USERDATA`（`import moe.lolosia.keel.gradle.plugin.KeelDataMode`），
把用户目录写成默认值，不依赖用户配置环境变量；目录名取 `appId`（默认工程名，与产物文件名无关）。
用 `KEEL_DATA_HOME` / `KEEL_CACHE_HOME` 可以分别重定向，
`KEEL_HOME` 仍是 `KEEL_DATA_HOME` 的别名。程序目录不可写时回退到按 app id 隔离的用户目录
（Windows `%LOCALAPPDATA%\<app-id>`，Linux `$XDG_DATA_HOME/<app-id>` 与对应的缓存根）。

## 构建任务

| 任务 | 说明 |
| --- | --- |
| `gradlew buildAll` | 构建所有独立 Gradle 构建 |
| `gradlew -p keel-host linkDebugExecutableMingwX64` | 构建 Windows 调试宿主 |
| `gradlew -p keel-host linkReleaseExecutableLinuxArm64` | 构建 arm64 发布宿主 |
| `gradlew -p keel-host linkReleaseExecutableLinuxX64` | 构建 x64 发布宿主 |
| `gradlew -p keel-launcher linkReleaseExecutableMingwX64` | 构建 Windows 单文件发行版入口 |
| `gradlew -p keel-example-hello keelPackage` | 打包示例插件（debug） |
| `gradlew -p keel-example-hello keelPackageRelease` | 打包示例插件（release + strip） |
| `gradlew -p keel-example-hello keelRun` | 组装 `build/keel-run` 并启动宿主 |
| `gradlew -p keel-thirdparty compileAll` | 从源码交叉编译全部原生依赖 |
| `gradlew -p keel-thirdparty publishToMavenLocal` | 发布原生依赖 zip |
| `gradlew publishAllToMavenLocal` | 把全部可发布工件发到 `~/.m2` |
| `gradlew -p keel-api build` | 构建插件契约 |
| `gradlew -p keel-example-hello build` | 验证消费方能够编译 |

单独构建某个目录时，跨目录依赖通过 Maven 坐标获取。本地验证可以用 `--include-build=../keel-api` 之类的参数提供被依赖工程，根 composite 构建会自动完成替换。

### 发布

发布地址与凭据只写入本机 `local.properties`：

```properties
keel.repo=http://<maven-host>/repository/keel
keel.username=<user>
keel.password=<password>
```

发布顺序如下：

```text
构建期插件与 KSP 处理器
  → keel-thirdparty（sqlite / mariadb / bcrypt / zstd）
  → keel-abi
  → keel-classpath
  → keel-api
  → keel-database-api
  → keel-orm
  → keel-classpath-full
  → keel-host
  → keel-database-*
  → 业务插件及其 api 工件
  → keel-launcher
```

本地可以直接用 `gradlew publishAllToMavenLocal` 完成整套发布。构建期工具各自在自己的 `build.gradle.kts` 中配置发布仓库。功能插件应用 `moe.lolosia.keel.publish`，不要在业务构建中手写 `publishing {}`。修改 `keel-api` 后必须确认所有消费方重新编译。

## 部署形态

运行期只需要宿主可执行文件与插件目录：

```text
/opt/keel/
  keel-host
  plugins/
    hello-0.2.0.keel
  config/
    plugins/
  data/
  logs/
  .cache/
```

以 `--http=<端口> --plugins <目录> --serve` 常驻。宿主不依赖 JVM，也不要求目标机安装 Kotlin 运行时。停止时发送中断信号或在控制台输入 `stop`，宿主会先停止 HTTP，再逐个停用插件。

systemd 单元可以直接以宿主可执行文件作为 `ExecStart`，工作目录指向部署目录；容器部署时挂载宿主、插件目录与端口即可。启动失败、插件加载失败与请求错误都会写入日志文件，日志按日切分在数据目录的 `logs/` 下。

## 目录结构

```text
keel/
├── build.gradle.kts                 根构建，仅聚合 includeBuild
├── settings.gradle.kts              composite build 列表
├── gradle/libs.versions.toml        唯一版本来源
├── keel-gradle-common/              共享的 keel { } 根容器
├── keel-abi/                        C ABI 头文件、事件队列、bootstrap 与静态库
├── keel-abi-gradle-plugin/          ABI 静态库注入
├── keel-api/                        插件契约与插件侧运行时
├── keel-classpath/                  只读资源层
├── keel-classpath-full/             宿主注册表与跨模块资源引用
├── keel-classpath-gradle-plugin/    资源合并与可执行文件嵌入
├── keel-database-api/               数据库 ABI 与插件侧门面
├── keel-orm/                        ORM 运行时
├── keel-orm-ksp/                    实体 Meta / 列扩展生成
├── keel-database-gradle-plugin/     数据库 / ORM 接线
├── keel-database-sqlite/            SQLite 能力包
├── keel-database-mariadb/           MariaDB 能力包
├── keel-thirdparty/                 第三方原生库的源码构建
├── keel-thirdparty-gradle-plugin/   原生库消费接线与许可门禁
├── keel-host/                       宿主
├── keel-launcher/                   单文件发行版入口
├── keel-logger-compiler-plugin/     日志调用点 IR 改写
├── keel-logger-gradle-plugin/       挂载日志编译器插件
├── keel-plugin-gradle-plugin/       .keel 打包与单文件注入
├── keel-example-hello/               示例插件
├── keel-plugin-basic-biz/           默认用户 / 账户 / 设置插件
├── keel-plugin-basic-rbac/          可替换的 RBAC 实现
├── keel-plugin-ksp/                 Worker 入口与 api 工件生成
├── keel-publish-gradle-plugin/      发布仓库注册
├── keel-router-ksp/                 路由表生成
└── doc/                             设计与计划
```

顶层目录都是独立 Gradle 构建。每个目录都可以单独 clone 出来构建，跨目录依赖从 Maven 获取。依赖方向为 `keel-api ← keel-host ← keel-launcher` 与 `keel-api ← keel-plugin-*`，构建期工具独立于运行时。任何目录都不得读取兄弟目录中的源文件，跨目录只能通过 Maven 坐标或构建产物。

## 当前状态

Keel 处于 `0.3.0-SNAPSHOT`。宿主、C ABI、插件加载、HTTP 路由、日志、配置、认证、存储、数据库 / ORM 与打包链路已经可以运行，下表逐项记录状态。

| 能力 | 状态 | 说明 |
| --- | --- | --- |
| 插件扫描、校验、加载与启停 | 可用 | `.keel` 目录、动态库缓存与失败隔离 |
| C ABI 事件泵与请求应答 | 可用 | 队列、`correlation`、健康检查、日志、HTTP 与控制台 |
| 跨插件共享对象 | 可用 | `@PublicApi` v2（含 contract-first）、Host 逻辑句柄表、CBOR 线格式、自动释放 |
| C ABI 句柄表（`handle_new` / `retain` / `release`） | 契约已定义 | 尚未接入；`@PublicApi` 不依赖它 |
| `CallbackRegistry` | 契约已定义 | 尚未接入 |
| 插件依赖排序 | 可用 | `requires` 参与拓扑启动、反序停用，并在启用前校验依赖 |
| 单端口 HTTP 与手工路由 | 可用 | `ctx.routes.register`、路径参数与 JSON 线格式 |
| 调度器与协程作用域 | 可用 | 延时、周期、取消与绑定 Worker 的 `ctx.scope` |
| 日志调用点与异常诊断 | 可用 | IR 改写、配色、创建点与抛出点 |
| `.keel` 打包与控制台插件管理 | 可用 | `keelPackage`、`plugins` 子命令与 `--inspect` |
| 资源层 | 可用 | 宿主注册表 + 插件侧反向读取，卸载后按代次失效 |
| 跨模块服务调用 | 可用 | `@PublicApi` codegen（`ctx.xxx` / `ctx.xxxOrNull`）+ Host 句柄路由，CBOR 载荷 |
| 配置读写 | 可用 | Host YAML（写入保留注释）+ `ctx.config` / `ctx.server.config` |
| 插件存储 | 可用 | 每插件命名空间下的 `read` / `write` / `delete` |
| 注解路由生成 | 可用 | `@Controller` / `@GET` 等生成 `KeelPluginRoutes` |
| 权限判定 | 可用 | Host 认证 / 授权中间件 + `authn` / `authz` SPI，401 / 403 / 503；含默认 RBAC 实现 |
| 数据库能力包 | 可用 | SQLite + 真实 MariaDB Connector/C 后端（mingwX64 / linuxX64 / linuxArm64，Linux 的 OpenSSL 运行库随包） |
| ORM | 可用 | `@Table` → `EntityMeta` / 类型安全列 / `OrmMetaBootstrap`；查询 / CRUD / 分页 / 事务 / 关联补全 / 对象图 / 批量 / 流式 / 子查询 |
| `Context` 数据库扩展 | 可用 | `ctx.database` / `transaction` / `execute` / `query(sql)`；缺包时 503 |
| JSON 信封与响应头 | 可用 | 生成的控制器会包 JSON 信封；插件响应头已能写到客户端 |
| 流式响应 | 可用 | `ResponseBody.Stream` 已接入 HTTP 分发，Host 分块回写 |
| 出站 HTTP / WebSocket | 可用 | `ctx.http`：低层 `request` 返回 `Flow<ByteArray>`；高层 `get/post/eventSource/ws`，`rawResponse` 可切信封；Host 统计 + `outbound` 中间件 |
| release 宿主 | 可用 | mingwX64 / linuxX64 / linuxArm64 均已冒烟 |
| 单文件内嵌插件 | 可用 | 预编译 launcher + 内存 bundle；Windows PE 资源与 Linux trailer 均验证 |
| 发布产物 | 可用 | `gradlew publishAllToMavenLocal`；业务插件应用 `moe.lolosia.keel.publish` |
| 自动化测试 | 未接入 | 以编译、`--inspect` 与启动冒烟验证 |

## 延伸阅读

| 文档 | 内容 |
| --- | --- |
| [AGENTS.md](AGENTS.md) | 代码风格、构建边界与硬性约定 |
| [doc/roadmap.md](doc/roadmap.md) | DEMO、P0、P1、P2 的目标与验收标准 |
| [doc/abi-design.md](doc/abi-design.md) | C ABI、Worker、句柄、事件泵与内存规则 |
| [doc/web-design.md](doc/web-design.md) | 单端口路由、请求上下文、中间件与流式响应 |
| [doc/classpath-design.md](doc/classpath-design.md) | 资源命名空间、`.keel` 包与卸载语义 |
| [doc/config-design.md](doc/config-design.md) | 配置分层、注释保留与插件配置隔离 |
| [doc/authz-design.md](doc/authz-design.md) | 权限契约与 RBAC 插件边界 |
| [doc/codegen-design.md](doc/codegen-design.md) | 零样板模块互访与代码生成 |
| [doc/contract-first-public-api.md](doc/contract-first-public-api.md) | contract-first `@PublicApi`、Context 组件化与共享对象释放 |
| [doc/database-orm-plan.md](doc/database-orm-plan.md) | 数据库能力 ABI、ORM 运行时与分阶段验收 |
| [doc/basic-stack-design.md](doc/basic-stack-design.md) | 数据库 / RBAC / basic-biz 边界与宿主强制点 |
| [doc/thirdparty-licensing.md](doc/thirdparty-licensing.md) | 原生依赖 manifest、工件布局与许可规则 |
| [doc/capability-design.md](doc/capability-design.md) | 能力插件与稳定 C ABI |
| [doc/前序讨论.md](doc/前序讨论.md) | 可行性讨论、硬约束与风险清单 |

## 许可证

Keel 使用 [MIT License](LICENSE)。第三方组件的名称、版本、许可与用途见 [THIRD-PARTY-NOTICES.md](THIRD-PARTY-NOTICES.md)。
