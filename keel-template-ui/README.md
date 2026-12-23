# keel-template-ui

`keel-ui` 公共 UI 运行时与 `keel-ui-ksp` 代码生成的配置测试模板。

## 结构

| 子模块 | 作用 |
| --- | --- |
| `core` | 插件（Native）与页面（wasmJs）共享的 `@Serializable` DTO 和 `@UiApi` 接口；KSP 在此生成 `TemplateUiProxy` / `TemplateUiDispatcher` |
| `ui` | Compose Multiplatform wasmJs 页面；页面代码只面向 `TemplateUiApi` 接口，用 `suspend` 直接调用 |
| `plugin` | keel 插件；实现 `TemplateUiApi`，注册生成的 Dispatcher，启动前用 `LocalUiTransport` 跑一次完整 RPC 自检；打包 `ui` 产物到 `resources/ui/` |

## 构建与测试

仓库根目录（composite 构建会自动替换本地工程）：

```powershell
gradlew -p keel-ui build
gradlew -p keel-ui-ksp build
gradlew -p keel-template-ui build
```

单独构建 `keel-template-ui` 前需要先把新工件发到本机 Maven：

```powershell
gradlew -p keel-ui publishToMavenLocal
gradlew -p keel-ui-ksp publishToMavenLocal
```

启动插件（先准备 mavenLocal 中的 Host 与 `keel-plugin-webview` 工件；`keelRun` 在 `plugin` 子工程）：

```powershell
gradlew -p keel-template-ui :plugin:keelRun
# 冒烟测试：关闭 HTTP，8 秒后自动退出；会打开通用 WebView2 窗口并加载模板页
gradlew -p keel-template-ui :plugin:keelRun "-Pkeel.run.serveMs=8000" "-Pkeel.run.port=off"
```

日志中应看到：

- `UI 已注册：apis=template page=main entry=index.html`
- `Host UI 页面：template-ui/main`
- `UI RPC 自检：before=TemplateState(...) echo=hello keel-ui/13 ping=pong ...`
- `Host UI_CALL 自检：pong=pong state=TemplateState(...)`（经 Host `UI_CALL` → 目标插件 Worker 的完整路由）
- `WebView 窗口已启动：pages=template-ui/main` 与 `WebView 壳已就绪，返回 1 个页面`（模板页在通用 WebView2 壳里通过 `WasmUiTransport` 调用插件）

## 浏览器预览页面

`ui` 的 wasmJs 产物在 `ui/build/dist/wasmJs/productionExecutable/`，用静态服务器打开 `index.html` 即可。
没有 WebView2 桥时页面会退回 `MockTemplateUiApi`；接入通用 WebView 壳后，同一份页面会自动通过
`WasmUiTransport` 调用插件侧的 `TemplateUiDispatcher`。

## 配置点

- `core`：`@UiApi("template")` 的 id 决定 RPC 路由；方法约束见 `keel-ui-ksp` 的 v1 说明
  （suspend、0/1 参数、Unit/基础类型/`@Serializable` 类）。
- `ui`：`WasmUiTransport` 外层 JSON 信封 + base64 CBOR；`KeelUiClient(pluginId = "template-ui")`
  指定默认目标插件。
- `plugin`：`ui/` 资源由 `copyUi` 同步；页面元信息在 `TemplateUiPlugin.PAGE`。
