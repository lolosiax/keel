// 由 keel-plugin-ksp 生成，不要手改。
package moe.lolosia.keel.plugins.ai.api.service

import moe.lolosia.keel.api.annotation.PublicApi
import moe.lolosia.keel.plugins.ai.api.dto.TokenUsageBucket
import moe.lolosia.keel.plugins.ai.api.dto.TokenUsageSnapshot

/**
 * Token 用量只读契约。
 *
 * 供仪表盘这类消费方使用；写入由本插件的对话链路负责，消费方不会拿到写接口。
 */
@PublicApi
interface TokenUsageReader {

    /** 今日（北京时间）累计用量。 */
    suspend fun today(): TokenUsageSnapshot

    /** 最近 [limit] 个已落库的小时桶，按时间升序。 */
    suspend fun recent(limit: Int): List<TokenUsageBucket>
}
