package moe.lolosia.keel.plugins.ai

/** 读环境变量；变量不存在或为空时返回 `null`。 */
internal expect fun environmentVariable(name: String): String?
