package moe.lolosia.keel.api.worker

import kotlinx.cinterop.*
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import moe.lolosia.keel.abi.c.*
import moe.lolosia.keel.api.Log
import moe.lolosia.keel.api.PluginContext
import moe.lolosia.keel.api.debug.Debug
import moe.lolosia.keel.api.error.WrongThreadException
import moe.lolosia.keel.api.web.*

/**
 * 插件侧路由表。
 *
 * 两条来源：插件在 `onLoad` 里手写的路由、`keel-router-ksp` 生成的控制器路由；
 * 同 `routeId` 由 [register] 后写覆盖。注册只在 Worker 线程进行（WorkerOnly），
 * 启用完成后由 [publish] 把描述表与权限节点一起发给 Host；之后分发可以并发读取。
 */
internal object PluginRoutes : Routes {

    private class Entry(
        val descriptor: RouteDescriptor,
        val handler: suspend (Context) -> HttpResponse,
    )

    private class WsEntry(
        val descriptor: RouteDescriptor,
        val handler: suspend (WebSocketContext) -> Unit,
    )

    private val entries = mutableListOf<Entry>()
    private val wsEntries = mutableListOf<WsEntry>()
    private var permissions: List<PermissionNode> = emptyList()

    fun reset() {
        entries.clear()
        wsEntries.clear()
        permissions = emptyList()
    }

    override fun register(
        descriptor: RouteDescriptor,
        handler: suspend (Context) -> HttpResponse,
    ) {
        requireWorker("ctx.routes.register")
        entries.removeAll { it.descriptor.routeId == descriptor.routeId }
        entries += Entry(descriptor, handler)
    }

    override fun registerWebSocket(
        path: String,
        permissions: List<String>,
        handler: suspend (WebSocketContext) -> Unit,
    ) {
        requireWorker("ctx.routes.registerWebSocket")
        val routeId = "ws:$path"
        wsEntries.removeAll { it.descriptor.routeId == routeId }
        wsEntries += WsEntry(
            descriptor = RouteDescriptor(
                method = "GET",
                path = path,
                routeId = routeId,
                permissions = permissions,
                websocket = true,
            ),
            handler = handler,
        )
    }

    private fun requireWorker(site: String) {
        if (!PluginThreads.isWorker()) {
            throw WrongThreadException(
                site,
                "路由只能在 Worker 线程注册；在协程里请用 ctx.onWorker { $site(...) }",
            )
        }
    }

    /** 并入 KSP 生成的路由；必须在 [publish] 之前调用。 */
    fun applyGenerated(generated: GeneratedRoutes) {
        generated.register(this)
        permissions = generated.permissions()
    }

    /** 启用后把描述表发给 Host；空表也要发，用于清掉上一轮的旧路由。 */
    fun publish() {
        val inbox = PluginWorker.hostInbox ?: return
        val registration = RouteRegistration(
            routes = entries.map { it.descriptor } + wsEntries.map { it.descriptor },
            permissions = permissions,
        )
        val json = Json.encodeToString(registration)
        send(inbox, KEEL_SUBJECT_ROUTE_REGISTER, json.encodeToByteArray())
    }

    /**
     * 按 routeId 执行 handler。
     *
     * 异常不在这里吞掉：原样抛给 [PluginWorker] 的分发边界，由它编码成错误信封回投 Host，
     * 这样 Host 才能重建完整的 `caused by` 链。
     */
    suspend fun dispatch(
        plugin: PluginContext,
        routeId: String,
        request: HttpRequest,
        pathParameters: Map<String, String>,
        user: UserSnapshot?,
    ): HttpResponse {
        // 路由分发是 keel-api 的边界（没有插桩），标一帧把控制器接在它下面
        val bridge = Debug.enterBridge(Log.site())
        try {
            val entry = entries.firstOrNull { it.descriptor.routeId == routeId }
                ?: return HttpResponse(status = 404, body = ResponseBody.Text("route not found: $routeId"))
            val context = RequestContextImpl(plugin, request, pathParameters, user)
            // 请求结束必须级联释放 Context 上挂载的组件；异常路径同样要走到
            try {
                return entry.handler(context)
            } finally {
                // 释放失败不能覆盖业务异常，只记录
                runCatching { context.destroy() }
                    .onFailure { Log.error("Context 销毁失败", cause = it) }
            }
        } finally {
            Debug.exitBridge(bridge)
        }
    }

    /** 查找 WebSocket handler；会话由 Worker 在握手完成后启动。 */
    fun webSocketHandler(routeId: String): (suspend (WebSocketContext) -> Unit)? =
        wsEntries.firstOrNull { it.descriptor.routeId == routeId }?.handler

    /** 把插件响应压成跨 ABI 的一次性响应；流式响应登记后只回 streamId。 */
    fun toWire(response: HttpResponse): HttpRouteResponse {
        var streamId: String? = null
        val (contentType, body) = when (val b = response.body) {
            ResponseBody.Empty -> "text/plain; charset=utf-8" to ByteArray(0)
            is ResponseBody.Text -> b.contentType to b.text.encodeToByteArray()
            is ResponseBody.Bytes -> b.contentType to b.bytes
            is ResponseBody.Stream -> {
                streamId = HttpStreams.open(b.flow)
                b.contentType to ByteArray(0)
            }
        }
        return HttpRouteResponse(response.status, contentType, body, response.headers, streamId)
    }

    private fun send(inbox: CPointer<KeelQueue>, subject: UInt, payload: ByteArray) {
        val buffer = keel_payload_alloc(payload.size.toUInt()) ?: return
        payload.usePinned { keel_payload_copy(buffer, it.addressOf(0), payload.size.toUInt()) }

        memScoped {
            val event = alloc<KeelEvent>()
            keel_event_init(event.ptr)
            event.size = sizeOf<KeelEvent>().toUInt()
            event.kind = KEEL_EVENT_COMMAND.toUShort()
            event.source = PluginWorker.pluginId
            event.target = 0uL
            event.subject = subject.toULong()
            event.payload = buffer
            event.payload_size = payload.size.toUInt()
            keel_event_set_default_release(event.ptr)
            // 路由表是控制面：满了等一会儿，不能静默丢，否则接口全 404
            if (keel_queue_push(inbox, event.ptr, 2000u) != KEEL_OK) {
                keel_event_release_default(null, event.ptr)
                Log.warn("路由注册事件未能投递（subject=$subject）", tag = "Router")
            }
        }
    }
}
