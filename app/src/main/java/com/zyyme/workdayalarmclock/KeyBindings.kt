package com.zyyme.workdayalarmclock

import android.content.Context
import android.os.Build
import android.view.KeyEvent

/**
 * 按键绑定
 *
 * 功能 -> keyCode 的表只在内存里维护，按键处理路径直接查，不读 SharedPreferences；
 * 服务启动时 [ensureLoaded] 读一次，弹窗点保存时 [save] 写回并刷新内存。
 */
object KeyBindings {
    const val ACTION_MULTI_CLICK = "multi_click"
    const val ACTION_AI_WAKE = "ai_wake"
    const val ACTION_STOP = "stop"
    const val ACTION_PLAY_PAUSE = "play_pause"
    const val ACTION_VOLUME_UP = "volume_up"
    const val ACTION_VOLUME_DOWN = "volume_down"
    const val ACTION_PREVIOUS = "previous"
    const val ACTION_NEXT = "next"

    /** 绑定弹窗里的一行：[id] 存盘用，[label] 显示用 */
    data class Action(val id: String, val label: String)

    val actions = listOf(
        Action(ACTION_MULTI_CLICK, "多击键"),
        Action(ACTION_AI_WAKE, "AI唤醒（也可以按住说话）"),
        Action(ACTION_STOP, "停止"),
        Action(ACTION_PLAY_PAUSE, "播放暂停"),
        Action(ACTION_VOLUME_UP, "音量加"),
        Action(ACTION_VOLUME_DOWN, "音量减"),
        Action(ACTION_PREVIOUS, "上一首"),
        Action(ACTION_NEXT, "下一首")
    )

    /** 功能 -> keyCode */
    @Volatile
    private var bindings: Map<String, Int> = emptyMap()

    /** keyCode -> 功能，按键时只查这一张 */
    @Volatile
    private var byKeyCode: Map<Int, String> = emptyMap()

    /**
     * 抓键弹窗开着的时候，按键只给弹窗用，不要顺手触发已经绑定的动作。
     * 电源键、返回键这类到不了弹窗的键，由 [offerKeyToCapture] 从服务那边转进来。
     */
    @Volatile
    var capturing = false
        private set

    @Volatile
    private var captureListener: ((Int) -> Unit)? = null

    /** 开始抓键，[listener] 只会被调用一次 */
    fun beginCapture(listener: (Int) -> Unit) {
        captureListener = listener
        capturing = true
    }

    fun endCapture() {
        capturing = false
        captureListener = null
    }

    /**
     * 抓键期间收到按键：交给弹窗并吞掉，避免顺手触发别的动作。
     * 返回 true 表示这次按键已经被抓键流程吃掉了。
     */
    fun offerKeyToCapture(keyCode: Int): Boolean {
        if (!capturing) return false
        val listener = captureListener
        captureListener = null
        listener?.invoke(keyCode)
        return true
    }

    private var loaded = false

    @Synchronized
    fun ensureLoaded(context: Context) {
        if (loaded) return
        apply(MeSettings.getKeyBindings(context.applicationContext))
        loaded = true
    }

    fun snapshot(): Map<String, Int> = bindings

    fun actionOf(keyCode: Int): String? = byKeyCode[keyCode]

    fun isMultiClickKey(keyCode: Int): Boolean = byKeyCode[keyCode] == ACTION_MULTI_CLICK

    /** 一个键只允许绑一个功能：绑新的时候把占着这个键的旧绑定摘掉 */
    fun bind(draft: MutableMap<String, Int>, actionId: String, keyCode: Int) {
        draft.entries.removeAll { it.value == keyCode && it.key != actionId }
        draft[actionId] = keyCode
    }

    fun save(context: Context, draft: Map<String, Int>) {
        val appContext = context.applicationContext
        if (!loaded) ensureLoaded(appContext)
        val normalized = normalize(draft)
        MeSettings.setKeyBindings(appContext, normalized)
        apply(normalized)
        loaded = true
    }

    /** 丢掉不认识的 id 和重复的 keyCode（先到先得），保证一键一功能 */
    private fun normalize(map: Map<String, Int>): Map<String, Int> {
        val used = HashSet<Int>()
        val result = LinkedHashMap<String, Int>()
        actions.forEach { action ->
            val keyCode = map[action.id] ?: return@forEach
            if (used.add(keyCode)) result[action.id] = keyCode
        }
        return result
    }

    private fun apply(map: Map<String, Int>) {
        val normalized = normalize(map)
        bindings = normalized
        byKeyCode = normalized.entries.associate { (actionId, keyCode) -> keyCode to actionId }
    }

    /** 弹窗里显示的按键名 */
    fun keyName(keyCode: Int): String {
        knownKeyNames[keyCode]?.let { return it }
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT) {
            KeyEvent.keyCodeToString(keyCode).removePrefix("KEYCODE_")
        } else {
            "按键$keyCode"
        }
    }

    private val knownKeyNames = mapOf(
        KeyEvent.KEYCODE_VOLUME_UP to "音量加",
        KeyEvent.KEYCODE_VOLUME_DOWN to "音量减",
        KeyEvent.KEYCODE_VOLUME_MUTE to "静音",
        KeyEvent.KEYCODE_POWER to "电源",
        KeyEvent.KEYCODE_DPAD_CENTER to "确认",
        KeyEvent.KEYCODE_DPAD_UP to "方向上",
        KeyEvent.KEYCODE_DPAD_DOWN to "方向下",
        KeyEvent.KEYCODE_DPAD_LEFT to "方向左",
        KeyEvent.KEYCODE_DPAD_RIGHT to "方向右",
        KeyEvent.KEYCODE_ENTER to "回车",
        KeyEvent.KEYCODE_MENU to "菜单",
        KeyEvent.KEYCODE_BACK to "返回",
        KeyEvent.KEYCODE_HOME to "主页",
        KeyEvent.KEYCODE_CALL to "拨号",
        KeyEvent.KEYCODE_ENDCALL to "挂断",
        KeyEvent.KEYCODE_HEADSETHOOK to "耳机键",
        KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE to "播放暂停键",
        KeyEvent.KEYCODE_MEDIA_PLAY to "播放键",
        KeyEvent.KEYCODE_MEDIA_PAUSE to "暂停键",
        KeyEvent.KEYCODE_MEDIA_STOP to "停止键",
        KeyEvent.KEYCODE_MEDIA_NEXT to "下一首键",
        KeyEvent.KEYCODE_MEDIA_PREVIOUS to "上一首键",
        KeyEvent.KEYCODE_MEDIA_FAST_FORWARD to "快进键",
        KeyEvent.KEYCODE_FOCUS to "对焦(鼻子)",
        KeyEvent.KEYCODE_CAMERA to "拍照",
        KeyEvent.KEYCODE_SOFT_SLEEP to "叮咚Play键",
        KeyEvent.KEYCODE_ZENKAKU_HANKAKU to "照照乐键",
        KeyEvent.KEYCODE_F11 to "F11"
    )
}
