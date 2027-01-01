package com.xiao.feng.features.items.chat.ai

/** 线程安全的有界去重集合: 按插入顺序 (FIFO) 淘汰最旧的键, 最多保留 [capacity] 个键。 */
class BoundedDedupSet<T>(private val capacity: Int) {

    private val keys = LinkedHashMap<T, Unit>(capacity, 0.75f, false)

    /** 键不存在时记录并返回 true; 已存在时返回 false。 */
    fun add(key: T): Boolean = synchronized(keys) {
        if (keys.containsKey(key)) return@synchronized false
        if (keys.size >= capacity) {
            val iterator = keys.entries.iterator()
            iterator.next()
            iterator.remove()
        }
        keys[key] = Unit
        true
    }

    fun clear() {
        synchronized(keys) { keys.clear() }
    }
}
