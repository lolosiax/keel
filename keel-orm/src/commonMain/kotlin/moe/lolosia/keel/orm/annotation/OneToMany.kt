package moe.lolosia.keel.orm.annotation

/**
 * 一对多：属性类型必须是 `MutableList<子实体>`，不进本表列清单。
 *
 * [mappedBy] 是子实体里指回本表的属性名（必须是已映射的列，例如 `orderId`）。
 * [cascade] 决定 `saveGraph` / `deleteGraph` 是否处理子实体；
 * [orphanRemoval] 为 true 时删除父行前会连同数据库里的全部子行一起删除。
 */
@Target(AnnotationTarget.PROPERTY)
@Retention(AnnotationRetention.BINARY)
annotation class OneToMany(
    val mappedBy: String,
    val cascade: Array<CascadeType> = [],
    val orphanRemoval: Boolean = false,
)
