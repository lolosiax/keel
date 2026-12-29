package moe.lolosia.keel.plugins.hello

import moe.lolosia.keel.orm.annotation.CascadeType
import moe.lolosia.keel.orm.annotation.Id
import moe.lolosia.keel.orm.annotation.Generated
import moe.lolosia.keel.orm.annotation.ManyToOne
import moe.lolosia.keel.orm.annotation.OneToMany
import moe.lolosia.keel.orm.annotation.Table

/** 关联垂直切片的父实体：一条订单属于一个用户，包含多条明细。 */
@Table("hell_order")
class HellOrder {

    @Id
    @Generated
    var id: Long = 0

    var userId: Long? = null

    var title: String = ""

    @ManyToOne(fk = "userId")
    var user: HellUser? = null

    @OneToMany(
        mappedBy = "orderId",
        cascade = [CascadeType.INSERT, CascadeType.UPDATE, CascadeType.DELETE],
        orphanRemoval = true,
    )
    var items: MutableList<HellOrderItem> = mutableListOf()
}
