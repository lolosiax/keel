package moe.lolosia.keel.host.middleware

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import moe.lolosia.keel.api.Log
import moe.lolosia.keel.api.config.Config
import moe.lolosia.keel.host.currentTimeMillis

/**
 * 内置中间件装配：从 `application.yaml` 的 `middleware.*` 读取并注册。
 *
 * ```yaml
 * middleware:
 *   headers:
 *     enabled: true
 *     order: 900
 *     set:
 *       X-Content-Type-Options: nosniff
 *       X-Frame-Options: DENY
 *   rate-limit:
 *     enabled: true
 *     phase: ingress        # ingress | preRoute
 *     scope: global         # global | prefix
 *     prefix: /api
 *     order: 100
 *     key: ip               # ip | path | host
 *     requests-per-second: 50
 *     burst: 100
 *     status: 429
 * ```
 *
 * 两条内置项都属于 Host（owner = 0），与插件中间件共用同一套注册表与熔断。
 */
internal object MiddlewareSettings {

    /** 内置中间件的 owner：0 不会与任何真实插件 id 冲突。 */
    private const val HOST_OWNER = 0uL

    private const val HEADERS_NAME = "builtin.headers"
    private const val RATE_LIMIT_NAME = "builtin.rate-limit"

    private const val BUCKET_LIMIT = 4096

    private class Bucket(var tokens: Double, var lastMs: Long)

    private val bucketLock = Mutex()
    private val buckets = LinkedHashMap<String, Bucket>()

    /** 读取一次配置并装配；重复调用等价于整体重装。 */
    fun install(config: Config?) {
        installHeaders(config)
        installRateLimit(config)
    }

    private fun installHeaders(config: Config?) {
        MiddlewareRegistry.unregister(HOST_OWNER, HEADERS_NAME)
        if (config == null) return
        if (config.readOrNull(Boolean.serializer(), "middleware.headers.enabled") != true) return

        val headers = config.readOrNull(
            MapSerializer(String.serializer(), String.serializer()),
            "middleware.headers.set",
        ).orEmpty()
        if (headers.isEmpty()) {
            Log.warn("middleware.headers.enabled 为 true，但 middleware.headers.set 为空", tag = "Middleware")
            return
        }
        val order = config.readOrNull(Int.serializer(), "middleware.headers.order") ?: 900

        MiddlewareRegistry.register(
            owner = HOST_OWNER,
            name = HEADERS_NAME,
            spec = MiddlewareSpec(
                phase = MiddlewarePhase.EGRESS,
                scope = MiddlewareScope.Global,
                order = order,
            ),
        ) { request ->
            MiddlewareResult.Respond(status = request.status, headers = headers)
        }
    }

    private fun installRateLimit(config: Config?) {
        MiddlewareRegistry.unregister(HOST_OWNER, RATE_LIMIT_NAME)
        if (config == null) return
        if (config.readOrNull(Boolean.serializer(), "middleware.rate-limit.enabled") != true) return

        val phase = MiddlewarePhase.parse(
            config.readOrNull(String.serializer(), "middleware.rate-limit.phase"),
        ) ?: MiddlewarePhase.INGRESS
        if (phase == MiddlewarePhase.EGRESS) {
            Log.warn("限流不支持 egress 阶段，已回退到 ingress", tag = "Middleware")
        }
        val effectivePhase = if (phase == MiddlewarePhase.EGRESS) MiddlewarePhase.INGRESS else phase

        val scope = when (
            config.readOrNull(String.serializer(), "middleware.rate-limit.scope")?.trim()?.lowercase()
        ) {
            "prefix" -> MiddlewareScope.Prefix(
                config.readOrNull(String.serializer(), "middleware.rate-limit.prefix") ?: "/",
            )
            else -> MiddlewareScope.Global
        }
        val order = config.readOrNull(Int.serializer(), "middleware.rate-limit.order") ?: 100
        val keyMode = config.readOrNull(String.serializer(), "middleware.rate-limit.key")
            ?.trim()?.lowercase() ?: "ip"
        val rps = (config.readOrNull(Int.serializer(), "middleware.rate-limit.requests-per-second") ?: 50)
            .coerceAtLeast(1)
        val burst = (config.readOrNull(Int.serializer(), "middleware.rate-limit.burst") ?: 100)
            .coerceAtLeast(1)
        val status = config.readOrNull(Int.serializer(), "middleware.rate-limit.status") ?: 429
        val message = config.readOrNull(String.serializer(), "middleware.rate-limit.message")
            ?: "too many requests"

        MiddlewareRegistry.register(
            owner = HOST_OWNER,
            name = RATE_LIMIT_NAME,
            spec = MiddlewareSpec(
                phase = effectivePhase,
                scope = scope,
                order = order,
            ),
        ) { request ->
            val key = when (keyMode) {
                "path" -> "path:${request.path}"
                "host" -> "host:${request.host}"
                else -> "ip:${request.clientIp}"
            }
            if (allow(key, rps, burst)) {
                MiddlewareResult.Continue
            } else {
                MiddlewareResult.Reject(status = status, message = message)
            }
        }
        Log.info(
            "限流已启用：${effectivePhase.wireName} $keyMode ${rps}/s burst=$burst status=$status",
            tag = "Middleware",
        )
    }

    /** 令牌桶：不足 1 个令牌时拒绝；桶表按容量上限淘汰最旧项。 */
    private suspend fun allow(key: String, rps: Int, burst: Int): Boolean {
        val now = currentTimeMillis()
        return bucketLock.withLock {
            val bucket = buckets.remove(key) ?: Bucket(burst.toDouble(), now)
            val elapsedMs = (now - bucket.lastMs).coerceAtLeast(0L)
            bucket.lastMs = now
            bucket.tokens = (bucket.tokens + elapsedMs / 1000.0 * rps).coerceAtMost(burst.toDouble())
            buckets[key] = bucket
            while (buckets.size > BUCKET_LIMIT) {
                val oldest = buckets.keys.first()
                buckets.remove(oldest)
            }
            if (bucket.tokens >= 1.0) {
                bucket.tokens -= 1.0
                true
            } else {
                false
            }
        }
    }

    private fun <T> Config.readOrNull(serializer: KSerializer<T>, path: String): T? =
        runCatching { read(serializer, path) }.getOrNull()
}
