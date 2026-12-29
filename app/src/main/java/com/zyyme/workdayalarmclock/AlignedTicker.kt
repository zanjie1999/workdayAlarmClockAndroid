package com.zyyme.workdayalarmclock

import android.os.Handler
import android.os.SystemClock
import kotlin.math.abs

/**
 * 时间对齐刷新
 *
 * timeHandler.postDelayed(this, 1000 - System.currentTimeMillis() % 1000)对不齐任何一点
 * 间隔必须是 1000 的约数（1000、250 等），这样切换频率后仍落在整秒边界上。
 */
class AlignedTicker(private val handler: Handler) {
    private var anchorWall = 0L
    private var anchorUptime = 0L
    private var nextUptime = 0L
    private var interval = 0L

    /** 从下一个整秒网格点开始调度 */
    fun start(runnable: Runnable, intervalMs: Long) {
        handler.removeCallbacks(runnable)
        val wall = System.currentTimeMillis()
        val uptime = SystemClock.uptimeMillis()
        val rem = wall % intervalMs
        val delay = if (rem == 0L) intervalMs else intervalMs - rem
        anchorWall = wall
        anchorUptime = uptime
        interval = intervalMs
        nextUptime = uptime + delay
        handler.postAtTime(runnable, nextUptime)
    }

    /** 在回调末尾调用，排下一次；intervalMs 可以与上次不同（如 1000 ↔ 250） */
    fun scheduleNext(runnable: Runnable, intervalMs: Long) {
        val uptime = SystemClock.uptimeMillis()
        val wall = System.currentTimeMillis()
        if (interval <= 0L || intervalMs != interval) {
            start(runnable, intervalMs)
            return
        }
        val expectedWall = anchorWall + (uptime - anchorUptime)
        if (abs(wall - expectedWall) > WALL_JUMP_TOLERANCE_MS) {
            // 墙钟被改动过，按新的真实时间重新对齐
            start(runnable, intervalMs)
            return
        }
        // 从上一次排定的目标时间推进，而不是从当前时间/本次执行耗时推进，避免累积漂移
        nextUptime += intervalMs
        if (nextUptime <= uptime) {
            // 主线程卡顿错过了刻度：直接跳到下一个未来刻度，不补发
            val steps = (uptime - nextUptime) / intervalMs + 1
            nextUptime += steps * intervalMs
        }
        handler.postAtTime(runnable, nextUptime)
    }

    fun cancel(runnable: Runnable) {
        handler.removeCallbacks(runnable)
        interval = 0L
    }

    private companion object {
        const val WALL_JUMP_TOLERANCE_MS = 100L
    }
}
