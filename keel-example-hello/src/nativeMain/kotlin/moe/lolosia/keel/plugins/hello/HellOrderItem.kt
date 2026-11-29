package moe.lolosia.keel.plugins.hello

import moe.lolosia.keel.orm.annotation.Generated
import moe.lolosia.keel.orm.annotation.Id
import moe.lolosia.keel.orm.annotation.Table

/** 关联垂直切片的子实体：`orderId` 是唯一真源，`items` 只是父实体的内存视图。 */
@Table("hell_order_item")
class HellOrderItem {

    @Id
    @Generated
    var id: Long = 0

    var orderId: Long? = null

    var name: String = ""
}
