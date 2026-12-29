package com.zyyme.workdayalarmclock.clockface

import android.content.Context
import android.view.MotionEvent
import android.view.View
import com.zyyme.workdayalarmclock.MeSettings
import java.util.Date

/** 表盘样式 */
enum class ClockFaceStyle(val storageValue: String, val label: String) {
    CLASSIC("classic", "经典"),
    DYNAMIC("dynamic", "灵动数字");

    companion object {
        fun read(context: Context): ClockFaceStyle {
            val saved = MeSettings.getString(context, MeSettings.KEY_CLOCK_STYLE, CLASSIC.storageValue)
            return values().firstOrNull { it.storageValue == saved } ?: CLASSIC
        }

        fun save(context: Context, style: ClockFaceStyle) {
            MeSettings.setString(context, MeSettings.KEY_CLOCK_STYLE, style.storageValue)
        }
    }
}

/** 表盘向设置抽屉提供的设置项 */
data class ClockFaceOption(
    val id: String,
    val title: String,
    val value: String
)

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
    fun setDarkTheme(dark: Boolean)
    fun submitState(state: ClockFaceState)
    /** 立即写入一条临时消息（具体显示在顶部条还是日期行由表盘自己决定） */
    fun showMessage(message: String)
    fun setVisible(visible: Boolean)
    fun onActiveChanged(active: Boolean)

    /** 当前表盘提供的专属设置项，按展示顺序返回 */
    fun options(): List<ClockFaceOption>
    /** 点击某个专属设置项：表盘自己改设置并刷新自身 */
    fun onOptionClick(id: String)
    /** 通知条触摸事件；返回 true 表示已消费（只有灵动数字的顶部浮窗会消费） */
    fun handleNotificationTouch(event: MotionEvent): Boolean
}
