package moe.lolosia.keel.host.jvm

import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import moe.lolosia.keel.abi.jvm.KeelProtocol
import moe.lolosia.keel.api.auth.AuthnReply
import moe.lolosia.keel.api.auth.AuthnRequest
import moe.lolosia.keel.api.auth.AuthzReply
import moe.lolosia.keel.api.auth.AuthzRequest
import moe.lolosia.keel.api.auth.AuthzSnapshot
import moe.lolosia.keel.api.service.ServiceWire
import moe.lolosia.keel.api.web.Permissions
import moe.lolosia.keel.api.web.UserSnapshot

/** 认证 / 授权实现不可用（提供者缺失、超时或应答无法解码）。 */
internal class JvmAuthUnavailableException(message: String) : IllegalStateException(message)

/**
 * JVM 调试 Host 的认证 / 授权中间件。
 *
 * 实现不在 Host 里：`plugin.json` 声明 `provides: ["authn"]` / `["authz"]` 的插件
 * 各提供一个 SPI，Host 只按能力名找提供者并经事件请求调用。
 *
 * 缓存策略与 Native 一致：认证缓存 `token → 用户`、授权缓存 `userId → 快照`；
 * 插件热重载时由 [invalidate] 主动清空（快照里带着旧提供者的 moduleId）。
 */
internal class JvmAuth(private val host: JvmHost) {

    private val cacheTtlMs = environment("KEEL_AUTH_CACHE_TTL_MS")?.toLongOrNull() ?: 30_000L
    private val timeoutMs = environment("KEEL_AUTH_TIMEOUT_MS")?.toLongOrNull() ?: 2_000L
    private val whitelistExact = environmentList("KEEL_AUTH_WHITELIST_EXACT")?.toSet()
        ?: DefaultExact
    private val whitelistPrefix = environmentList("KEEL_AUTH_WHITELIST_PREFIX")
        ?: DefaultPrefix

    private class CachedUser(val providerId: Long, val user: UserSnapshot?, val expiresAt: Long)

    private class CachedAuthz(val providerId: Long, val snapshot: AuthzSnapshot, val expiresAt: Long)

    private val authnCache = ConcurrentHashMap<String, CachedUser>()
    private val authzCache = ConcurrentHashMap<String, CachedAuthz>()

    /** 是否已安装授权实现；没有时带 `@Permission` 的路由必须 503。 */
    fun hasAuthorizer(): Boolean = providerOf("authz") != null

    fun isWhitelisted(path: String): Boolean =
        path in whitelistExact || whitelistPrefix.any { path.startsWith(it) }

    /**
     * 解析 token；未安装认证实现时返回 null（由调用方按 401 处理）。
     *
     * @throws JvmAuthUnavailableException 提供者超时、报错或应答无法解码
     */
    suspend fun authenticate(token: String): UserSnapshot? {
        val provider = providerOf("authn") ?: return null
        val cached = authnCache[token]
        if (cached != null && cached.expiresAt > now()) return cached.user

        val payload = ServiceWire.encode(AuthnRequest.serializer(), AuthnRequest(token))
        val reply = try {
            withContext(Dispatchers.IO) {
                host.requestPlugin(provider.moduleId, KeelProtocol.SUBJECT_AUTHN, payload, timeoutMs)
            }
        } catch (t: Throwable) {
            throw JvmAuthUnavailableException("认证实现未响应（${provider.manifest.id}）：${t.message}")
        }
        val user = try {
            ServiceWire.decode(AuthnReply.serializer(), reply).user
        } catch (t: Throwable) {
            throw JvmAuthUnavailableException("认证应答无法解码：${t.message}")
        }
        authnCache[token] = CachedUser(provider.moduleId, user, now() + cacheTtlMs)
        return user
    }

    /**
     * 把授权快照并进用户快照；没有授权实现时原样返回。
     *
     * 合并后插件的 `ctx.hasPermission` 才能本地判定，不需要每次回 Host。
     */
    suspend fun enrich(user: UserSnapshot): UserSnapshot {
        if (!hasAuthorizer()) return user
        val snapshot = snapshotOf(user.id)
        return user.copy(
            roles = snapshot.roles.ifEmpty { user.roles },
            rules = snapshot.rules,
            owner = snapshot.owner,
        )
    }

    /**
     * 判定用户是否拥有全部所需权限；`owner` 直接放行。
     *
     * @throws JvmAuthUnavailableException 未安装授权实现或请求失败
     */
    suspend fun authorize(userId: String, permissions: List<String>): Boolean {
        if (permissions.isEmpty()) return true
        val snapshot = snapshotOf(userId)
        if (snapshot.owner) return true
        return permissions.all { Permissions.granted(snapshot.rules, it) }
    }

    private suspend fun snapshotOf(userId: String): AuthzSnapshot {
        val provider = providerOf("authz")
            ?: throw JvmAuthUnavailableException("未安装授权实现")
        val cached = authzCache[userId]
        if (cached != null && cached.expiresAt > now()) return cached.snapshot

        val payload = ServiceWire.encode(AuthzRequest.serializer(), AuthzRequest(userId))
        val reply = try {
            withContext(Dispatchers.IO) {
                host.requestPlugin(provider.moduleId, KeelProtocol.SUBJECT_AUTHZ, payload, timeoutMs)
            }
        } catch (t: Throwable) {
            throw JvmAuthUnavailableException("授权实现未响应（${provider.manifest.id}）：${t.message}")
        }
        val snapshot = try {
            ServiceWire.decode(AuthzReply.serializer(), reply).snapshot
        } catch (t: Throwable) {
            throw JvmAuthUnavailableException("授权应答无法解码：${t.message}")
        }
        authzCache[userId] = CachedAuthz(provider.moduleId, snapshot, now() + cacheTtlMs)
        return snapshot
    }

    /** 插件热重载后清空缓存：里面的 `providerId` 已经指向被丢弃的 module。 */
    fun invalidate() {
        authnCache.clear()
        authzCache.clear()
    }

    private fun providerOf(spi: String): JvmLoadedPlugin? =
        host.plugins.values.firstOrNull { spi in it.manifest.provides }

    private fun now(): Long = System.currentTimeMillis()

    private companion object {

        /** 与 backend 保持一致：登录 / 注册 / 验证码等不需要会话的接口。 */
        val DefaultExact = setOf(
            "/api/sse",
            "/api/sse/registry",
            "/api/login",
            "/api/captcha",
            "/api/verify",
            "/api/register",
            "/api/user/updatePassword",
            "/api/user/avatar",
        )

        /** 取件类接口：`<img src>` 带不了请求头，由接口自己校验签名 / 短码。 */
        val DefaultPrefix = listOf(
            "/api/oss/show/",
            "/api/oss/get/",
            "/api/user/avatar/get/",
            "/api/files/thumb",
            "/api/files/raw",
            "/api/share/",
        )

        fun environment(name: String): String? =
            System.getenv(name)?.trim()?.takeIf { it.isNotEmpty() }

        fun environmentList(name: String): List<String>? =
            environment(name)?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }
    }
}
