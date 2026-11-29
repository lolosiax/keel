package moe.lolosia.keel.orm.annotation

/**
 * 乐观锁版本列；属性的类型必须是 `Long` 或 `Int`。
 *
 * `update` 会把 `version` 加一并把它写进 WHERE；受影响行数为 0 时抛
 * [moe.lolosia.keel.orm.OptimisticLockException]，调用方应重读后重试。
 * `insert` 前版本为 0 也可以交给业务初始化。
 */
@Target(AnnotationTarget.PROPERTY)
@Retention(AnnotationRetention.BINARY)
annotation class Version
