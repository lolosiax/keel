package moe.lolosia.keel.plugins.basic.biz.db

import moe.lolosia.keel.plugins.basic.biz.api.dto.UserRow
import moe.lolosia.keel.plugins.basic.biz.displayTime

/**
 * `sys_user` 的完整一行（含密码哈希）。
 *
 * 只在插件内部使用；对外的 [UserRow] 由 [toRow] 去掉 `password`。
 */
internal class UserRecord(
    val id: String,
    val userName: String,
    val password: String?,
    val realName: String?,
    val phone: String?,
    val email: String?,
    val avatar: String?,
    val isUse: Int?,
    val createdAt: String?,
    val createdBy: String?,
    val updatedAt: String?,
    val updatedBy: String?,
    val deleted: Boolean,
)

internal fun UserRecord.toRow(): UserRow = UserRow(
    id = id,
    userName = userName,
    realName = realName,
    phone = phone,
    email = email,
    avatar = avatar,
    isUse = isUse,
    createdAt = displayTime(createdAt),
    createdBy = createdBy,
    updatedAt = displayTime(updatedAt),
    updatedBy = updatedBy,
    deleted = deleted,
)
