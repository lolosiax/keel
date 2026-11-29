package moe.lolosia.keel.orm

import kotlin.reflect.KClass

/**
 * 用于 `@OneToMany` 属性的可变列表。
 *
 * 它区分「未加载」与「确实为空」：[loaded] 为 false 表示还没查过子行；
 * `withChildren` 填充后置为 true，业务通过 add / remove 等修改也会置为 true。
 *
 * 属性类型仍写成 `MutableList<子实体>`，业务不需要感知这个实现。
 */
class Children<T> internal constructor(
    private val delegate: MutableList<T>,
    /** 元素类型；生成器写入时用于校验。 */
    val elementType: KClass<*>? = null,
) : MutableList<T> by delegate {

    var loaded: Boolean = false
        private set

    /** ORM 填充：替换内容并标记已加载。 */
    internal fun markLoaded(values: List<T>) {
        delegate.clear()
        delegate.addAll(values)
        loaded = true
    }

    private fun touch() {
        loaded = true
    }

    override fun add(element: T): Boolean = delegate.add(element).also { touch() }

    override fun add(index: Int, element: T) {
        delegate.add(index, element)
        touch()
    }

    override fun addAll(elements: Collection<T>): Boolean = delegate.addAll(elements).also { touch() }

    override fun addAll(index: Int, elements: Collection<T>): Boolean =
        delegate.addAll(index, elements).also { touch() }

    override fun remove(element: T): Boolean = delegate.remove(element).also { touch() }

    override fun removeAt(index: Int): T = delegate.removeAt(index).also { touch() }

    override fun removeAll(elements: Collection<T>): Boolean = delegate.removeAll(elements).also { touch() }

    override fun retainAll(elements: Collection<T>): Boolean = delegate.retainAll(elements).also { touch() }

    override fun clear() {
        delegate.clear()
        touch()
    }

    override fun set(index: Int, element: T): T = delegate.set(index, element).also { touch() }

    override fun iterator(): MutableIterator<T> = delegate.iterator()

    override fun listIterator(): MutableListIterator<T> = delegate.listIterator()

    override fun listIterator(index: Int): MutableListIterator<T> = delegate.listIterator(index)

    override fun subList(fromIndex: Int, toIndex: Int): MutableList<T> = delegate.subList(fromIndex, toIndex)
}

/** 创建空集合；生成器在 `read` 里调用，业务也可以直接用。 */
fun <T> childrenOf(elementType: KClass<*>? = null): Children<T> =
    Children(ArrayList(), elementType)

/**
 * ORM 填充入口：清空后写入 [values]，并在原对象是 [Children] 时标记已加载。
 *
 * 返回同一个列表实例，便于生成器直接赋值回去。
 */
@Suppress("UNCHECKED_CAST")
fun <E> MutableList<E>.loadChildren(values: List<Any>): MutableList<E> {
    val anyList = this as MutableList<Any>
    anyList.clear()
    anyList.addAll(values)
    (this as? Children<Any>)?.markLoaded(values)
    return this
}
