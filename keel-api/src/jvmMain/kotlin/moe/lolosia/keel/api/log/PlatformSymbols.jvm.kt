package moe.lolosia.keel.api.log

/**
 * JVM 调试回路没有 Native 的模块布局与符号表。
 *
 * 符号还原与地址定位在 JVM 上由 JDWP / 标准堆栈承担，这里保持 no-op。
 */
internal actual fun platformDemangle(raw: String): String? = null

internal actual fun platformLocate(address: Long): FrameLocation? = null
