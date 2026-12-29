package moe.lolosia.keel.api.host

/**
 * 插件 → Host 的业务 subject。
 *
 * 与 ABI 头文件里的协议 subject（`KEEL_SUBJECT_*`，< 0x1000）分开编号；
 * Host 只按这里声明的值分发，新增 subject 时两边同时改。
 */
object HostSubjects {

    /** 请求：Host 聚合后的权限节点目录，应答是 CBOR 的 [PermissionCatalogReply]。 */
    const val PERMISSION_CATALOG: Long = 0x1001L

    /** 通知：认证缓存失效，载荷是 CBOR 的 [InvalidateRequest]。 */
    const val AUTH_INVALIDATE: Long = 0x1002L

    /** 通知：授权缓存失效，载荷是 CBOR 的 [InvalidateRequest]。 */
    const val AUTHZ_INVALIDATE: Long = 0x1003L

    /** 请求：读取配置；载荷 / 应答见 `ConfigReadRequest` / `ConfigReadReply`。 */
    const val CONFIG_READ: Long = 0x1004L

    /** 请求：写入配置（合并后落盘）；载荷 / 应答见 `ConfigWriteRequest` / `ConfigDocReply`。 */
    const val CONFIG_WRITE: Long = 0x1005L

    /** 请求：插件命名空间存储；载荷 / 应答见 `StorageRequest` / `StorageReply`。 */
    const val STORAGE: Long = 0x1006L

    /** 请求：读 `.keel` 资源；载荷 / 应答见 [ClasspathRequest] / [ClasspathReply]。 */
    const val CLASSPATH: Long = 0x1007L

    /** 请求：本插件的可写缓存目录；载荷为空，应答见 [CacheDirReply]。 */
    const val CACHE_DIR: Long = 0x1008L

    /** 请求：把包内资源物化到缓存目录；载荷 / 应答见 [MaterializeRequest] / [MaterializeReply]。 */
    const val MATERIALIZE: Long = 0x1009L

    /** 请求：订阅日志；载荷 / 应答见 [LogSubscribeRequest] / [LogSubscribeReply]。 */
    const val LOG_SUBSCRIBE: Long = 0x100AL

    /** 请求：拉取日志；载荷 / 应答见 [LogFetchRequest] / `LogPage`。 */
    const val LOG_FETCH: Long = 0x100BL

    /** 通知：退订；载荷见 [LogUnsubscribeRequest]。 */
    const val LOG_UNSUBSCRIBE: Long = 0x100CL

    /** 请求：取单独一条日志；载荷 / 应答见 [LogGetRequest] / [LogGetReply]。 */
    const val LOG_GET: Long = 0x100DL

    /** 通知：插件间消息（`Messenger.post`）；载荷是 CBOR 的 `Message`。 */
    const val MESSAGE_POST: Long = 0x100EL

    /** 请求：插件间请求（`Messenger.request`）；载荷是 CBOR 的 `Message`。 */
    const val MESSAGE_REQUEST: Long = 0x100FL

    /** 通知：把窗口里输入的一行送进 Host 的 stdin 接收器；载荷是 UTF-8 整行。 */
    const val CONSOLE_INPUT: Long = 0x1010L

    /** 请求：本插件的 manifest id（调试位置表按它对齐）；载荷为空，应答是 UTF-8 明文。 */
    const val DEBUG_MODULE: Long = 0x1011L

    /** 请求：本插件的持久化数据目录；载荷为空，应答见 [DataDirReply]。 */
    const val DATA_DIR: Long = 0x1012L

    /** 通知：声明方上报 `@PublicApi` 类型；载荷见 [PublicApiDeclareRequest]。 */
    const val PUBLIC_API_DECLARE: Long = 0x1013L

    /** 请求：登记一个共享对象；应答见 [SharedHandleReply]。 */
    const val PUBLIC_API_REGISTER: Long = 0x1014L

    /** 请求：按 typeId 查单例句柄；载荷是 UTF-8 的 typeId，应答见 [SharedHandleReply]。 */
    const val PUBLIC_API_SINGLETON: Long = 0x1015L

    /** 请求：共享对象方法调用；载荷见 [SharedCall]，Host 按句柄路由。 */
    const val SHARED_CALL: Long = 0x1016L

    /** 通知：释放本插件登记的共享对象；载荷是 CBOR 的 `SharedRef`。 */
    const val PUBLIC_API_RELEASE: Long = 0x1018L

    /**
     * 请求：按 typeId 远程构造共享对象；载荷见 [SharedCreateRequest]。
     *
     * Host → 提供者复用同一个 subject，载荷是 [SharedCreateCommand]。
     */
    const val PUBLIC_API_CREATE: Long = 0x1017L

    /**
     * 通知：向已登录用户的 SSE 连接广播；载荷见 [SseBroadcastRequest]。
     */
    const val SSE_BROADCAST: Long = 0x1019L

    /**
     * 控制：让插件重新执行 `@Inject` 注入。
     *
     * Host 在任意插件启停后向其它已启用插件投递；无载荷、无回包。
     */
    const val INJECT_REFRESH: Long = 0x1021L

    /**
     * 控制：调用链路心跳；载荷见 `CallSignal`。
     *
     * 调用方按 [CallSignal.callId] 周期性发送，提供方回 [CALL_PONG]；
     * Host 按会话表把帧转给对端，不进入业务收件箱的优先级判断。
     */
    const val CALL_PING: Long = 0x101EL

    /** 控制：心跳应答；载荷见 `CallSignal`。 */
    const val CALL_PONG: Long = 0x101FL

    /**
     * 控制：中止调用；载荷见 `CallSignal`。
     *
     * 幂等；Host 会沿调用树把 RST 传给所有相关的上下游。
     */
    const val CALL_RST: Long = 0x1020L

    /** 请求：拉取共享对象流的下一块；载荷见 [SharedStreamPullRequest]。 */
    const val SHARED_STREAM_PULL: Long = 0x101CL

    /** 通知：关闭共享对象流；载荷见 [SharedStreamRef]。 */
    const val SHARED_STREAM_CLOSE: Long = 0x101DL


    /** 请求：读取流式请求体的下一块；载荷见 [HttpBodyRequest]，应答见 [HttpBodyReply]。 */
    const val HTTP_BODY: Long = 0x101AL

    /** 控制：WebSocket 会话建立（Host → 插件）；载荷见 [WsOpenRequest]。 */
    const val WS_OPEN: Long = 0x1022L

    /** 控制：WebSocket 入站帧（Host → 插件）；载荷见 [WsFrameRequest]。 */
    const val WS_FRAME: Long = 0x1023L

    /** 控制：WebSocket 会话关闭（Host → 插件）；载荷见 [WsCloseRequest]。 */
    const val WS_CLOSE: Long = 0x1024L

    /** 请求：发送 WebSocket 帧或关闭会话；载荷见 [WsSendRequest]，应答为空。 */
    const val WS_SEND: Long = 0x1025L

    /** 插件元信息：读 `plugin.json` 的 name / version / entry / authors / color。 */
    const val PLUGIN_INFO: Long = 0x1026L

    /** 请求：Host 运行时统计快照；载荷为空，应答是 CBOR 的 [HostStatsSnapshot]。 */
    const val STATS_SNAPSHOT: Long = 0x1027L

    /** 请求：Host 时间序列；载荷是 range（UTF-8），应答是 CBOR 的 [HostSeries]。 */
    const val STATS_SERIES: Long = 0x1028L

    /** 请求：装载脚本；载荷 / 应答见 `ScriptLoadRequest` / `ScriptLoadReply`。 */
    const val SCRIPT_LOAD: Long = 0x1029L

    /** 通知：登记 `require` 模块；载荷见 `ScriptModuleRequest`。 */
    const val SCRIPT_LOAD_MODULE: Long = 0x102AL

    /** 请求：列出本插件的脚本；应答见 `ScriptListReply`。 */
    const val SCRIPT_LIST: Long = 0x102BL

    /** 通知：卸载脚本；载荷见 `ScriptUnloadRequest`。 */
    const val SCRIPT_UNLOAD: Long = 0x102CL

    /** 通知：注册脚本中间件；载荷见 `ScriptMiddlewareRequest`。 */
    const val SCRIPT_MIDDLEWARE_REGISTER: Long = 0x102DL

    /** 通知：注销脚本中间件；载荷见 `ScriptMiddlewareRequest`（`spec` 为空）。 */
    const val SCRIPT_MIDDLEWARE_UNREGISTER: Long = 0x102EL

    /** 请求：打开一次出站 HTTP；载荷 / 应答见 `HttpFetchRequest` / `HttpFetchOpenReply`。 */
    const val HTTP_FETCH_OPEN: Long = 0x102FL

    /** 请求：拉取出站响应；载荷 / 应答见 `HttpFetchPullRequest` / `HttpFetchPullReply`。 */
    const val HTTP_FETCH_PULL: Long = 0x1030L

    /** 通知：取消出站请求；载荷见 `HttpFetchCloseRequest`。 */
    const val HTTP_FETCH_CLOSE: Long = 0x1031L

    /** 请求：建立出站 WebSocket；载荷 / 应答见 `HttpWsOpenRequest` / `HttpWsOpenReply`。 */
    const val HTTP_WS_OPEN: Long = 0x1032L

    /** 请求：拉取出站 WebSocket 下行帧；载荷 / 应答见 `HttpWsPullRequest` / `HttpWsPullReply`。 */
    const val HTTP_WS_PULL: Long = 0x1033L

    /** 通知：发送出站 WebSocket 帧；载荷见 `HttpWsSendRequest`。 */
    const val HTTP_WS_SEND: Long = 0x1034L

    /** 通知：关闭出站 WebSocket；载荷见 `HttpWsCloseRequest`。 */
    const val HTTP_WS_CLOSE: Long = 0x1035L

    /**
     * 请求：推送一块出站请求体内容；载荷见 `HttpUploadPushRequest`。
     *
     * Host 把该块写进连接后才回包，插件因此不会跑到连接前面。
     */
    const val HTTP_UPLOAD_PUSH: Long = 0x1036L

    /**
     * 通知：上报本插件的资源挂载表；载荷见
     * `moe.lolosia.keel.api.res.ResourceRegistration`。
     *
     * 与路由注册一样在启用时一次性发送；空表也要发，用于清掉上一轮的旧挂载。
     */
    const val RESOURCE_REGISTER: Long = 0x101BL

    /**
     * 请求：读取已加载插件列表；应答见
     * `moe.lolosia.keel.api.PluginListReply`（JVM 调试回路先落地）。
     */
    const val PLUGIN_LIST: Long = 0x1037L

    /** 通知：登记本插件的一个 UI 页面；载荷是 CBOR 的 `UiPage`。 */
    const val UI_PAGE_REGISTER: Long = 0x1038L

    /** 通知：注销页面（为空表示清空本插件全部页面）；载荷是 CBOR 的 `UiPageUnregisterRequest`。 */
    const val UI_PAGE_UNREGISTER: Long = 0x1039L

    /** 请求：Host 聚合后的全部 UI 页面；应答是 CBOR 的 `UiPagesReply`。 */
    const val UI_PAGES_LIST: Long = 0x103AL

    /**
     * 请求：UI RPC 调用（WebView 壳插件 → Host → 目标插件）。
     *
     * 载荷是 CBOR 的 `UiCallRequest`，应答是 CBOR 的 `UiCallReply`。
     */
    const val UI_CALL: Long = 0x103BL
}
