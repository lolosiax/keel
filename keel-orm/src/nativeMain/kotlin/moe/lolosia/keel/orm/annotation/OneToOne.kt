package moe.lolosia.keel.orm.annotation

/**
 * 一对一：语义与 [ManyToOne] 相同（本表持 FK），分开命名是为了让业务读起来清楚。
 */
@Target(AnnotationTarget.PROPERTY)
@Retention(AnnotationRetention.BINARY)
annotation class OneToOne(
    val fk: String,
    val cascade: Array<CascadeType> = [],
)
