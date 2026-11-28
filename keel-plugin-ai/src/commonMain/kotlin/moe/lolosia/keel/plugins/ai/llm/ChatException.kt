package moe.lolosia.keel.plugins.ai.llm

import moe.lolosia.keel.api.web.ApiException

/**
 * 大模型调用失败；[status] 同时作为 HTTP 状态码与信封的 `code`。
 */
class ChatException(status: Int, message: String) : ApiException(status, message)
