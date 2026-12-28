package com.zyyme.workdayalarmclock

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.TextView
import java.util.Locale

/**
 * 倒计时面板（view_countdown_panel）的共用控制器：
 * Desk 和 Clock 的浮窗都用它绑同一套按钮和显示逻辑，只管状态刷新，不管浮窗显隐。
 */
class CountdownPanel(
    private val context: Context,
    root: View,
    private val onDismiss: () -> Unit
) {
    private val titleView = root.findViewById<View>(R.id.countdown_title)
    private val timeView = root.findViewById<TextView>(R.id.countdown_time)
    private val addRow = root.findViewById<View>(R.id.countdown_add_row)
    private val startRow = root.findViewById<View>(R.id.countdown_start_row)
    private val clearButton = root.findViewById<TextView>(R.id.countdown_clear)
    private val startButton = root.findViewById<TextView>(R.id.countdown_start)
    private val controlRow = root.findViewById<View>(R.id.countdown_control_row)
    private val pauseButton = root.findViewById<TextView>(R.id.countdown_pause)
    private val stopButton = root.findViewById<TextView>(R.id.countdown_stop)
    private val okRow = root.findViewById<View>(R.id.countdown_ok_row)
    private val okButton = root.findViewById<TextView>(R.id.countdown_ok)

    private val handler = Handler(Looper.getMainLooper())
    private var attached = false
    private val ticker = object : Runnable {
        override fun run() {
            if (!attached || CountdownStore.state != CountdownStore.STATE_RUNNING) return
            renderTime()
            handler.postDelayed(this, TICK_INTERVAL_MS)
        }
    }

    init {
        titleView.setOnClickListener { onDismiss() }
        addRow.findViewById<View>(R.id.countdown_add_0_5).setOnClickListener { CountdownStore.addMinutes(context, 0.5f) }
        addRow.findViewById<View>(R.id.countdown_add_1).setOnClickListener { CountdownStore.addMinutes(context, 1f) }
        addRow.findViewById<View>(R.id.countdown_add_2).setOnClickListener { CountdownStore.addMinutes(context, 2f) }
        addRow.findViewById<View>(R.id.countdown_add_3).setOnClickListener { CountdownStore.addMinutes(context, 3f) }
        addRow.findViewById<View>(R.id.countdown_add_5).setOnClickListener { CountdownStore.addMinutes(context, 5f) }
        addRow.findViewById<View>(R.id.countdown_add_10).setOnClickListener { CountdownStore.addMinutes(context, 10f) }
        clearButton.setOnClickListener { CountdownStore.clear(context) }
        startButton.setOnClickListener { CountdownStore.start(context) }
        pauseButton.setOnClickListener {
            when (CountdownStore.state) {
                CountdownStore.STATE_RUNNING -> CountdownStore.pause(context)
                CountdownStore.STATE_PAUSED -> CountdownStore.resume(context)
            }
        }
        stopButton.setOnClickListener { CountdownStore.stop(context) }
        okButton.setOnClickListener {
            CountdownStore.reset(context)
            onDismiss()
        }
    }

    /** 浮窗显示出来时调用：立刻按当前状态刷一遍，运行中就开着秒表 */
    fun attach() {
        attached = true
        render()
    }

    /** 浮窗收起时调用：停掉刷新 */
    fun detach() {
        attached = false
        handler.removeCallbacks(ticker)
    }

    /** 状态变化时整体刷新按钮显隐和文字 */
    fun render() {
        val state = CountdownStore.state
        val idle = state == CountdownStore.STATE_IDLE
        val runningOrPaused = state == CountdownStore.STATE_RUNNING || state == CountdownStore.STATE_PAUSED
        setVisible(addRow, idle)
        setVisible(startRow, idle)
        setVisible(controlRow, runningOrPaused)
        setVisible(okRow, state == CountdownStore.STATE_FINISHED)
        pauseButton.text = if (state == CountdownStore.STATE_PAUSED) "继续" else "暂停"
        renderTime()
        handler.removeCallbacks(ticker)
        if (attached && state == CountdownStore.STATE_RUNNING) {
            handler.postDelayed(ticker, TICK_INTERVAL_MS)
        }
    }

    private fun renderTime() {
        val state = CountdownStore.state
        if (state == CountdownStore.STATE_FINISHED) {
            // 小智设了提醒文字就顶替"时间到"，显示在原来显示倒计时时间的位置
            timeView.text = CountdownStore.reminderText.ifEmpty { "时间到" }
            return
        }
        val ms = CountdownStore.currentMs()
        timeView.text = formatMs(ms)
        if (state == CountdownStore.STATE_IDLE) {
            // 时间是 0:00 时"清除"和"开始"都没有意义，置灰
            val usable = ms > 0L
            clearButton.isEnabled = usable
            clearButton.alpha = if (usable) 1f else 0.4f
            startButton.isEnabled = usable
            startButton.alpha = if (usable) 1f else 0.4f
        }
    }

    private fun setVisible(view: View, visible: Boolean) {
        val target = if (visible) View.VISIBLE else View.GONE
        if (view.visibility != target) view.visibility = target
    }

    companion object {
        private const val TICK_INTERVAL_MS = 200L

        /** 毫秒 -> 显示文字：0 显示 "0:00"；1 小时内 "M:SS"；超过 1 小时 "H:MM:SS"（秒向上取整） */
        fun formatMs(ms: Long): String {
            if (ms <= 0L) return "0:00"
            val totalSec = (ms + 999L) / 1000L
            val hours = totalSec / 3600L
            val minutes = (totalSec % 3600L) / 60L
            val seconds = totalSec % 60L
            return if (hours > 0L) {
                String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
            } else {
                String.format(Locale.US, "%d:%02d", minutes, seconds)
            }
        }
    }
}
