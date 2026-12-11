package moe.lolosia.keel.plugins.basic.biz.db

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import moe.lolosia.keel.orm.insert
import moe.lolosia.keel.orm.query
import moe.lolosia.keel.orm.update
import moe.lolosia.keel.plugins.basic.biz.db.entity.*
import moe.lolosia.keel.plugins.basic.biz.newIdentifier
import moe.lolosia.keel.plugins.basic.biz.nowDb
import moe.lolosia.keel.plugins.basic.biz.nowEpochMs

/**
 * 会话仓库（ORM）：token 就是会话 id（不是 JWT），过期时间放在 `data` 的 JSON 里。
 *
 * 只存最少信息：Host 的认证缓存按 token 命中，插件每个请求只做一次主键查询。
 */
internal object AccountRepository {

    @Serializable
    private class SessionData(val expiresAt: Long = 0L)

    private val json = Json { ignoreUnknownKeys = true }

    private fun db() = database()

    fun create(userId: String, ttlSeconds: Long): String {
        val token = newIdentifier()
        val now = nowDb()
        val data = json.encodeToString(
            SessionData.serializer(),
            SessionData(nowEpochMs() + ttlSeconds.coerceAtLeast(60L) * 1000L),
        )
        db().insert(
            SysSession().apply {
                id = token
                this.userId = userId
                this.data = data
                createdAt = now
                updatedAt = now
                deleted = false
            }
        )
        return token
    }

    /** token → userId；不存在 / 已吊销 / 已过期返回 null（过期顺手吊销）。 */
    fun userIdOf(token: String): String? {
        val session = db().query<SysSession> {
            where {
                id eq token
                deleted eq false
            }
        }.findFirst() ?: return null

        val userId = session.userId?.takeIf { it.isNotBlank() } ?: return null
        val data = session.data?.let {
            runCatching { json.decodeFromString(SessionData.serializer(), it) }.getOrNull()
        } ?: return null
        if (data.expiresAt <= nowEpochMs()) {
            revoke(token)
            return null
        }
        return userId
    }

    fun revoke(token: String) {
        val session = db().query<SysSession> {
            where {
                id eq token
                deleted eq false
            }
        }.findFirst() ?: return
        session.deleted = true
        session.updatedAt = nowDb()
        db().update(session)
    }

    fun revokeByUser(userId: String) {
        val sessions = db().query<SysSession> {
            where {
                this.userId eq userId
                deleted eq false
            }
        }.findList()
        if (sessions.isEmpty()) return
        val now = nowDb()
        sessions.forEach { session ->
            session.deleted = true
            session.updatedAt = now
            db().update(session)
        }
    }

    /** 当前未吊销的会话数（仪表盘顶部胶囊用；不逐个校验过期时间）。 */
    fun activeCount(): Long = db().query<SysSession> {
        where {
            deleted eq false
            userId.isNotNull()
        }
    }.findCount()
}
