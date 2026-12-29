package moe.lolosia.keel.api

import kotlinx.coroutines.*
import moe.lolosia.keel.api.callback.*
import moe.lolosia.keel.api.config.*
import moe.lolosia.keel.api.host.*
import moe.lolosia.keel.api.http.WebClient
import moe.lolosia.keel.api.res.*
import moe.lolosia.keel.api.scripts.Scripts
import moe.lolosia.keel.api.share.*
import moe.lolosia.keel.api.web.*
import moe.lolosia.keel.classpath.*

/**
 * 宿主注入给插件的运行时上下文。
 *
 * 这里的对象都活在**插件自己的运行时**里，由插件的 Worker 线程构造；
 * 不要把它（或其字段）传出当前运行时，传给别的插件一律走事件 / 消息。
 */
interface PluginContext {

    /**
     * 本插件的元信息，来自 `plugin.json`，由宿主读取后注入。
     */
    val metadata: PluginMetadata

    /**
     * 插件 → Host 的通道：单向通知与带 correlation 的反向请求。
     *
     * 反向请求可以从任意插件线程调用：不在 Worker 上时经 broker 投递，
     * 等待期间不会阻塞事件泵；同步签名在非 Worker 线程上会退化为阻塞等待。
     */
    val host: HostLink

    val server: KeelServer

    /**
     * 出站 HTTP：低级 `request` 返回 `Flow<ByteArray>` 响应体，
     * 高级 `get` / `post` / `eventSource` / `ws` 见 `moe.lolosia.keel.api.http`。
     *
     * 请求由 Host 代发，插件不直接链接 Ktor / libcurl / WinHTTP；Host 统一记录统计，
     * 并允许脚本中间件按 `outbound` 阶段观察 / 改写 / 拦截。
     */
    val http: WebClient

    /**
     * 本地回调表；生成的客户端用它把函数类型参数换成数字 id。
     */
    val callbacks: CallbackRegistry

    /**
     * `@PublicApi` 共享对象的入口：登记本地实例、查询单例、包装远端句柄。
     *
     * 只能在 Worker 线程调用；跨插件调用经 Host 路由，不跨运行时传递 Kotlin 对象。
     */
    val publicApi: PublicApiDirectory

    /**
     * 本插件的配置（`config/plugins/<id>.yaml`）；读取走本地快照，写入经 Host 落盘。
     */
    val config: Config

    /**
     * 本插件的资源视图：自己的 `.keel` 优先，缺失时回落 Host。
     *
     * 跨插件访问用 `ctx.classpath.of("other")`，它只返回不透明引用，不暴露
     * 对方的 `.keel` 路径；插件卸载后旧引用读取会立即失效。
     *
     * 读取经事件泵反向请求 Host，可以从任意插件线程调用。
     */
    val classpath: Classpath

    /**
     * 本插件独占的可写缓存目录，绝对路径。
     *
     * 每次加载 / 启用都分配新目录（`<cacheRoot>/<id>/<version>/<loadSeq>/`），
     * 目录由 Host 创建；日志与临时文件可以直接写在这里。旧目录不会在运行期删除，
     * 由 Host 下次启动时尽力回收，因此不要依赖跨加载复用。
     */
    val cacheDir: String

    /**
     * 本插件独占的持久化数据目录，绝对路径。
     *
     * 位置是 `<dataRoot>/data/<id>/`：跨重启、跨版本保持同一目录，用于数据库文件、
     * 上传内容、需要长期保留的索引等。目录由 Host 创建；Host 的 `dataRoot` 默认落在
     * 程序目录（Web 部署的常规做法），也可以用 `KEEL_DATA_HOME` 重定向到用户目录。
     *
     * 与 [cacheDir] 的区别只在于生命周期：这里的内容不会被 Host 回收，
     * 需要清理时由插件自己删除。
     */
    val dataDir: String

    /**
     * 把本插件 `.keel` 里的资源物化到 [cacheDir]，返回绝对路径。
     *
     * - [path] 是包内相对路径（如 `native/x.dll`、`web`），不接受 `..`、前导分隔符或盘符；
     * - 文件：写出该文件并返回文件路径；
     * - 目录 / 前缀：写出该前缀下的全部条目、保留相对路径，返回目录路径；
     * - 幂等：同一路径重复调用返回同一位置，已存在且大小相同的文件不重写；
     * - 条目不存在时抛 [IllegalArgumentException]。
     *
     * 用于 `LoadLibrary` / WebView 这类需要真实文件的场景；小文本资源优先用
     * [classpath]。实现是反向请求；在非 Worker 线程调用会告警并跳回 Worker 执行
     * （`ctx.onWorker { ctx.materialize(...) }` 是显式写法）。拿到的路径可以
     * 交给其它线程使用，但下次加载后旧路径会指向旧目录。
     */
    fun materialize(path: String): String

    /**
     * 本插件的 HTTP 路由表：注册后由 Worker 在启用时统一发给 Host。
     */
    val routes: Routes

    /**
     * 本插件的 UI 能力：向 Host 登记页面、注册 UI API 分发器。
     */
    val ui: moe.lolosia.keel.api.ui.UiRegistry

    /**
     * 本插件的只读文件挂载表。
     *
     * 与 [routes] 一样只在 `onLoad` / `onEnable` 阶段注册；Host 负责 Range、ETag、
     * 鉴权与缓存头，插件只回答「逻辑路径对应哪个资源」。相对路径落在
     * `/res/<manifest-id>/` 下，绝对路径原样使用；这里是 `files` 语义，没有 index
     * 与 SPA 回退。需要静态站点请写 `plugin.json` 的 `mounts`（`kind: "web"`）。
     */
    val resources: ResourceMounts

    /** 兼容日志入口；新代码用 [Log]，才能拿到调用点来源。 */
    val logger: PluginLogger

    val scheduler: Scheduler

    /**
     * 本插件的内嵌脚本：装载 / 调用 / 卸载，以及脚本中间件。
     *
     * 需要 Host 安装了 `provides: ["lua"]` 的能力包，并在 `plugin.json.requires` 声明 `lua`。
     * 脚本资源放在包内 `lua/` 目录；装载 / 列举 / 卸载走 Host，调用直接进共享引擎。
     */
    val scripts: Scripts

    /**
     * 插件可用的调度器目录（`worker` / `compute` / `io`）。
     *
     * 阻塞调用一律放进 `dispatchers.io`；CPU 任务放 `compute`。
     */
    val dispatchers: KeelDispatchers

    /**
     * 插件级协程作用域：默认跑在 `dispatchers.compute` 上，支持并行 HTTP 处理。
     *
     * 停用时会被整体取消；需要 Worker 线程亲和的操作显式用 `ctx.onWorker { }`。
     */
    val scope: CoroutineScope
}
