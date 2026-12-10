package moe.lolosia.keel.api.log

/** 日志级别；名称直接用于输出前缀。 */
enum class LogLevel {
    TRACE,
    DEBUG,
    INFO,
    WARN,
    ERROR,
    FATAL;

    companion object {
        /** 解析配置里的级别名（大小写不敏感）；未知值返回 null。 */
        fun parse(value: String?): LogLevel? {
            val name = value?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            return entries.firstOrNull { it.name.equals(name, ignoreCase = true) }
        }
    }
}
