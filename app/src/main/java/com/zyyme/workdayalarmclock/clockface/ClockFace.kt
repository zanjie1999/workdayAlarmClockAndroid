package com.zyyme.workdayalarmclock.clockface

import android.view.View
import java.util.Date

/** 表盘所在区域的几何信息 */
data class FaceGeometry(
    val width: Int,
    val height: Int,
    val isRound: Boolean,
    val isVertical: Boolean
)

/** 外层每次刷新时提交给表盘的状态；动画由表盘内部自己驱动 */
data class ClockFaceState(
    val now: Date,
    val showSeconds: Boolean,
    val is24Hour: Boolean,
    val batteryText: String,
    val playbackPositionMs: Int?,
    val playbackDurationMs: Int,
    val lyricsText: String,
    val lyricsActive: Boolean,
    /** 非空表示小智字幕正在显示 */
    val captionText: String?,
    /** 非空表示正在显示临时消息 */
    val message: String?
)

interface ClockFace {
    val view: View

    fun setGeometry(geometry: FaceGeometry)
    fun setShrinkLevel(level: Int)
    fun setDarkTheme(dark: Boolean)
    fun submitState(state: ClockFaceState)
    /** 立即写入一条临时消息（具体显示在顶部条还是日期行由表盘自己决定） */
    fun showMessage(message: String)
    fun setVisible(visible: Boolean)
    fun onActiveChanged(active: Boolean)
}
