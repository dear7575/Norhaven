package com.norhaven.app

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/** 删除以后多久才真正执行。 */
const val UNDO_MS = 5_000L

/** 刚删除、几秒内还能撤销的一项；[run] 真正删除，返回失败原因。 */
class Undo(val text: String, val back: () -> Unit, val run: suspend () -> String?)

/** 界面上已经拿掉的内容。读取的列表里可能还有它们，显示时要去掉。 */
class Removed<K, T> {
    private var gone by mutableStateOf<Set<K>>(emptySet())
    private var waiting by mutableStateOf<Map<K, T>>(emptyMap())

    operator fun contains(key: K) = key in gone

    /** 还没真正删除的里面有几个符合条件，用来先把未读数减掉。 */
    fun count(test: (T) -> Boolean) = waiting.values.count(test)

    fun hide(key: K, item: T) {
        gone = gone + key
        waiting = waiting + (key to item)
    }

    fun restore(key: K) {
        gone = gone - key
        waiting = waiting - key
    }

    /** 已经真正删除；列表可能正在刷新，所以仍然记着不显示它。 */
    fun settle(key: K) {
        waiting = waiting - key
    }

    fun clear() {
        gone = emptySet()
        waiting = emptyMap()
    }
}
