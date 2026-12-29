package moe.lolosia.keel.api.worker

import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.serializer
import moe.lolosia.keel.api.service.ServiceWire
import moe.lolosia.keel.api.share.PublicApiDirectory
import moe.lolosia.keel.api.share.PublicApiDispatcher
import moe.lolosia.keel.api.share.SharedRef
import moe.lolosia.keel.api.web.CONTEXT_TYPE_ID
import moe.lolosia.keel.api.web.Component
import moe.lolosia.keel.api.web.ComponentProxy
import moe.lolosia.keel.api.web.HttpRequest
import moe.lolosia.keel.api.web.UserSnapshot
import moe.lolosia.keel.api.web.WEB_REQUEST_COMPONENT_TYPE_ID
import moe.lolosia.keel.api.web.WebRequestComponent

/**
 * `Context` 的提供者侧分发器（JVM 调试版）。
 *
 * Native 由 KSP 为 `RequestContextImpl` 生成同样的代码；JVM 的上下文实现不同，
 * 这里手写一份，方法线与生成的 `WebContextProxy` / `ContextProxy` 对齐。
 */
internal class JvmContextDispatcher(
    private val impl: JvmRequestContext,
    private val directory: PublicApiDirectory,
) : PublicApiDispatcher {

    override val typeId: String = CONTEXT_TYPE_ID

    override suspend fun dispatch(
        handle: Long,
        method: String,
        payload: ByteArray,
        callerModule: Long,
        overrides: Set<String>,
    ): ByteArray = when (method) {
        "components" -> {
            val refs = impl.components().mapNotNull { component ->
                directory.handleOfOrNull(component)?.let { SharedRef(it) }
            }
            ServiceWire.encode(ListSerializer(SharedRef.serializer()), refs)
        }

        "component" -> {
            val id = ServiceWire.decode(serializer<String>(), payload)
            val handleOf = impl.component(id)?.let { directory.handleOfOrNull(it) }
            ServiceWire.encode(SharedRef.serializer(), SharedRef(handleOf ?: 0))
        }

        "addComponent" -> {
            val component = ComponentProxy(ServiceWire.decode(SharedRef.serializer(), payload).handle)
            impl.addComponent(component)
            ByteArray(0)
        }

        "removeComponent" -> {
            val id = ServiceWire.decode(serializer<String>(), payload)
            val handleOf = impl.removeComponent(id)?.let { directory.handleOfOrNull(it) }
            ServiceWire.encode(SharedRef.serializer(), SharedRef(handleOf ?: 0))
        }

        "destroy" -> {
            impl.destroy()
            ByteArray(0)
        }

        "webRequest" -> {
            val handleOf = impl.webRequest()?.let { directory.handleOfOrNull(it) }
            ServiceWire.encode(SharedRef.serializer(), SharedRef(handleOf ?: 0))
        }

        else -> throw IllegalArgumentException("Context 没有方法 $method")
    }
}

/** `WebRequestComponent` 的提供者侧分发器。 */
internal class JvmWebRequestDispatcher(
    private val impl: WebRequestComponent,
) : PublicApiDispatcher {

    override val typeId: String = WEB_REQUEST_COMPONENT_TYPE_ID

    override suspend fun dispatch(
        handle: Long,
        method: String,
        payload: ByteArray,
        callerModule: Long,
        overrides: Set<String>,
    ): ByteArray = when (method) {
        "request" -> ServiceWire.encode(serializer<HttpRequest>(), impl.request())

        "pathParameters" -> ServiceWire.encode(serializer<Map<String, String>>(), impl.pathParameters())

        "user" -> ServiceWire.encode(serializer<UserSnapshot?>(), impl.user())

        "id" -> ServiceWire.encode(serializer<String>(), impl.id())

        "destroy" -> {
            impl.destroy()
            ByteArray(0)
        }

        else -> throw IllegalArgumentException("WebRequestComponent 没有方法 $method")
    }
}

/** 把已挂载组件登记为共享对象；未实现的组件类型直接跳过。 */
internal fun shareJvmComponent(
    directory: PublicApiDirectory,
    component: Component,
) {
    when (component) {
        is JvmWebRequestComponent -> directory.register(
            instance = component,
            key = moe.lolosia.keel.api.web.WebRequestComponentKey,
            dispatcher = JvmWebRequestDispatcher(component),
            interfaces = listOf(moe.lolosia.keel.api.web.COMPONENT_TYPE_ID),
            singleton = false,
        )

        else -> Unit
    }
}
