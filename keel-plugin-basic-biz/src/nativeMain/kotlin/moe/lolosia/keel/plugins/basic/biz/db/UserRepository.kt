package moe.lolosia.keel.plugins.basic.biz.db

import moe.lolosia.keel.api.web.ApiException
import moe.lolosia.keel.orm.insert
import moe.lolosia.keel.orm.query
import moe.lolosia.keel.orm.update
import moe.lolosia.keel.plugins.basic.biz.api.dto.*
import moe.lolosia.keel.plugins.basic.biz.crypto.BCrypt
import moe.lolosia.keel.plugins.basic.biz.db.entity.*
import moe.lolosia.keel.plugins.basic.biz.displayTime
import moe.lolosia.keel.plugins.basic.biz.newIdentifier
import moe.lolosia.keel.plugins.basic.biz.nowDb
import moe.lolosia.keel.plugins.basic.biz.ROLE_ID_USER
import moe.lolosia.keel.plugins.basic.biz.ROLE_TYPE_USER

/**
 * 用户表仓库（ORM）。
 *
 * 读写都发生在插件 Worker 线程；数据库连接池由能力包管理，这里不持有连接。
 * 时间列用 String 承载 UTC 文本，展示时再转东八区。
 */
internal object UserRepository {

    private fun db() = database()

    // ---------------------------------- 读 ----------------------------------

    fun findById(id: String): UserRecord? = db().query<SysUser> {
        where {
            this.id eq id
            deleted eq false
        }
    }.findFirst()?.toRecord()

    /** 账号可以是用户名 / 手机号 / 邮箱（与 backend 的 `findOneByAccount` 一致）。 */
    fun findByAccount(account: String): UserRecord? = db().query<SysUser> {
        where {
            deleted eq false
            or {
                userName eq account
                phone eq account
                email eq account
            }
        }
        limit(1)
    }.findFirst()?.toRecord()

    fun page(pageNo: Int, pageSize: Int, keyword: String?): UserPage {
        val size = pageSize.coerceIn(1, 200)
        val offset = (pageNo.coerceAtLeast(1) - 1) * size
        val value = keyword?.trim().orEmpty()
        val roleUserIds = if (value.isEmpty()) emptyList() else usersOfRolesMatching(value)
        val filter: moe.lolosia.keel.orm.QueryScope<SysUser>.() -> Unit = {
            deleted eq false
            if (value.isNotEmpty()) {
                or {
                    userName.contains(value)
                    realName.contains(value)
                    phone.contains(value)
                    email.contains(value)
                    if (roleUserIds.isNotEmpty()) this.id isIn roleUserIds
                }
            }
        }

        val users = db().query<SysUser> {
            where(filter)
            orderBy(createdAt.desc(), this.id.asc())
            limit(size).offset(offset)
        }.findList()
        val total = db().query<SysUser> { where(filter) }.findCount()
        return UserPage(data = toListRows(users), total = total)
    }

    fun search(keyword: String?, limit: Int): List<UserRecord> {
        val value = keyword?.trim().orEmpty()
        val users = db().query<SysUser> {
            where {
                deleted eq false
                if (value.isNotEmpty()) {
                    or {
                        userName.contains(value)
                        realName.contains(value)
                        phone.contains(value)
                        email.contains(value)
                    }
                }
            }
            orderBy(createdAt.desc())
            limit(limit.coerceIn(1, 50))
        }.findList()
        return users.map { it.toRecord() }
    }

    fun byIds(ids: List<String>): List<UserRecord> {
        if (ids.isEmpty()) return emptyList()
        val found = db().query<SysUser> {
            where {
                deleted eq false
                id isIn ids
            }
        }.findList().associateBy { it.id }
        return ids.mapNotNull { found[it]?.toRecord() }
    }

    // ---------------------------------- 写 ----------------------------------

    fun create(req: UserCreateReq, operatorId: String?): UserRecord {
        val userName = req.userName?.takeIf { it.isNotBlank() }
            ?: req.phone?.takeIf { it.isNotBlank() }
            ?: req.email?.takeIf { it.isNotBlank() }
            ?: throw ApiException(400, "用户名、手机号、邮箱至少要给一个")

        if (findByAccount(userName) != null) throw ApiException(400, "账号已存在：$userName")

        val id = newIdentifier()
        val now = nowDb()
        val user = SysUser().apply {
            this.id = id
            this.userName = userName
            password = req.password?.takeIf { it.isNotEmpty() }?.let { BCrypt.hashpw(it, BCrypt.gensalt()) }
            realName = req.realName
            phone = req.phone
            email = req.email
            isUse = (req.isUse ?: 1) != 0
            createdAt = now
            createdBy = operatorId
            updatedAt = now
            updatedBy = operatorId
            deleted = false
        }
        db().insert(user)
        bindRole(id, req.roleId, operatorId)
        return findById(id) ?: throw ApiException(500, "用户写入后无法读回：$id")
    }

    fun update(req: UserUpdateReq, operatorId: String?) {
        val user = db().query<SysUser> {
            where {
                id eq req.id
                deleted eq false
            }
        }.findFirst() ?: throw ApiException(400, "用户不存在：${req.id}")

        val incomingPassword = req.password
        user.password = if (incomingPassword.isNullOrEmpty()) {
            user.password
        } else {
            BCrypt.hashpw(incomingPassword, BCrypt.gensalt())
        }
        user.userName = req.userName ?: user.userName
        user.realName = req.realName ?: user.realName
        user.phone = req.phone ?: user.phone
        user.email = req.email ?: user.email
        user.isUse = req.isUse?.let { it != 0 } ?: user.isUse ?: true
        user.updatedAt = nowDb()
        user.updatedBy = operatorId
        db().update(user)

        req.roleId?.let { bindRole(req.id, it, operatorId) }
    }

    /** 软删用户与其组绑定；会话由 [AccountRepository] 一并吊销。 */
    fun softDelete(ids: List<String>, operatorId: String?) {
        if (ids.isEmpty()) return
        val now = nowDb()
        val users = db().query<SysUser> {
            where { id isIn ids }
        }.findList()
        users.forEach { user ->
            user.deleted = true
            user.updatedAt = now
            user.updatedBy = operatorId
            db().update(user)
        }
        val bindings = db().query<SysUserRole> {
            where {
                userId isIn ids
                deleted eq false
            }
        }.findList()
        bindings.forEach { binding ->
            binding.deleted = true
            binding.updatedAt = now
            binding.updatedBy = operatorId
            db().update(binding)
        }
    }

    /** 改密码：库里已有密码时校验 [origin]；首次设置（库里为空）直接写入。 */
    fun changePassword(userId: String, origin: String, target: String) {
        val user = db().query<SysUser> {
            where {
                id eq userId
                deleted eq false
            }
        }.findFirst() ?: throw ApiException(400, "用户不存在：$userId")
        val stored = user.password
        if (!stored.isNullOrEmpty() && !BCrypt.checkpw(origin, stored)) {
            throw ApiException(400, "原密码不正确")
        }
        if (target.isEmpty()) throw ApiException(400, "新密码不能为空")
        user.password = BCrypt.hashpw(target, BCrypt.gensalt())
        user.updatedAt = nowDb()
        db().update(user)
    }

    fun bindRole(userId: String, roleId: Long, operatorId: String?) {
        val now = nowDb()
        val existing = db().query<SysUserRole> {
            where {
                this.userId eq userId
                deleted eq false
            }
        }.findList()
        existing.forEach { binding ->
            binding.deleted = true
            binding.updatedAt = now
            binding.updatedBy = operatorId
            db().update(binding)
        }
        db().insert(
            SysUserRole().apply {
                this.userId = userId
                this.roleId = roleId
                createdAt = now
                createdBy = operatorId
                updatedAt = now
                updatedBy = operatorId
                deleted = false
            }
        )
    }

    /** 当前绑定；没有绑定时按普通用户组兜底。 */
    fun roleOf(userId: String): RoleBinding? {
        val binding = db().query<SysUserRole> {
            where {
                this.userId eq userId
                deleted eq false
            }
            orderBy(id.desc())
            limit(1)
        }.findFirst() ?: return null
        val role = db().query<SysRole> {
            where {
                id eq binding.roleId
                deleted eq false
            }
        }.findFirst()
        return RoleBinding(
            bindingId = binding.id,
            userId = userId,
            roleId = role?.id ?: ROLE_ID_USER,
            roleName = role?.roleName,
            type = role?.type,
        )
    }

    fun roleTypes(userId: String): List<String> {
        val roleIds = db().query<SysUserRole> {
            where {
                this.userId eq userId
                deleted eq false
            }
        }.findList().map { it.roleId }.distinct()
        if (roleIds.isEmpty()) return emptyList()
        return db().query<SysRole> {
            where {
                id isIn roleIds
                deleted eq false
            }
        }.findList().mapNotNull { it.type?.takeIf(String::isNotBlank) }
    }

    /** 注册默认组：优先按 `type = user` 查，查不到回落固定 id。 */
    fun defaultUserRoleId(): Long = db().query<SysRole> {
        where {
            type eq ROLE_TYPE_USER
            deleted eq false
        }
        orderBy(id.asc())
        limit(1)
    }.findFirst()?.id ?: ROLE_ID_USER

    /** 头像文件名（`sys_user.avatar`）；没有设置返回 null。 */
    fun avatarName(userId: String): String? = db().query<SysUser> {
        where {
            id eq userId
            deleted eq false
        }
    }.findFirst()?.avatar

    fun updateAvatar(userId: String, fileName: String, operatorId: String?) {
        val user = db().query<SysUser> {
            where {
                id eq userId
                deleted eq false
            }
        }.findFirst() ?: return
        user.avatar = fileName
        user.updatedAt = nowDb()
        user.updatedBy = operatorId
        db().update(user)
    }

    // ---------------------------------- 内部 ----------------------------------

    /** 角色名命中的用户 id；用于列表 / 计数的关键字过滤。 */
    private fun usersOfRolesMatching(keyword: String): List<String> {
        val roleIds = db().query<SysRole> {
            where {
                deleted eq false
                roleName.contains(keyword)
            }
            select(SysRole::id)
        }.findIds<Long>()
        if (roleIds.isEmpty()) return emptyList()
        return db().query<SysUserRole> {
            where {
                deleted eq false
                roleId isIn roleIds
            }
            select(SysUserRole::userId)
        }.findIds<String>()
    }

    /** 给一页用户补组信息：绑定取最新一条，组信息批量查。 */
    private fun toListRows(users: List<SysUser>): List<UserListRow> {
        if (users.isEmpty()) return emptyList()
        val userIds = users.map { it.id }
        val latest = db().query<SysUserRole> {
            where {
                this.userId isIn userIds
                deleted eq false
            }
            orderBy(id.asc())
        }.findList().groupBy { it.userId }.mapValues { (_, list) -> list.last() }

        val roleIds = latest.values.map { it.roleId }.distinct()
        val roles = if (roleIds.isEmpty()) {
            emptyMap()
        } else {
            db().query<SysRole> {
                where {
                    id isIn roleIds
                    deleted eq false
                }
            }.findList().associateBy { it.id }
        }

        return users.map { user ->
            val role = latest[user.id]?.let { roles[it.roleId] }
            UserListRow(
                id = user.id,
                userId = user.id,
                userName = user.userName,
                realName = user.realName,
                phone = user.phone,
                email = user.email,
                avatar = user.avatar,
                isUse = user.isUse?.let { if (it) 1 else 0 },
                roleId = role?.id,
                roleName = role?.roleName,
                type = role?.type,
                roleType = role?.type,
                createdAt = displayTime(user.createdAt),
                updatedAt = displayTime(user.updatedAt),
            )
        }
    }
}

/** ORM 实体 → 内部完整行（含密码哈希）。 */
internal fun SysUser.toRecord(): UserRecord = UserRecord(
    id = id,
    userName = userName,
    password = password,
    realName = realName,
    phone = phone,
    email = email,
    avatar = avatar,
    isUse = isUse?.let { if (it) 1 else 0 },
    createdAt = createdAt,
    createdBy = createdBy,
    updatedAt = updatedAt,
    updatedBy = updatedBy,
    deleted = deleted,
)
