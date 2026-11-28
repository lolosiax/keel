package moe.lolosia.keel.plugins.rbac

import kotlinx.serialization.Serializable
import moe.lolosia.keel.api.web.*
import moe.lolosia.keel.plugins.rbac.api.dto.*
import moe.lolosia.keel.plugins.rbac.db.RbacRepository

/**
 * 前端（`lolosia-web`）使用的组接口形状：`POST /api/role/...` 与 `/api/role/permission/...`。
 *
 * 本插件原生暴露的是 `/api/rbac/...`；这里按前端契约再补一层，两套路径共用
 * [RbacService] / [RbacRepository] 的同一份实现与权限节点，避免分叉。
 *
 * 分页键是 `rows` / `total`（用户分页才是 `data` / `total`），与 backend 保持一致。
 */
@Controller("/api")
object RoleCompatController {

    @Serializable
    data class RolePageReq(
        val pageNo: Int? = null,
        val pageSize: Int? = null,
        val roleName: String? = null,
    )

    @Serializable
    data class RoleDestroyReq(val id: Long)

    @Serializable
    data class RoleRulesReq(
        val roleId: Long,
        val rules: List<String> = emptyList(),
    )

    @Serializable
    data class RulesResult(val rules: List<String> = emptyList())

    @Serializable
    class EmptyResult

    private val rbac = RbacService()

    /** 全部未删除的组，前端下拉 / 单选组用。 */
    @POST("/role/list")
    @Permission("rbac.role.read")
    suspend fun list(): List<RoleRow> = RbacRepository.listRoleRows()

    @POST("/role/queryRoleByPage")
    @Permission("rbac.role.read")
    suspend fun page(@Body req: RolePageReq): RolePage =
        rbac.pageRoles(req.pageNo ?: 1, req.pageSize ?: 10, req.roleName)

    @POST("/role/create")
    @Permission("rbac.role.write")
    suspend fun create(ctx: Context, @Body req: RoleCreateReq): RoleRow =
        rbac.createRole(req, ctx.userId()).also { ctx.plugin.host.invalidateAuthorization() }

    @POST("/role/update")
    @Permission("rbac.role.write")
    suspend fun update(ctx: Context, @Body req: RoleUpdateReq): EmptyResult {
        rbac.updateRole(req, ctx.userId())
        ctx.plugin.host.invalidateAuthorization()
        return EmptyResult()
    }

    /** 删除组：拥有者组与仍被绑定的组会被拒。 */
    @POST("/role/destroy")
    @Permission("rbac.role.write")
    suspend fun destroy(ctx: Context, @Body req: RoleDestroyReq): EmptyResult {
        rbac.deleteRole(req.id, ctx.userId())
        ctx.plugin.host.invalidateAuthorization()
        return EmptyResult()
    }

    /** 某组自身规则；库里为空时回退内置默认值。 */
    @POST("/role/permission/list")
    @Permission("rbac.role.read")
    suspend fun roleRules(@Body req: RoleRulesReq): RulesResult =
        RulesResult(rbac.rulesOfRole(req.roleId))

    /** 全量替换某组的规则。 */
    @POST("/role/permission/save")
    @Permission("rbac.role.write")
    suspend fun saveRoleRules(ctx: Context, @Body req: RoleRulesReq): EmptyResult {
        rbac.saveRoleRules(req.roleId, req.rules, ctx.userId())
        ctx.plugin.host.invalidateAuthorization()
        return EmptyResult()
    }
}
