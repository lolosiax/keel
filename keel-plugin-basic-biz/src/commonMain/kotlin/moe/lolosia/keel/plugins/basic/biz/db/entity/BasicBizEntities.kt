package moe.lolosia.keel.plugins.basic.biz.db.entity

import moe.lolosia.keel.orm.annotation.Generated
import moe.lolosia.keel.orm.annotation.Id
import moe.lolosia.keel.orm.annotation.Table

/**
 * `sys_user`：账号主体。
 *
 * 时间列在 MariaDB 里是 `timestamp`、SQLite 里是文本；统一用 String 承载
 * `yyyy-MM-dd HH:mm:ss`（UTC），ORM 读取时会自动把 TIMESTAMP 转成 ISO 文本。
 * 删除标记是普通布尔列，不用 `@SoftDelete`（老库的 `deleted` 语义是整行隐藏）。
 */
@Table("sys_user")
class SysUser {
    @Id
    var id: String = ""

    var userName: String = ""
    var password: String? = null
    var realName: String? = null
    var phone: String? = null
    var email: String? = null
    var avatar: String? = null
    var isUse: Boolean? = null
    var createdAt: String? = null
    var createdBy: String? = null
    var updatedAt: String? = null
    var updatedBy: String? = null
    var deleted: Boolean = false
}

/** `sys_sessions`：token 即主键，过期时间放在 `data` 的 JSON 里。 */
@Table("sys_sessions")
class SysSession {
    @Id
    var id: String = ""

    var userId: String? = null
    var data: String? = null
    var createdAt: String? = null
    var updatedAt: String? = null
    var deleted: Boolean = false
}

/** `sys_role`：组定义（数据归 rbac，biz 只读与默认组兜底）。 */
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

/** `sys_user_roles`：用户与组的绑定。 */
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
