package moe.lolosia.keel.host.middleware

import kotlin.coroutines.cancellation.CancellationException
import kotlin.concurrent.Volatile
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import moe.lolosia.keel.api.Log
import moe.lolosia.keel.host.currentTimeMillis

/** 中间件阶段；对应设计文档 §5.2。 */
internal enum class MiddlewarePhase(val wireName: String) {
    INGRESS("ingress"),
    PRE_ROUTE("preRoute"),
    EGRESS("egress"),

    /** 出站请求发出之前；可改请求头、短路返回合成响应或拒绝。 */
    OUTBOUND("outbound"),
    ;

    companion object {
        fun parse(value: String?): MiddlewarePhase? = when (value?.trim()?.lowercase()) {
            null, "" -> null
            "ingress" -> INGRESS
            "preroute", "pre-route", "pre_route" -> PRE_ROUTE
            "egress" -> EGRESS
            "outbound", "fetch", "client" -> OUTBOUND
            else -> null
        }
    }
}

/** 中间件作用范围；对应设计文档 §5.3。 */
internal sealed interface MiddlewareScope {
    /** 所有请求。 */
    data object Global : MiddlewareScope

    /** 路径前缀命中。 */
    data class Prefix(val path: String) : MiddlewareScope

    /** 只拦截 owner 插件自己的路由。 */
    data class Owner(val pluginId: ULong) : MiddlewareScope
}

/**
 * 传给中间件的只读请求快照。
 *
 * [status] 只在 [MiddlewarePhase.EGRESS] 有值；[userId] 在 ingress 为空。
 */
internal class MiddlewareRequest(
    val phase: MiddlewarePhase,
    val method: String,
    val path: String,
    val query: Map<String, List<String>> = emptyMap(),
    val headers: Map<String, String> = emptyMap(),
    val clientIp: String = "",
    val host: String = "",
    val traceId: String = "",
    val userId: String? = null,
    val pluginId: ULong? = null,
    val routeId: String? = null,
    val status: Int? = null,
    /** 出站阶段的完整 URL；入站阶段为空。 */
    val url: String = "",
)

/**
 * 中间件决策。
 *
 * [Respond.status] 为 null 表示不改变状态码（只用于 egress 追加响应头）。
 */
internal sealed interface MiddlewareResult {
    data object Continue : MiddlewareResult

    data class Respond(
        val status: Int? = null,
        val headers: Map<String, String> = emptyMap(),
        val body: ByteArray = ByteArray(0),
        val contentType: String = "text/plain; charset=utf-8",
    ) : MiddlewareResult

    data class Reject(
        val status: Int = 403,
        val message: String = "forbidden",
    ) : MiddlewareResult

    /** 只改请求头，继续往下执行（出站阶段用）。 */
    data class Patch(
        val headers: Map<String, String> = emptyMap(),
    ) : MiddlewareResult
}

/** 中间件抛错 / 超时时的失败策略。 */
internal enum class MiddlewareFailure {
    /** 按 503 拒绝请求（ingress / preRoute 默认）。 */
    REJECT,

    /** 放过请求（egress 默认）。 */
    CONTINUE,
}

/** 注册项声明。 */
internal data class MiddlewareSpec(
    val phase: MiddlewarePhase,
    val scope: MiddlewareScope,
    val order: Int = 500,
    val timeoutMillis: Long = 50L,
    val onError: MiddlewareFailure? = null,
) {
    val failure: MiddlewareFailure
        get() = onError ?: if (phase == MiddlewarePhase.EGRESS) {
            MiddlewareFailure.CONTINUE
        } else {
            MiddlewareFailure.REJECT
        }
}

/** egress 阶段累积的响应修改。 */
internal class EgressPatch {
    /** null 表示保留原状态码。 */
    var status: Int? = null

    val headers: MutableMap<String, String> = LinkedHashMap()
}

/**
 * 中间件注册表。
 *
 * 与 [moe.lolosia.keel.host.route.HostRoutes] 一致：写入在泵线程，读取在 Ktor 线程，
 * 用不可变列表 + 原子替换。单项的熔断状态可变，只在 [MiddlewarePipeline] 的锁内访问。
 */
internal object MiddlewareRegistry {

    internal class Entry(
        val owner: ULong,
        val name: String,
        val spec: MiddlewareSpec,
        val handler: suspend (MiddlewareRequest) -> MiddlewareResult,
    ) {
        /** 连续失败次数；触发熔断后归零。 */
        var failures: Int = 0

        /** 熔断截止时间（epoch millis）；0 表示未熔断。 */
        var disabledUntilMs: Long = 0L

        val key: String get() = "${owner.toLong()}/$name/${spec.phase.wireName}"
    }

    @Volatile
    private var entries: List<Entry> = emptyList()

    /** 同一 (owner, name, phase) 视为覆盖。 */
    fun register(
        owner: ULong,
        name: String,
        spec: MiddlewareSpec,
        handler: suspend (MiddlewareRequest) -> MiddlewareResult,
    ) {
        val entry = Entry(owner, name, spec, handler)
        val next = entries.filterNot {
            it.owner == owner && it.name == name && it.spec.phase == spec.phase
        } + entry
        entries = next.sortedWith(
            compareBy<Entry>({ it.spec.order }, { it.owner }, { it.name }),
        )
    }

    /** 移除某个 owner 名下指定名称的全部阶段。 */
    fun unregister(owner: ULong, name: String) {
        val next = entries.filterNot { it.owner == owner && it.name == name }
        if (next.size != entries.size) entries = next
    }

    /** 插件停用 / 卸载时清掉它的全部中间件。 */
    fun removeOwner(owner: ULong) {
        val next = entries.filterNot { it.owner == owner }
        if (next.size != entries.size) entries = next
    }

    fun snapshot(): List<Entry> = entries
}

/**
 * 中间件执行管道。
 *
 * 规则：
 * - ingress / preRoute：按 order 串行执行，返回非 [MiddlewareResult.Continue] 立即短路；
 * - egress：全部执行并累积响应头 / 状态码修改；
 * - 单次调用有超时，连续 3 次失败熔断 30 秒，期间跳过该中间件；
 * - 没有注册项时不进入任何执行路径。
 */
internal object MiddlewarePipeline {

    private const val FAILURE_THRESHOLD = 3
    private const val BREAKER_MILLIS = 30_000L

    private val breakerLock = Mutex()

    suspend fun ingress(request: MiddlewareRequest): MiddlewareResult =
        run(MiddlewarePhase.INGRESS, request)

    suspend fun preRoute(request: MiddlewareRequest): MiddlewareResult =
        run(MiddlewarePhase.PRE_ROUTE, request)

    /** egress 不短路：每个中间件的状态码 / 响应头修改依次叠加。 */
    suspend fun egress(request: MiddlewareRequest): EgressPatch {
        val patch = EgressPatch()
        eligible(MiddlewarePhase.EGRESS, request).forEach { entry ->
            if (!available(entry)) return@forEach
            when (val result = invoke(entry, request)) {
                is MiddlewareResult.Continue -> Unit
                is MiddlewareResult.Patch -> patch.headers.putAll(result.headers)
                is MiddlewareResult.Respond -> {
                    result.status?.let { patch.status = it }
                    patch.headers.putAll(result.headers)
                }

                is MiddlewareResult.Reject -> patch.status = result.status
            }
        }
        return patch
    }

    /**
     * 出站请求决策。
     *
     * [Continue] 带的请求头补丁会叠加到实际发出的请求上；[Respond] 直接用合成响应
     * 短路网络请求；[Reject] 让调用方收到错误，不发出请求。
     */
    suspend fun outbound(request: MiddlewareRequest): OutboundOutcome {
        val headers = LinkedHashMap<String, String>()
        for (entry in eligible(MiddlewarePhase.OUTBOUND, request)) {
            if (!available(entry)) continue
            when (val result = invoke(entry, request)) {
                is MiddlewareResult.Continue -> Unit
                is MiddlewareResult.Patch -> headers.putAll(result.headers)
                is MiddlewareResult.Respond -> return OutboundOutcome.Respond(
                    status = result.status ?: 200,
                    headers = result.headers,
                    body = result.body,
                )

                is MiddlewareResult.Reject -> return OutboundOutcome.Reject(
                    status = result.status,
                    message = result.message,
                )
            }
        }
        return OutboundOutcome.Continue(headers)
    }

    /** 出站中间件的最终决策。 */
    sealed interface OutboundOutcome {
        data class Continue(val headers: Map<String, String>) : OutboundOutcome

        data class Respond(
            val status: Int,
            val headers: Map<String, String> = emptyMap(),
            val body: ByteArray = ByteArray(0),
        ) : OutboundOutcome

        data class Reject(val status: Int, val message: String) : OutboundOutcome
    }

    private suspend fun run(phase: MiddlewarePhase, request: MiddlewareRequest): MiddlewareResult {
        for (entry in eligible(phase, request)) {
            if (!available(entry)) continue
            val result = invoke(entry, request)
            if (result is MiddlewareResult.Patch) continue
            if (result !is MiddlewareResult.Continue) return result
        }
        return MiddlewareResult.Continue
    }

    private fun eligible(phase: MiddlewarePhase, request: MiddlewareRequest): List<MiddlewareRegistry.Entry> {
        val snapshot = MiddlewareRegistry.snapshot()
        if (snapshot.isEmpty()) return emptyList()
        return snapshot.filter { it.spec.phase == phase && matches(it.spec.scope, request) }
    }

    private fun matches(scope: MiddlewareScope, request: MiddlewareRequest): Boolean = when (scope) {
        MiddlewareScope.Global -> true
        is MiddlewareScope.Prefix -> prefixMatches(request.path, scope.path)
        is MiddlewareScope.Owner -> request.pluginId == scope.pluginId
    }

    private fun prefixMatches(path: String, prefix: String): Boolean {
        val base = prefix.trimEnd('/')
        if (base.isEmpty()) return true
        return path == base || path.startsWith("$base/")
    }

    private suspend fun available(entry: MiddlewareRegistry.Entry): Boolean {
        val now = currentTimeMillis()
        return breakerLock.withLock { entry.disabledUntilMs <= now }
    }

    private suspend fun invoke(
        entry: MiddlewareRegistry.Entry,
        request: MiddlewareRequest,
    ): MiddlewareResult = try {
        val result = withTimeout(entry.spec.timeoutMillis) { entry.handler(request) }
        resetBreaker(entry)
        result
    } catch (e: TimeoutCancellationException) {
        trip(entry, "执行超时（>${entry.spec.timeoutMillis}ms）")
        fallback(entry)
    } catch (e: CancellationException) {
        // 请求被取消（客户端断开）：不计入熔断，照常向上传播
        throw e
    } catch (e: Throwable) {
        trip(entry, e.toString())
        fallback(entry)
    }

    private fun fallback(entry: MiddlewareRegistry.Entry): MiddlewareResult =
        when (entry.spec.failure) {
            MiddlewareFailure.REJECT -> MiddlewareResult.Reject(
                status = 503,
                message = "中间件 ${entry.name} 执行失败",
            )
            MiddlewareFailure.CONTINUE -> MiddlewareResult.Continue
        }

    private suspend fun resetBreaker(entry: MiddlewareRegistry.Entry) {
        if (entry.failures == 0 && entry.disabledUntilMs == 0L) return
        breakerLock.withLock {
            entry.failures = 0
            entry.disabledUntilMs = 0L
        }
    }

    private suspend fun trip(entry: MiddlewareRegistry.Entry, reason: String) {
        breakerLock.withLock {
            entry.failures++
            if (entry.failures < FAILURE_THRESHOLD) {
                Log.warn(
                    "middleware ${entry.name} 失败 ${entry.failures}/$FAILURE_THRESHOLD：$reason",
                    tag = "Middleware",
                )
                return@withLock
            }
            entry.failures = 0
            entry.disabledUntilMs = currentTimeMillis() + BREAKER_MILLIS
            Log.error(
                "middleware ${entry.name}（owner=${entry.owner}，${entry.spec.phase.wireName}）" +
                    "连续 $FAILURE_THRESHOLD 次失败，熔断 ${BREAKER_MILLIS / 1000}s：$reason",
                tag = "Middleware",
            )
        }
    }
}
