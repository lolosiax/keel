# 桌面应用的 HTTP 端口与进程 / 窗口模型

> 问题背景：两个独立的桌面 keel 应用（如 `kigers-live-helper` 与 `lolosia-live`）同时启动时会因
> 7191 端口冲突崩溃，即使其中一个应用完全不需要 HTTP；另外把两个 `.keel` 合并进同一个 Host
> 时会得到一个进程打开两个窗口。本文记录根因、临时规避手段与后续方案。

## 1. 现象

| 场景 | 结果 |
| --- | --- |
| 同时启动 `KigerLiveHelper.exe` 与 `LolosiaLive.exe` | 第二个进程因端口 7191 被占用崩溃（或窗口已弹出后崩溃） |
| 把两个 `.keel` 放进同一个可执行文件 / 同一个 `plugins/` 目录 | 一个 Host 进程加载两个 UI 插件，各自打开一个 WebView2 窗口 |
| 希望某个桌面应用完全不监听端口 | 当前没有关闭 HTTP 的配置或启动参数 |

这两个应用都配置了 `KeelDataMode.USERDATA` 且 `appId` 不同（`klive` / `lolosia-live`），
数据根（`%LOCALAPPDATA%\<appId>`）本来就是隔离的；真正冲突的是 Host 默认监听的 HTTP 端口。

## 2. 根因定位

### 2.1 bundle 模式默认开启 HTTP 且固定 7191

- `keel-host/src/nativeMain/kotlin/moe/lolosia/keel/host/Plugins.kt:129-142`
  `resolveHttpPort(httpPort, bundle != null)` 的优先级为
  `--http` > `KEEL_HTTP_PORT` > `application.yaml:server.port` > 默认值；
  内嵌 bundle 模式在没有任何端口来源时直接返回 `DEFAULT_HTTP_PORT = 7191`。
- `keel-host/src/nativeMain/kotlin/moe/lolosia/keel/host/HostRuntime.kt:31-36`
  只要端口非空就调用 `HostHttp.start(it, …)`。
- `keel-host/src/nativeMain/kotlin/moe/lolosia/keel/host/HostHttp.kt:115-126`
  监听地址固定 `0.0.0.0`；`HostHttp.kt:316-320` 在 `server.start(wait = false)` 后调用
  `resolvedConnectors()` 等待绑定完成，端口被占用时异常直接向上抛出，主线程未捕获，进程退出。

### 2.2 启动顺序：窗口先弹出，HTTP 后绑定

`startHost`（`Plugins.kt:78-130`）先执行 `HostPlugins.loadAll(bundle)`，
而 `loadAll` 内部会按依赖拓扑执行每个插件的 `onEnable`
（`keel-host/src/nativeMain/kotlin/moe/lolosia/keel/host/plugin/HostPlugins.kt:144-150`）。
UI 插件在 `onEnable` 中通过各自的 WebView2 DLL 打开窗口
（如 `kigers-live-helper/keel-plugin-klive/.../KlivePlugin.kt:53-64`），
之后 `startHost` 最后一行才调用 `HostRuntime.run` 启动 HTTP。
因此第二个实例往往是「窗口已经出现，然后因端口绑定失败崩溃」。

### 2.3 Gradle 与启动参数缺少控制

- `keel-plugin-gradle-plugin/src/main/kotlin/moe/lolosia/keel/gradle/plugin/KeelExecutableExtension.kt`
  只有 `enabled` / `console` / `name` / `dataMode` / `appId` / `buildType` / `compression` 等配置，
  没有 HTTP 开关或端口配置。
- `keel-plugin-gradle-plugin/src/main/kotlin/moe/lolosia/keel/gradle/plugin/KeelPluginExtension.kt:82-83`
  的 `runPort = 7191` 只用于 `keelRun`，且运行任务总是传 `--http=$port`；
  单 exe 运行时不带参数，只能走 bundle 默认的 7191。
- `keel-host/src/commonMain/kotlin/moe/lolosia/keel/host/Main.kt:191-214`
  的 `parseRunOptions` 只识别 `--http=<数字>`，没有 `off` / `--no-http` 语义。

### 2.4 应用是否真的需要 HTTP

- `kigers-live-helper`：`plugin.json` 没有 `mounts`，插件源码也没有注册路由；
  控制面板由 WebView2 虚拟主机 `https://klive.local/index.html` 直接拦截提供，
  **完全不需要 HTTP 服务**。
- `lolosia-live`：控制面板同样走 WebView2 虚拟主机
  `https://lolosia-live.local/index.html`；但 `plugin.json` 挂载了 `/live/`，
  并提供 `/live/api/*`，用于 LiveHime 浏览器源加载覆盖层，需要 HTTP。
  另外 `core/.../LiveSettings.kt:11` 与 `keel-plugin-live/.../SceneWriter.kt:56,82`
  把 `http://127.0.0.1:7191/live` 写死，端口变化时需要一并改为运行期派生。

### 2.5 一个进程两个窗口

Host 支持一次加载多个插件。每个 UI 插件在自己的 `onEnable` 里调用自己的 WebView2 DLL 开顶层窗口，
没有「应用窗口归属」「单实例」「多窗口生命周期」等概念，所以把两个 UI 插件放进同一个 bundle
自然会得到一个进程两个窗口。共享一个 Host 还意味着共享 `application.yaml`、日志与 dataRoot，
对两个独立桌面应用并不合适；当前也没有强制「一个 exe 只承载一个前台应用插件」。

## 3. 临时规避

不改代码的前提下：

- 为不需要 HTTP 的应用传 `--http=0`（或 `KEEL_HTTP_PORT=0` / `application.yaml` 写 `server.port: 0`），
  让 Ktor 绑定随机端口。当前日志会打印 `0`，真实端口只出现在 Ktor 的 `Responding at` 日志中。
  这只是随机端口，Ktor 仍会启动。
- `lolosia-live` 需要固定端口时传 `--http=7192`，并把它的 `overlayBaseUrl` 改成
  `http://127.0.0.1:7192/live`；`kigers-live-helper` 用 `--http=0`。
- 不要在同一个单 exe 或同一个 `plugins/` 目录里放两个 UI 应用插件；桌面应用保持独立进程。

## 4. 方案设计

### 4.1 HTTP 改为应用声明，默认关闭 / AUTO

在 `KeelExecutableExtension` 增加 HTTP 配置对象：

```kotlin
keel {
    plugin {
        executable {
            http {
                enabled = false     // true / false / auto
                port = 7191         // 0 表示随机
                host = "127.0.0.1"  // 桌面应用默认只绑本机
            }
        }
    }
}
```

- 配置结果写入 `bundle.json`（Host 打开内嵌 bundle 时已在内存中）或新增 PE 资源 / footer 字段。
- 运行期端口优先级保持：
  `--http` > `KEEL_HTTP_PORT` > `application.yaml:server.port` > bundle 默认 > AUTO。
- `AUTO` 语义：插件加载完成后，仅当存在真正注册了 HTTP 路由 / WebSocket / SSE /
  site mount 的插件时才启动 HTTP。这样 `kigers-live-helper` 自动不占端口，
  `lolosia-live` 因 `/live/` 挂载自动开启。
- 增加显式关闭：`--http=off` / `--no-http` / `KEEL_HTTP_PORT=off` / `server.port: off`。
- `keelRun` 的 `runPort` 支持 `off`，不再无条件追加 `--http=7191`。
- 桌面应用默认只监听 `127.0.0.1`，避免防火墙弹窗和局域网暴露；需要对外服务时显式配置 `0.0.0.0`。

### 4.2 随机端口与真实端口暴露

- 允许 `port = 0`；绑定完成后从 `server.engine.resolvedConnectors()` 读取真实端口，
  日志打印真实端口而不是原始的 `0`。
- 通过 `KeelServer` 暴露 `httpPort` / `httpBaseUrl`（或写 `<dataRoot>/http-endpoint.json`
  供外部工具读取）。
- `lolosia-live` 的 `LiveSettings.overlayBaseUrl` 默认值、`LiveApi.overlayUrlTemplate`
  与 `SceneWriter` 改为从运行期端口派生，不再硬编码 7191，这样随机端口也能正确写入场景与覆盖层地址。
- HTTP 绑定失败不应让窗口应用整体崩溃：桌面场景下记录错误后继续运行（或按配置严格失败）。
  更理想的是把 HTTP 端口判定与绑定提前到插件 `onEnable` 之前，避免「窗口弹出后才崩溃」。

### 4.3 进程与窗口模型

- 约定「一个单 exe = 一个前台应用插件 + 若干无窗口能力插件」。
  可在 `plugin.json` 增加 `kind: "app" | "plugin" | "capability"`（或 `ui: true` 标记），
  构建期打包 `executable.include(...)` 时若出现多个 app 插件直接报错，避免误合并。
- 桌面应用之间保持多进程：天然获得崩溃隔离、独立数据目录与日志。
- 为单 exe 增加按 `appId` 的单实例保护：
  - Windows：命名互斥量 `Local\keel-<appId>`；
  - Linux：dataRoot 下的锁文件（记录 pid）。
  第二次启动时激活已有窗口或直接退出，避免同一应用双击两次产生两个窗口 / 抢占端口。
- 如果将来确实要「一个进程多个窗口」，应由 Host 提供统一的窗口管理
  （一个主 Shell + 面板 / 标签页）并定义窗口与 Host 的生命周期，而不是每个 UI 插件各自开顶层窗口。
  该方向不作为默认方案：原生 UI 插件各自持有 UI 线程与 Win32 消息循环，单个插件异常会拖垮全部窗口。

## 5. 建议的落地顺序

1. HTTP opt-in / AUTO、关闭语法与 bundle 配置（解决两个桌面应用同时启动冲突）。
2. 端口 0 随机绑定与真实端口暴露，去掉 `lolosia-live` 的 7191 硬编码。
3. 单实例互斥与打包期「单 app 插件」校验。
4. （可选）Host 统一窗口管理，支持一个进程承载多个面板。

## 6. 待确认问题

- `AUTO` 判定应只看已加载插件注册的 HTTP 能力，还是允许插件 manifest 显式声明 `http: true/false` 覆盖？
- `lolosia-live` 覆盖层地址是否需要稳定固定端口（供 LiveHime 场景长期引用），还是接受随机端口 +
  每次写场景时自动更新地址？
- 桌面应用绑定失败时默认「降级继续」还是「提示后退出」？是否需要按应用配置严格模式？

## 7. 已落地（HTTP 端口部分）

### 7.1 Gradle 配置

不需要端口的桌面应用（如 `kigers-live-helper`）：

```kotlin
keel {
    plugin {
        executable {
            http { enabled = false }
        }
    }
}
```

需要固定端口的应用（如 `lolosia-live`）：

```kotlin
keel {
    plugin {
        executable {
            http {
                enabled = true
                port = 7192
                host = "127.0.0.1"
            }
        }
    }
}
```

不写 `http {}` 时默认 `enabled = null`（AUTO：只有加载的插件真的注册了路由 / 站点挂载，
或插件在 `plugin.json` 声明 `"http": true` 时才启动 HTTP；默认只绑 `127.0.0.1`）。
配置会写进 `bundle.json.http`（`mode` = `auto`/`on`/`off`，`port`，`host`）。

`keelRun` 的 `runPort` 支持 `null`（或 `-Pkeel.run.port=off`）关闭 HTTP（传 `--http=off`）；
`keelRunJvm` 同样支持 `--http=off`。

### 7.2 运行期端口决策

优先级从高到低：

1. 命令行 `--http=<端口>` / `--http=off` / `--no-http`
2. 环境变量 `KEEL_HTTP_PORT=<端口>|off`
3. `application.yaml` 的 `server.port`（`<端口>|off`）与 `server.host`
4. 插件声明需要端口：`plugin.json` 的 `"http": true` —— 会**绕过 bundle 的关闭 / AUTO 默认**
5. bundle 的 `http` 配置：`on` 总是启动；`auto` 仅当存在路由 / WebSocket 路由 / 站点挂载 /
   根跳转时启动；`off` 关闭（来自 gradle `enabled = false`）
6. 其余（含 `--plugins` 模式未指定端口）不启动

显式来源（1/2）端口被占用时报错、不换端口；其余来源（3/4/5）遇到占用会自动分配一个可用端口。

### 7.3 端口分配与写回配置

- 启动时若首选端口被占用，自动改用随机可用端口（`port = 0` 同理），并把**实际端口**写回
  `<dataRoot>/application.yaml` 的 `server.port`（值未变时不写文件）；
- 同时写 `<dataRoot>/http-endpoint.json`：`{ "host": "...", "port": 7191, "url": "http://127.0.0.1:7191" }`，
  供外部工具读取真实端口；监听 `0.0.0.0` 时 `url` 的主机名回填为 `127.0.0.1`；
- 插件读取实际端口：`ctx.server.config.read(Int.serializer(), "server.port")`（主线配置）；
- HTTP 绑定失败只记录错误、不再拖垮整个进程（避免窗口已弹出后崩溃）。

### 7.4 尚未落地

- 单实例互斥（Windows 命名互斥量 / Linux 锁文件）与打包期「一个 exe 只承载一个前台应用插件」校验；
- Host 统一窗口管理；
- `lolosia-live` 自身的 7191 硬编码改造与 `kigers-live-helper` 构建脚本调整（对应仓库不在本机）。
