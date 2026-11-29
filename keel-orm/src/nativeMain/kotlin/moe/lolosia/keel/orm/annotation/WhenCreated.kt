package moe.lolosia.keel.orm.annotation

/**
 * 插入时自动写入当前时间；属性的类型必须是 `kotlin.time.Instant?` 或 `Instant`。
 *
 * 由 ORM 在 `insert` 前赋值，不需要手写。
 */
@Target(AnnotationTarget.PROPERTY)
@Retention(AnnotationRetention.BINARY)
annotation class WhenCreated
