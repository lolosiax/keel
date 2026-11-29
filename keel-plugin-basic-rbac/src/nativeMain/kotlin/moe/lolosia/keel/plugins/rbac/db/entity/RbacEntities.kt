package moe.lolosia.keel.plugins.rbac.db.entity

import moe.lolosia.keel.orm.annotation.Generated
import moe.lolosia.keel.orm.annotation.Id
import moe.lolosia.keel.orm.annotation.Table

/**
 * `sys_role`：组定义与继承关系。
 *
 * 时间列统一用 String 承载 `yyyy-MM-dd HH:mm:ss`（UTC）；MariaDB 的 TIMESTAMP 读回来
 * 由 ORM 的文本映射转成 ISO 文本，展示层再转东八区。
 */
@Table("sys_role")
class SysRole {
    @Id
    @Generated
    var id: Long = 0L

    var roleName: String? = null
    var type: String? = null
    var parentId: Long? = null
    var createdAt: String? = null
    var createdBy: String? = null
    var updatedAt: String? = null
    var updatedBy: String? = null
    var deleted: Boolean = false
}

/** `sys_user_roles`：用户与组的绑定（biz 写入，rbac 读取）。 */
@Table("sys_user_roles")
class SysUserRole {
    @Id
    @Generated
    var id: Long = 0L

    var userId: String = ""
    var roleId: Long = 0L
    var createdAt: String? = null
    var createdBy: String? = null
    var updatedAt: String? = null
    var updatedBy: String? = null
    var deleted: Boolean = false
}

/** `sys_role_permission`：组自身规则。 */
@Table("sys_role_permission")
class SysRolePermission {
    @Id
    @Generated
    var id: Long = 0L

    var roleId: Long = 0L
    var permission: String = ""
    var createdAt: String? = null
    var createdBy: String? = null
    var updatedAt: String? = null
    var updatedBy: String? = null
    var deleted: Boolean = false
}

/** `sys_user_permission`：用户直授规则。 */
@Table("sys_user_permission")
class SysUserPermission {
    @Id
    @Generated
    var id: Long = 0L

    var userId: String = ""
    var permission: String = ""
    var createdAt: String? = null
    var createdBy: String? = null
    var updatedAt: String? = null
    var updatedBy: String? = null
    var deleted: Boolean = false
}
