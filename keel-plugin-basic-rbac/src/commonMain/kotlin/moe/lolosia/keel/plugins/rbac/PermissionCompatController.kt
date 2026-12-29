package moe.lolosia.keel.plugins.rbac

import kotlinx.serialization.Serializable
import moe.lolosia.keel.api.web.*

/**
 * 前端（`lolosia-web`）使用的权限接口形状：用户直授规则、当前用户生效权限、节点目录。
 *
 * 组规则在 [RoleCompatController]（`/api/role/permission/...`）；这里只处理用户侧与公共查询。
 * 节点目录来自 Host 聚合的 `@Permission` 扫描结果，插件不重复维护。
 */
@Controller("/api")
object PermissionCompatController {

    @Serializable
    data class UserRulesReq(
        val userId: String,
        val rules: List<String> = emptyList(),
    )

    @Serializable
    data class RulesResult(val rules: List<String> = emptyList())

    @Serializable
    data class MyResult(
        val rules: List<String> = emptyList(),
        val owner: Boolean = false,
    )

    @Serializable
    class EmptyResult

    private val rbac = RbacService()

    /** 某用户的直授规则原文。 */
    @POST("/user/permission/list")
    @Permission("rbac.user.read")
    suspend fun userRules(@Body req: UserRulesReq): RulesResult =
        RulesResult(rbac.rulesOfUser(req.userId))

    /** 全量替换某用户的直授规则。 */
    @POST("/user/permission/save")
    @Permission("rbac.user.write")
    suspend fun saveUserRules(ctx: Context, @Body req: UserRulesReq): EmptyResult {
        rbac.saveUserRules(req.userId, req.rules, ctx.userId())
        ctx.plugin.host.invalidateAuthorization(req.userId)
        return EmptyResult()
    }

    /** 当前用户生效的权限；拥有者固定 `+*`，与判定侧兜底一致。 */
    @POST("/permission/my")
    suspend fun my(ctx: Context): MyResult {
        val userId = ctx.userId() ?: throw ApiException(401, "身份认证失败，请重新登录")
        val owner = rbac.isOwner(userId)
        return MyResult(if (owner) listOf("+*") else rbac.effectiveRules(userId), owner)
    }

    /** 全部权限节点；未安装授权实现时这是唯一可用的节点来源。 */
    @POST("/permission/catalog")
    @Permission("rbac.role.read")
    suspend fun catalog(ctx: Context): List<PermissionNode> = ctx.plugin.host.permissionCatalog()
}
