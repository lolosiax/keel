package moe.lolosia.keel.orm.annotation

/**
 * 插入与更新时自动写入当前时间；属性的类型必须是 `kotlin.time.Instant?` 或 `Instant`。
 */
@Target(AnnotationTarget.PROPERTY)
@Retention(AnnotationRetention.BINARY)
annotation class WhenModified
