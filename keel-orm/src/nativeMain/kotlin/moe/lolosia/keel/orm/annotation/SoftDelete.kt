package moe.lolosia.keel.orm.annotation

/**
 * 软删除标记列；属性的类型必须是 `kotlin.time.Instant?`。
 *
 * 配了这一列后，`delete` 改为写入删除时间，查询默认过滤 `deleted_at is null`；
 * 需要包含已删除行时在查询里调用 `withDeleted()`，物理删除用 `hardDelete`。
 */
@Target(AnnotationTarget.PROPERTY)
@Retention(AnnotationRetention.BINARY)
annotation class SoftDelete
