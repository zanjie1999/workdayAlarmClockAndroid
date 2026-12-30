package com.zyyme.workdayalarmclock.xiaozhi

import java.util.concurrent.CopyOnWriteArrayList

/**
 * 会话字幕的全局状态位。
 * 界面（clock / desk）只是读它，不参与会话逻辑。
 */
object XiaozhiCaption {

    @Volatile
    var active: Boolean = false
        private set

    /** 当前要显示的一行文字（状态或识别/回复内容） */
    @Volatile
    var text: String = ""
        private set

    /** 会话是否还在进行：结束后迟到的 set 一律忽略，避免字幕卡在界面上 */
    @Volatile
    private var sessionAlive: Boolean = false

    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    /** 会话开始：允许写字幕，并清掉上一轮可能残留的内容 */
    fun begin() {
        sessionAlive = true
        if (!active && text.isEmpty()) return
        active = false
        text = ""
        notifyChanged()
    }

    fun set(value: String) {
        if (!sessionAlive) return
        active = true
        if (text == value) return
        text = value
        notifyChanged()
    }

    fun clear() {
        sessionAlive = false
        if (!active && text.isEmpty()) return
        active = false
        text = ""
        notifyChanged()
    }

    fun addListener(listener: () -> Unit) {
        listeners.addIfAbsent(listener)
    }

    fun removeListener(listener: () -> Unit) {
        listeners.remove(listener)
    }

    private fun notifyChanged() {
        for (listener in listeners) {
            try {
                listener()
            } catch (ignored: Throwable) {
            }
        }
    }
}
