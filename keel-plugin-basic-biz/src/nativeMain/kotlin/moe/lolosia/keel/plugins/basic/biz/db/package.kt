package moe.lolosia.keel.plugins.basic.biz.db

import moe.lolosia.keel.api.web.ApiException
import moe.lolosia.keel.database.KeelDatabase
import moe.lolosia.keel.database.currentDatabase

/**
 * 取当前插件的数据库；没有安装 database 能力包时按 503 处理。
 *
 * 业务层不缓存连接池：`currentDatabase()` 已经按能力句柄缓存，插件重新启用时会自动重建。
 */
internal fun database(): KeelDatabase =
    currentDatabase() ?: throw ApiException(503, "数据库不可用：请安装 database 能力包")
