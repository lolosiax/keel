package moe.lolosia.keel.orm.annotation

/**
 * 多对一：属性类型是目标实体，不是列；真实写入值是 [fk] 指向的本表列属性。
 *
 * `withRef` 会按 FK 批量补全对象；`saveGraph` 在 [CascadeType.INSERT] /
 * [CascadeType.UPDATE] 时先保存目标实体，再把它回填到 [fk]。
 */
@Target(AnnotationTarget.PROPERTY)
@Retention(AnnotationRetention.BINARY)
annotation class ManyToOne(
    val fk: String,
    val cascade: Array<CascadeType> = [],
)
