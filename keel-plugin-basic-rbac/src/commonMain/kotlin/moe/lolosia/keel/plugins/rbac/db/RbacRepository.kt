package moe.lolosia.keel.plugins.rbac.db

import moe.lolosia.keel.api.web.ApiException
import moe.lolosia.keel.api.web.Permissions
import moe.lolosia.keel.orm.insert
import moe.lolosia.keel.orm.query
import moe.lolosia.keel.orm.update
import moe.lolosia.keel.plugins.rbac.DefaultGroups
import moe.lolosia.keel.plugins.rbac.api.*
import moe.lolosia.keel.plugins.rbac.api.dto.*
import moe.lolosia.keel.plugins.rbac.db.entity.*
import moe.lolosia.keel.plugins.rbac.displayTime
import moe.lolosia.keel.plugins.rbac.nowDb

/**
 * 组、组规则、用户直授规则的仓库（ORM）。
 *
 * 读写都发生在插件 Worker 线程；数据库连接池由能力包管理，这里不持有连接。
 * 涉及两张表的语义（绑定 + 组详情）用两次批量查询完成，不再写 join。
 */
internal object RbacRepository {

    private fun db() = database()

    // ---------------------------------- 读 ----------------------------------

    /** 全部未删除的组；判定与继承展开都基于这份快照。 */
    fun allRoles(): Map<Long, RoleRef> = db().query<SysRole> {
        where { deleted eq false }
        orderBy(id.asc())
    }.findList().associate { it.id to it.toRoleRef() }

    fun listRoles(): List<RoleRef> = allRoles().values.toList()

    /** 全部未删除的组（含时间字段），供前端的组下拉 / 列表直接渲染。 */
    fun listRoleRows(): List<RoleRow> = db().query<SysRole> {
        where { deleted eq false }
        orderBy(id.asc())
    }.findList().map { it.toRoleRow() }

    fun roleById(id: Long): RoleRef? = db().query<SysRole> {
        where {
            this.id eq id
            deleted eq false
        }
    }.findFirst()?.toRoleRef()

    fun roleByType(type: String): RoleRef? = db().query<SysRole> {
        where {
            this.type eq type
            deleted eq false
        }
        orderBy(id.asc())
        limit(1)
    }.findFirst()?.toRoleRef()

    /** 用户的直接组绑定（按绑定先后）。 */
    fun rolesOf(userId: String): List<RoleRef> {
        val bindings = db().query<SysUserRole> {
            where {
                this.userId eq userId
                deleted eq false
            }
            orderBy(id.asc())
        }.findList()
        if (bindings.isEmpty()) return emptyList()
        val roleIds = bindings.map { it.roleId }.distinct()
        val roles = db().query<SysRole> {
            where {
                id isIn roleIds
                deleted eq false
            }
        }.findList().associateBy { it.id }
        return bindings.mapNotNull { roles[it.roleId]?.toRoleRef() }
    }

    fun roleOf(userId: String): RoleRef? = rolesOf(userId).firstOrNull()

    /** 绑定的组 + 沿 `parent_id` 递归的祖先组（去重，按首次出现顺序）。 */
    fun groupsOf(userId: String): List<RoleRef> {
        val all = allRoles()
        val chain = LinkedHashMap<Long, RoleRef>()
        rolesOf(userId).forEach { binding ->
            var current = all[binding.id]
            while (current != null && !chain.containsKey(current.id)) {
                chain[current.id] = current
                current = current.parentId?.let(all::get)
            }
        }
        return chain.values.toList()
    }

    fun isOwner(userId: String): Boolean =
        groupsOf(userId).any { it.type?.lowercase() == ROLE_TYPE_OWNER }

    /** 某组**自身**的规则：库里有就用库里的，没有回退内置默认值。 */
    fun rulesOfRole(roleId: Long): List<String> {
        val role = roleById(roleId) ?: return emptyList()
        val stored = storedRoleRules(roleId)
        return stored.ifEmpty { DefaultGroups.rulesOf(role.type) }
    }

    fun rulesOfUser(userId: String): List<String> = db().query<SysUserPermission> {
        where {
            this.userId eq userId
            deleted eq false
        }
        orderBy(id.asc())
    }.findList().mapNotNull { it.permission.takeIf(String::isNotBlank) }

    /** 生效规则：组链上各组的规则 + 用户直授，按出现顺序去重。 */
    fun effectiveRules(userId: String): List<String> {
        val grouped = groupsOf(userId).flatMap { role ->
            storedRoleRules(role.id).ifEmpty { DefaultGroups.rulesOf(role.type) }
        }
        return (grouped + rulesOfUser(userId)).distinct()
    }

    // ---------------------------------- 管理 ----------------------------------

    fun pageRoles(pageNo: Int, pageSize: Int, keyword: String?): RolePage {
        val size = pageSize.coerceIn(1, 200)
        val offset = (pageNo.coerceAtLeast(1) - 1) * size
        val value = keyword?.trim().orEmpty()
        val filter: moe.lolosia.keel.orm.QueryScope<SysRole>.() -> Unit = {
            deleted eq false
            if (value.isNotEmpty()) {
                or {
                    roleName.contains(value)
                    type.contains(value)
                }
            }
        }

        val rows = db().query<SysRole> {
            where(filter)
            orderBy(id.asc())
            limit(size).offset(offset)
        }.findList().map { it.toRoleRow() }
        val total = db().query<SysRole> { where(filter) }.findCount()

        return RolePage(rows = rows, total = total)
    }

    fun createRole(req: RoleCreateReq, operatorId: String?): RoleRow {
        val name = req.roleName?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw ApiException(400, "组名不能为空")
        val type = req.type?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw ApiException(400, "组类型（type）不能为空")
        val now = nowDb()
        val role = SysRole().apply {
            roleName = name
            this.type = type
            parentId = req.parentId
            createdAt = now
            createdBy = operatorId
            updatedAt = now
            updatedBy = operatorId
            deleted = false
        }
        db().insert(role)
        val id = db().lastInsertId()
        return roleRow(id) ?: throw ApiException(500, "组写入后无法读回：$id")
    }

    fun updateRole(req: RoleUpdateReq, operatorId: String?) {
        val role = db().query<SysRole> {
            where {
                id eq req.id
                deleted eq false
            }
        }.findFirst() ?: throw ApiException(400, "组不存在：${req.id}")

        req.roleName?.let {
            role.roleName = it.trim().takeIf(String::isNotEmpty) ?: throw ApiException(400, "组名不能为空")
        }
        req.type?.let {
            role.type = it.trim().takeIf(String::isNotEmpty) ?: throw ApiException(400, "组类型不能为空")
        }
        req.parentId?.let {
            if (it == req.id) throw ApiException(400, "组不能以自己为父组")
            role.parentId = it
        }
        role.updatedAt = nowDb()
        role.updatedBy = operatorId
        db().update(role)
    }

    fun deleteRole(id: Long, operatorId: String?) {
        val role = db().query<SysRole> {
            where {
                this.id eq id
                deleted eq false
            }
        }.findFirst() ?: return
        if (role.type?.lowercase() == ROLE_TYPE_OWNER) throw ApiException(400, "拥有者组不许删除")
        val bindings = db().query<SysUserRole> {
            where {
                roleId eq id
                deleted eq false
            }
        }.findCount()
        if (bindings > 0) throw ApiException(400, "组仍绑定着 $bindings 个用户，不能删除")

        role.deleted = true
        role.updatedAt = nowDb()
        role.updatedBy = operatorId
        db().update(role)
    }

    /** 全量替换组规则；非法规则串抛 400，且不落库。 */
    fun saveRoleRules(roleId: Long, rules: List<String>, operatorId: String?) {
        roleById(roleId) ?: throw ApiException(400, "组不存在：$roleId")
        val canonical = canonicalRules(rules)
        db().transaction { tx ->
            val now = nowDb()
            tx.query<SysRolePermission> {
                where {
                    this.roleId eq roleId
                    deleted eq false
                }
            }.findList().forEach { permission ->
                permission.deleted = true
                permission.updatedAt = now
                permission.updatedBy = operatorId
                tx.update(permission)
            }
            canonical.forEach { rule ->
                tx.insert(
                    SysRolePermission().apply {
                        this.roleId = roleId
                        permission = rule
                        createdAt = now
                        createdBy = operatorId
                        updatedAt = now
                        updatedBy = operatorId
                        deleted = false
                    }
                )
            }
        }
    }

    /** 全量替换用户直授规则；非法规则串抛 400，且不落库。 */
    fun saveUserRules(userId: String, rules: List<String>, operatorId: String?) {
        if (userId.isBlank()) throw ApiException(400, "userId 不能为空")
        val canonical = canonicalRules(rules)
        db().transaction { tx ->
            val now = nowDb()
            tx.query<SysUserPermission> {
                where {
                    this.userId eq userId
                    deleted eq false
                }
            }.findList().forEach { permission ->
                permission.deleted = true
                permission.updatedAt = now
                permission.updatedBy = operatorId
                tx.update(permission)
            }
            canonical.forEach { rule ->
                tx.insert(
                    SysUserPermission().apply {
                        this.userId = userId
                        permission = rule
                        createdAt = now
                        createdBy = operatorId
                        updatedAt = now
                        updatedBy = operatorId
                        deleted = false
                    }
                )
            }
        }
    }

    /** 绑定组：同一组重复绑定按幂等处理，否则先撤回旧绑定再插入。 */
    fun bindRole(userId: String, roleId: Long, operatorId: String?) {
        if (userId.isBlank()) throw ApiException(400, "userId 不能为空")
        roleById(roleId) ?: throw ApiException(400, "组不存在：$roleId")
        val already = db().query<SysUserRole> {
            where {
                this.userId eq userId
                this.roleId eq roleId
                deleted eq false
            }
            limit(1)
        }.findFirst()
        if (already != null) return

        val now = nowDb()
        db().transaction { tx ->
            tx.query<SysUserRole> {
                where {
                    this.userId eq userId
                    deleted eq false
                }
            }.findList().forEach { binding ->
                binding.deleted = true
                binding.updatedAt = now
                binding.updatedBy = operatorId
                tx.update(binding)
            }
            tx.insert(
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
    }

    fun unbindRole(userId: String, operatorId: String?) {
        val now = nowDb()
        db().query<SysUserRole> {
            where {
                this.userId eq userId
                deleted eq false
            }
        }.findList().forEach { binding ->
            binding.deleted = true
            binding.updatedAt = now
            binding.updatedBy = operatorId
            db().update(binding)
        }
    }

    // ---------------------------------- 内部 ----------------------------------

    fun roleRow(id: Long): RoleRow? = db().query<SysRole> {
        where {
            this.id eq id
            deleted eq false
        }
    }.findFirst()?.toRoleRow()

    private fun storedRoleRules(roleId: Long): List<String> = db().query<SysRolePermission> {
        where {
            this.roleId eq roleId
            deleted eq false
        }
        orderBy(id.asc())
    }.findList().mapNotNull { it.permission.takeIf(String::isNotBlank) }

    /** 校验并规范化：统一小写、补全符号；任何一条非法即整批失败。 */
    private fun canonicalRules(rules: List<String>): List<String> =
        rules.map { raw ->
            Permissions.canonical(raw) ?: throw ApiException(400, "非法权限规则：$raw")
        }.distinct()
}

private fun SysRole.toRoleRef(): RoleRef = RoleRef(
    id = id,
    name = roleName,
    type = type,
    parentId = parentId,
)

private fun SysRole.toRoleRow(): RoleRow = RoleRow(
    id = id,
    roleName = roleName,
    type = type,
    parentId = parentId,
    createdAt = displayTime(createdAt),
    createdBy = createdBy,
    updatedAt = displayTime(updatedAt),
    updatedBy = updatedBy,
    deleted = deleted,
)
