package com.zyyme.workdayalarmclock

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.appcompat.app.AppCompatDelegate
import org.json.JSONObject

/**
 * 设置
 * 代替之前的文件flag
 */
object MeSettings {
    private const val PREFS_NAME = "me_settings"

    // 开机不启动
    const val KEY_DISABLE = "disable"
    // 无屏设备模式
    const val KEY_NO_SCREEN = "no_screen"
    // 时钟模式
    const val KEY_CLOCK = "clock"
    // 使用大屏时钟
    const val KEY_DESK_CLOCK = "desk_clock"
    // 时钟不显示秒
    const val KEY_TSS = "tss"
    // 24小时制
    const val KEY_T24 = "t24"
    // 时钟亮色主题
    const val KEY_WHITE = "white"
    // 显示歌词
    const val KEY_LYRICS = "lyrics"
    // 显示唱片封面（播放平台歌曲时用封面替换壁纸）
    const val KEY_SONG_COVER = "song_cover"
    // 锁定横屏
    const val KEY_LANDSCAPE = "landscape"
    // 强制竖屏布局
    const val KEY_VERTICAL = "vertical"
    // 强制圆屏布局
    const val KEY_ROUND = "round"
    // 吧唧模式
    const val KEY_BADGE_MODE = "badge_mode"
    // 缩小时钟：0 关，1~10 表示时间/日期各占可用高度的 1/(N+2)
    const val KEY_CLOCK_SHRINK = "clock_shrink"
    const val KEY_CLOCK_STYLE = "clock_style"
    const val KEY_DYNAMIC_PALETTE = "dynamic_palette"
    // 开机开热点（辅助功能）
    const val KEY_AP = "ap"
    // 自动回到时钟
    const val KEY_AUTO_BACK_CLOCK = "auto_back_clock"
    // 通知转发地址
    const val KEY_NOTIFICATION_FORWARD_URL = "notification_forward_url"
    // 仅息屏时转发通知
    const val KEY_NOTIFICATION_FORWARD_SCREEN_OFF_ONLY = "notification_forward_screen_off_only"
    // 通知转发黑名单（逗号分隔）
    const val KEY_NOTIFICATION_FORWARD_BLACKLIST = "notification_forward_blacklist"
    // 待办接口地址
    const val KEY_TODO_URL = "todo_url"
    // 按键绑定（Json看README）
    const val KEY_KEY_BINDINGS = "key_bindings"
    // IP摄像头
    const val KEY_CAMERA_SERVER = "camera_server"
    // 作为电脑音箱
    const val KEY_COMPUTER_SPEAKER = "computer_speaker"
    // 摄像头密码
    const val KEY_CAMERA_PASSWORD = "camera_password"
    // 摄像头自动亮度
    const val KEY_CAMERA_AUTO_BRIGHTNESS = "camera_auto_brightness"
    // 档位0系统亮度（0-255）
    const val KEY_CAMERA_BRIGHTNESS_0 = "camera_brightness_0"
    // 档位1系统亮度（0-255）
    const val KEY_CAMERA_BRIGHTNESS_1 = "camera_brightness_1"
    // 档位2系统亮度（0-255）
    const val KEY_CAMERA_BRIGHTNESS_2 = "camera_brightness_2"
    // 档位3系统亮度（0-255）
    const val KEY_CAMERA_BRIGHTNESS_3 = "camera_brightness_3"
    // 档位4系统亮度（0-255）
    const val KEY_CAMERA_BRIGHTNESS_4 = "camera_brightness_4"
    // 档位0关闭屏幕
    const val KEY_CAMERA_CLOSE_SCREEN = "camera_close_screen"
    // 档位1关闭屏幕
    const val KEY_CAMERA_CLOSE_SCREEN_LEVEL_1 = "camera_close_screen_level_1"
    // 保持亮屏时仍关闭屏幕
    const val KEY_CAMERA_CLOSE_SCREEN_KEEP_SCREEN_ON = "camera_close_screen_keep_screen_on"
    // 自动亮屏档位（0-4，0不开）
    const val KEY_CAMERA_AUTO_WAKE_LEVEL = "camera_auto_wake_level"
    // 自动亮度调节间隔
    const val KEY_CAMERA_BRIGHTNESS_INTERVAL = "camera_brightness_interval"
    // 人脸识别
    const val KEY_CAMERA_FACE_WAKE = "camera_face_wake"
    // 环境光传感器亮屏lux（留空不启用）
    const val KEY_LIGHT_SENSOR_WAKE_LUX = "light_sensor_wake_lux"
    // 环境光传感器熄屏lux（留空不启用）
    const val KEY_LIGHT_SENSOR_CLOSE_LUX = "light_sensor_close_lux"
    // 定时亮屏（HHmm，留空不启用）
    const val KEY_SCREEN_TIMER_ON = "screen_timer_on"
    // 定时熄屏（HHmm，留空不启用）
    const val KEY_SCREEN_TIMER_OFF = "screen_timer_off"
    // 大屏时钟遮罩
    const val KEY_DESK_MASK = "desk_mask"
    // 大屏时钟文字白色
    const val KEY_DESK_LIGHT_TEXT = "desk_light_text"
    // 时钟常亮
    const val KEY_DESK_KEEP_SCREEN_ON = "desk_keep_screen_on"
    // 大屏时钟左上角内容（0-5）
    const val KEY_DESK_SLOT_TOP_LEFT = "desk_slot_top_left"
    // 大屏时钟右上角内容
    const val KEY_DESK_SLOT_TOP_RIGHT = "desk_slot_top_right"
    // 大屏时钟左下角内容
    const val KEY_DESK_SLOT_BOTTOM_LEFT = "desk_slot_bottom_left"
    // 大屏时钟右下角内容
    const val KEY_DESK_SLOT_BOTTOM_RIGHT = "desk_slot_bottom_right"
    // 大屏时钟歌词位置（0-1）
    const val KEY_DESK_LYRICS_POSITION = "desk_lyrics_position"


    // 小智AI总开关
    const val KEY_XIAOZHI = "xiaozhi"
    // 小智OTA地址
    const val KEY_XIAOZHI_OTA_URL = "xiaozhi_ota_url"
    // 小智WebSocket地址
    const val KEY_XIAOZHI_WS_URL = "xiaozhi_ws_url"
    // 小智Token
    const val KEY_XIAOZHI_TOKEN = "xiaozhi_token"
    // 小智设备MAC
    const val KEY_XIAOZHI_DEVICE_MAC = "xiaozhi_device_mac"
    // 小智Client ID
    const val KEY_XIAOZHI_CLIENT_ID = "xiaozhi_client_id"
    // 小智模式（auto）
    const val KEY_XIAOZHI_MODE = "xiaozhi_mode"
    // 小智自动继续对话
    const val KEY_XIAOZHI_AUTO_CONTINUE = "xiaozhi_auto_continue"
    // 小智静默超时（秒）
    const val KEY_XIAOZHI_SILENCE_TIMEOUT = "xiaozhi_silence_timeout"
    // 小智对话时暂停音乐
    const val KEY_XIAOZHI_PAUSE_MEDIA = "xiaozhi_pause_media"
    // 小智麦克风降噪
    const val KEY_XIAOZHI_MIC_DENOISE = "xiaozhi_mic_denoise"
    // 小智自动增益（上行响度均衡）
    const val KEY_XIAOZHI_AUTO_GAIN = "xiaozhi_auto_gain"
    // 小智 AI降噪（插件里的 GTCRN 模型）
    const val KEY_XIAOZHI_AI_DENOISE = "xiaozhi_ai_denoise"
    // 小智允许拍照
    const val KEY_XIAOZHI_ALLOW_PHOTO = "xiaozhi_allow_photo"
    // 小智语音唤醒
    const val KEY_XIAOZHI_VOICEWAKE = "xiaozhi_voicewake"
    // 小智说话打断
    const val KEY_XIAOZHI_TALK_INTERRUPT = "xiaozhi_talk_interrupt"
    // 触发智能启停：/ai、语音AI、停止键 按会话状态决定 唤醒/结束/打断
    const val KEY_XIAOZHI_SMART_TOGGLE = "xiaozhi_smart_toggle"
    // 小智唤醒词（多行）
    const val KEY_XIAOZHI_WAKE_KEYWORDS = "xiaozhi_wake_keywords"
    // 小智唤醒阈值（越小越灵敏 0-1小数）
    const val KEY_XIAOZHI_WAKE_THRESHOLD = "xiaozhi_wake_threshold"
    // 待机监听唤醒词时降噪
    const val KEY_XIAOZHI_WAKE_DENOISE = "xiaozhi_wake_denoise"
    // WoMic麦克风（兼容 WO Mic 官方电脑客户端的手机端服务）
    const val KEY_WOMIC_MIC = "womic_mic"
    // 蓝牙连接服务（RFCOMM 监听，供 WoMic 官方电脑客户端蓝牙模式连接）
    const val KEY_WOMIC_BLUETOOTH = "womic_bluetooth"
    // WoMic麦克风降噪（VOICE_COMMUNICATION 通话音源）
    const val KEY_WOMIC_MIC_DENOISE = "womic_mic_denoise"
    // WoMic自动增益（上行响度均衡）
    const val KEY_WOMIC_MIC_AUTO_GAIN = "womic_mic_auto_gain"
    // WoMic AI降噪（插件里的 GTCRN 模型）
    const val KEY_WOMIC_MIC_AI_DENOISE = "womic_mic_ai_denoise"

    // 开机启动应用列表，实际存在 app_list 里，值是逗号分隔的包名
    const val VIRTUAL_KEY_STARTUP_APPS = "startup_apps"
    // 作为桌面，实际是 HomeLauncherAlias 组件的 enabled 状态
    const val VIRTUAL_KEY_HOME_LAUNCHER = "home_launcher"

    const val DEFAULT_XIAOZHI_OTA_URL = "https://api.tenclass.net/xiaozhi/ota/"
    const val DEFAULT_XIAOZHI_WS_URL = "wss://api.tenclass.net/xiaozhi/v1/"
    const val DEFAULT_XIAOZHI_MODE = "auto"
    const val DEFAULT_XIAOZHI_SILENCE_TIMEOUT = 4


    // 每次增加设置项目，都需要维护下面这几个类型KEYS
    private val BOOLEAN_KEYS = setOf(
        KEY_DISABLE, KEY_NO_SCREEN, KEY_CLOCK, KEY_DESK_CLOCK, KEY_TSS, KEY_T24,
        KEY_WHITE, KEY_LYRICS, KEY_SONG_COVER, KEY_LANDSCAPE, KEY_VERTICAL, KEY_ROUND, KEY_BADGE_MODE,
        KEY_AP, KEY_AUTO_BACK_CLOCK, KEY_NOTIFICATION_FORWARD_SCREEN_OFF_ONLY,
        KEY_CAMERA_SERVER, KEY_COMPUTER_SPEAKER, KEY_CAMERA_AUTO_BRIGHTNESS,
        KEY_CAMERA_CLOSE_SCREEN, KEY_CAMERA_CLOSE_SCREEN_LEVEL_1,
        KEY_CAMERA_CLOSE_SCREEN_KEEP_SCREEN_ON, KEY_CAMERA_FACE_WAKE,
        KEY_DESK_MASK, KEY_DESK_LIGHT_TEXT, KEY_DESK_KEEP_SCREEN_ON,
        KEY_XIAOZHI, KEY_XIAOZHI_AUTO_CONTINUE, KEY_XIAOZHI_PAUSE_MEDIA,
        KEY_XIAOZHI_MIC_DENOISE, KEY_XIAOZHI_ALLOW_PHOTO, KEY_XIAOZHI_VOICEWAKE,
        KEY_XIAOZHI_TALK_INTERRUPT, KEY_XIAOZHI_WAKE_DENOISE,
        KEY_XIAOZHI_AUTO_GAIN, KEY_XIAOZHI_AI_DENOISE, KEY_XIAOZHI_SMART_TOGGLE,
        KEY_WOMIC_MIC, KEY_WOMIC_BLUETOOTH, KEY_WOMIC_MIC_DENOISE,
        KEY_WOMIC_MIC_AUTO_GAIN, KEY_WOMIC_MIC_AI_DENOISE
    )

    private val INT_KEYS = setOf(
        KEY_CAMERA_BRIGHTNESS_0, KEY_CAMERA_BRIGHTNESS_1, KEY_CAMERA_BRIGHTNESS_2,
        KEY_CAMERA_BRIGHTNESS_3, KEY_CAMERA_BRIGHTNESS_4, KEY_CAMERA_AUTO_WAKE_LEVEL,
        KEY_DESK_LYRICS_POSITION, KEY_XIAOZHI_SILENCE_TIMEOUT,
        KEY_DESK_SLOT_TOP_LEFT, KEY_DESK_SLOT_TOP_RIGHT,
        KEY_DESK_SLOT_BOTTOM_LEFT, KEY_DESK_SLOT_BOTTOM_RIGHT, KEY_DYNAMIC_PALETTE
    )

    private val FLOAT_KEYS = setOf(KEY_XIAOZHI_WAKE_THRESHOLD)

    private val STRING_KEYS = setOf(
        KEY_NOTIFICATION_FORWARD_URL, KEY_TODO_URL, KEY_KEY_BINDINGS,
        KEY_CAMERA_PASSWORD, KEY_CAMERA_BRIGHTNESS_INTERVAL,
        KEY_SCREEN_TIMER_ON, KEY_SCREEN_TIMER_OFF,
        KEY_XIAOZHI_OTA_URL, KEY_XIAOZHI_WS_URL, KEY_XIAOZHI_TOKEN,
        KEY_XIAOZHI_DEVICE_MAC, KEY_XIAOZHI_CLIENT_ID, KEY_XIAOZHI_MODE,
        KEY_XIAOZHI_WAKE_KEYWORDS, KEY_CLOCK_STYLE
    )

    private val STRING_SET_KEYS = setOf(KEY_NOTIFICATION_FORWARD_BLACKLIST)

    private fun preferences(context: Context) =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    // ---- 热路径开关缓存 ----
    // 按键、手势每次都要判断这两个开关，启动时读一次放内存，
    // 之后只读字段，不再每次按按键都走一遍 SharedPreferences 的锁

    @Volatile
    private var xiaozhiCache = false

    @Volatile
    private var noScreenCache = false

    private var flagsLoaded = false

    // 小智AI 总开关
    val xiaozhiEnabled: Boolean
        get() = xiaozhiCache

    // 无屏设备模式
    val noScreenEnabled: Boolean
        get() = noScreenCache

    var zyymetip = true

    fun zyymetip(context: Context, key: String): Boolean {
        val versionName = context.packageManager.getPackageInfo(context.packageName, 0).versionName
        if (getString(context, "zyymetip_$key", "") != versionName) {
            setString(context, "zyymetip_$key", versionName)
            return true
        }
        return false
    }

    @Synchronized
    fun ensureFlagsLoaded(context: Context) {
        if (flagsLoaded) return
        val prefs = preferences(context.applicationContext)
        xiaozhiCache = prefs.getBoolean(KEY_XIAOZHI, false)
        noScreenCache = prefs.getBoolean(KEY_NO_SCREEN, false)
        flagsLoaded = true
    }

    fun isEnabled(context: Context, key: String, defaultValue: Boolean = false): Boolean {
        return preferences(context).getBoolean(key, defaultValue)
    }

    fun getEnabledKeys(context: Context, keys: Iterable<String>): Set<String> {
        val preferences = preferences(context)
        return keys.filterTo(mutableSetOf()) { key ->
            preferences.getBoolean(key, false)
        }
    }

    fun setEnabled(context: Context, key: String, enabled: Boolean) {
        preferences(context)
            .edit()
            .putBoolean(key, enabled)
            .apply()
        // 热路径开关同步到内存，按键时不再读设置
        when (key) {
            KEY_XIAOZHI -> xiaozhiCache = enabled
            KEY_NO_SCREEN -> noScreenCache = enabled
        }
    }

    fun getInt(context: Context, key: String, defaultValue: Int): Int {
        return preferences(context).getInt(key, defaultValue)
    }

    fun setInt(context: Context, key: String, value: Int) {
        preferences(context)
            .edit()
            .putInt(key, value)
            .apply()
    }

    fun getString(context: Context, key: String, defaultValue: String): String {
        return preferences(context).getString(key, defaultValue).orEmpty()
    }

    fun setString(context: Context, key: String, value: String) {
        preferences(context).edit().putString(key, value).apply()
    }

    private fun parseBoolean(value: String): Boolean? = when (value.lowercase()) {
        "1", "true", "on", "yes" -> true
        "0", "false", "off", "no" -> false
        else -> null
    }

    /** 虚拟键 home_launcher 对应的组件，manifest 里默认 enabled=false */
    private fun homeLauncherComponent(context: Context) =
        ComponentName(context.packageName, context.packageName + ".HomeLauncherAlias")

    private fun isHomeLauncherEnabled(context: Context): Boolean =
        context.packageManager.getComponentEnabledSetting(homeLauncherComponent(context)) ==
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED

    private fun setHomeLauncherEnabled(context: Context, enabled: Boolean) {
        context.packageManager.setComponentEnabledSetting(
            homeLauncherComponent(context),
            if (enabled) PackageManager.COMPONENT_ENABLED_STATE_ENABLED
            else PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
            PackageManager.DONT_KILL_APP
        )
    }

    /**
     * Go 侧 MESETTING 命令的写入：按既有类型落盘，不重载界面。
     * 虚拟键 startup_apps / home_launcher 走各自的实际存储。
     * 返回 false 表示键未知，或值转不成该键的类型。
     */
    fun setRaw(context: Context, key: String, value: String): Boolean {
        val v = value.trim()
        when (key) {
            VIRTUAL_KEY_STARTUP_APPS -> {
                // 逗号分隔的包名，和「开机启动」界面共用 app_list 里那份数据
                val packages = v.split(',').map { it.trim() }.filter { it.isNotEmpty() }
                StartupAppHelper.setStartupAppPackageNames(context, packages)
                return true
            }
            VIRTUAL_KEY_HOME_LAUNCHER -> {
                val enabled = parseBoolean(v) ?: return false
                setHomeLauncherEnabled(context, enabled)
                return true
            }
        }
        return when (key) {
            in BOOLEAN_KEYS -> {
                val enabled = parseBoolean(v) ?: return false
                setEnabled(context, key, enabled)
                true
            }
            in INT_KEYS -> {
                val intValue = v.toIntOrNull() ?: return false
                setInt(context, key, intValue)
                true
            }
            in FLOAT_KEYS -> {
                val floatValue = v.toFloatOrNull() ?: return false
                preferences(context).edit().putFloat(key, floatValue).apply()
                true
            }
            in STRING_SET_KEYS -> {
                val items = v.split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()
                val editor = preferences(context).edit()
                if (items.isEmpty()) editor.remove(key) else editor.putStringSet(key, items)
                editor.apply()
                true
            }
            in STRING_KEYS -> {
                val editor = preferences(context).edit()
                if (v.isEmpty()) editor.remove(key) else editor.putString(key, v)
                editor.apply()
                true
            }
            else -> false
        }
    }

    /**
     * 读当前值，给 MESETTING <key>（不带值）用。
     * 从没写过的键返回 null；集合用逗号拼接。
     */
    fun getRaw(context: Context, key: String): String? {
        when (key) {
            VIRTUAL_KEY_STARTUP_APPS ->
                return StartupAppHelper.getStartupAppPackageNames(context)
                    .joinToString(",").ifEmpty { null }
            VIRTUAL_KEY_HOME_LAUNCHER ->
                return isHomeLauncherEnabled(context).toString()
        }
        val prefs = preferences(context)
        if (!prefs.contains(key)) return null
        return when (key) {
            in BOOLEAN_KEYS -> prefs.getBoolean(key, false).toString()
            in INT_KEYS -> prefs.getInt(key, 0).toString()
            in FLOAT_KEYS -> prefs.getFloat(key, 0f).toString()
            in STRING_SET_KEYS -> prefs.getStringSet(key, emptySet())
                ?.sorted()?.joinToString(",")
            in STRING_KEYS -> prefs.getString(key, null)
            else -> null
        }
    }

    /**
     * 恢复默认：删掉 me_settings 里的键，读取时就会回到代码里的默认值。
     * 虚拟键分别清空 app_list / 关闭 HomeLauncherAlias。
     * 返回 false 表示键未知。
     */
    fun removeRaw(context: Context, key: String): Boolean {
        when (key) {
            VIRTUAL_KEY_STARTUP_APPS -> {
                StartupAppHelper.setStartupAppPackageNames(context, emptyList())
                return true
            }
            VIRTUAL_KEY_HOME_LAUNCHER -> {
                setHomeLauncherEnabled(context, false)
                return true
            }
        }
        if (key !in BOOLEAN_KEYS && key !in INT_KEYS && key !in FLOAT_KEYS &&
            key !in STRING_KEYS && key !in STRING_SET_KEYS
        ) {
            return false
        }
        preferences(context).edit().remove(key).apply()
        return true
    }

    fun createClockIntent(context: Context): Intent {
        val activityClass = if (isEnabled(context, KEY_DESK_CLOCK)) {
            DeskActivity::class.java
        } else {
            ClockActivity::class.java
        }
        return Intent(context, activityClass)
    }

    fun applyClockTheme(context: Context) {
        val nightMode = if (isEnabled(context, KEY_WHITE)) {
            AppCompatDelegate.MODE_NIGHT_NO
        } else {
            AppCompatDelegate.MODE_NIGHT_YES
        }
        AppCompatDelegate.setDefaultNightMode(nightMode)
    }

    fun getNotificationForwardUrl(context: Context): String {
        return preferences(context)
            .getString(KEY_NOTIFICATION_FORWARD_URL, "")
            .orEmpty()
    }

    fun setNotificationForwardUrl(context: Context, url: String) {
        val cleanUrl = url.trim()
        val editor = preferences(context).edit()
        if (cleanUrl.isEmpty()) {
            editor.remove(KEY_NOTIFICATION_FORWARD_URL)
        } else {
            editor.putString(KEY_NOTIFICATION_FORWARD_URL, cleanUrl)
        }
        editor.apply()
    }

    fun getNotificationForwardBlacklist(context: Context): Set<String> {
        return preferences(context)
            .getStringSet(KEY_NOTIFICATION_FORWARD_BLACKLIST, emptySet())
            ?.toSet()
            .orEmpty()
    }

    fun setNotificationForwardBlacklist(context: Context, packageNames: Set<String>) {
        val cleanPackageNames = packageNames.filterTo(mutableSetOf()) { it.isNotBlank() }
        val editor = preferences(context).edit()
        if (cleanPackageNames.isEmpty()) {
            editor.remove(KEY_NOTIFICATION_FORWARD_BLACKLIST)
        } else {
            editor.putStringSet(KEY_NOTIFICATION_FORWARD_BLACKLIST, cleanPackageNames)
        }
        editor.apply()
    }

    fun getTodoUrl(context: Context): String {
        return preferences(context).getString(KEY_TODO_URL, "").orEmpty()
    }

    fun setTodoUrl(context: Context, url: String) {
        val cleanUrl = url.trim()
        val editor = preferences(context).edit()
        if (cleanUrl.isEmpty()) {
            editor.remove(KEY_TODO_URL)
        } else {
            editor.putString(KEY_TODO_URL, cleanUrl)
        }
        editor.apply()
    }

    /** 按键绑定：功能 id -> keyCode，按键路径不查这里，只在启动和弹窗里读写 */
    fun getKeyBindings(context: Context): Map<String, Int> {
        val raw = preferences(context).getString(KEY_KEY_BINDINGS, null) ?: return emptyMap()
        return try {
            val json = JSONObject(raw)
            val result = LinkedHashMap<String, Int>()
            val names = json.keys()
            while (names.hasNext()) {
                val name = names.next()
                val keyCode = json.optInt(name, 0)
                if (keyCode > 0) result[name] = keyCode
            }
            result
        } catch (_: Exception) {
            emptyMap()
        }
    }

    fun setKeyBindings(context: Context, bindings: Map<String, Int>) {
        val editor = preferences(context).edit()
        if (bindings.isEmpty()) {
            editor.remove(KEY_KEY_BINDINGS)
        } else {
            val json = JSONObject()
            bindings.forEach { (actionId, keyCode) -> json.put(actionId, keyCode) }
            editor.putString(KEY_KEY_BINDINGS, json.toString())
        }
        editor.apply()
    }

    fun getCameraPassword(context: Context): String {
        return preferences(context)
            .getString(KEY_CAMERA_PASSWORD, "")
            .orEmpty()
    }

    fun setCameraPassword(context: Context, password: String) {
        val cleanPassword = password.trim().trim('/')
        val editor = preferences(context).edit()
        if (cleanPassword.isEmpty()) {
            editor.remove(KEY_CAMERA_PASSWORD)
        } else {
            editor.putString(KEY_CAMERA_PASSWORD, cleanPassword)
        }
        editor.apply()
    }

    // ---- 小智AI ----

    private fun getTrimmed(context: Context, key: String, def: String = ""): String {
        return preferences(context).getString(key, def).orEmpty().trim()
    }

    private fun putTrimmed(context: Context, key: String, value: String) {
        val cleanValue = value.trim()
        val editor = preferences(context).edit()
        if (cleanValue.isEmpty()) {
            editor.remove(key)
        } else {
            editor.putString(key, cleanValue)
        }
        editor.apply()
    }

    fun getXiaozhiOtaUrl(context: Context): String =
        getTrimmed(context, KEY_XIAOZHI_OTA_URL, DEFAULT_XIAOZHI_OTA_URL)
            .ifEmpty { DEFAULT_XIAOZHI_OTA_URL }

    fun setXiaozhiOtaUrl(context: Context, url: String) = putTrimmed(context, KEY_XIAOZHI_OTA_URL, url)

    fun getXiaozhiWsUrl(context: Context): String =
        getTrimmed(context, KEY_XIAOZHI_WS_URL, DEFAULT_XIAOZHI_WS_URL)
            .ifEmpty { DEFAULT_XIAOZHI_WS_URL }

    fun setXiaozhiWsUrl(context: Context, url: String) = putTrimmed(context, KEY_XIAOZHI_WS_URL, url)

    fun getXiaozhiToken(context: Context): String = getTrimmed(context, KEY_XIAOZHI_TOKEN)

    fun setXiaozhiToken(context: Context, token: String) = putTrimmed(context, KEY_XIAOZHI_TOKEN, token)

    fun getXiaozhiDeviceMac(context: Context): String = getTrimmed(context, KEY_XIAOZHI_DEVICE_MAC)

    fun setXiaozhiDeviceMac(context: Context, mac: String) = putTrimmed(context, KEY_XIAOZHI_DEVICE_MAC, mac)

    fun getXiaozhiClientId(context: Context): String = getTrimmed(context, KEY_XIAOZHI_CLIENT_ID)

    fun setXiaozhiClientId(context: Context, clientId: String) =
        putTrimmed(context, KEY_XIAOZHI_CLIENT_ID, clientId)

    fun getXiaozhiMode(context: Context): String =
        getTrimmed(context, KEY_XIAOZHI_MODE, DEFAULT_XIAOZHI_MODE).ifEmpty { DEFAULT_XIAOZHI_MODE }

    fun setXiaozhiMode(context: Context, mode: String) = putTrimmed(context, KEY_XIAOZHI_MODE, mode)

    fun isXiaozhiAutoContinue(context: Context): Boolean =
        preferences(context).getBoolean(KEY_XIAOZHI_AUTO_CONTINUE, true)

    fun setXiaozhiAutoContinue(context: Context, enabled: Boolean) =
        setEnabled(context, KEY_XIAOZHI_AUTO_CONTINUE, enabled)

    fun getXiaozhiSilenceTimeout(context: Context): Int =
        preferences(context).getInt(KEY_XIAOZHI_SILENCE_TIMEOUT, DEFAULT_XIAOZHI_SILENCE_TIMEOUT)

    fun setXiaozhiSilenceTimeout(context: Context, seconds: Int) =
        setInt(context, KEY_XIAOZHI_SILENCE_TIMEOUT, seconds.coerceIn(2, 60))

    /** 会话期间暂停音乐（外放会糊麦克风，默认打开） */
    fun isXiaozhiPauseMedia(context: Context): Boolean =
        preferences(context).getBoolean(KEY_XIAOZHI_PAUSE_MEDIA, true)

    fun setXiaozhiPauseMedia(context: Context, enabled: Boolean) =
        setEnabled(context, KEY_XIAOZHI_PAUSE_MEDIA, enabled)

    /** 麦克风降噪：开=语音通话链路（HAL 的 AEC/NS/AGC），关=MIC 裸麦（默认关） */
    fun isXiaozhiMicDenoise(context: Context): Boolean =
        preferences(context).getBoolean(KEY_XIAOZHI_MIC_DENOISE, false)

    fun setXiaozhiMicDenoise(context: Context, enabled: Boolean) =
        setEnabled(context, KEY_XIAOZHI_MIC_DENOISE, enabled)

    /**
     * 自动增益：裸麦在多数设备上不给增益，电平能低到 -40dBFS，同一台机器换条链路能差 30dB。
     * 开了就按**说话段的响度**做慢速补偿，把上行电平拉到统一目标（默认开）。
     */
    fun isXiaozhiAutoGain(context: Context): Boolean =
        preferences(context).getBoolean(KEY_XIAOZHI_AUTO_GAIN, true)

    fun setXiaozhiAutoGain(context: Context, enabled: Boolean) =
        setEnabled(context, KEY_XIAOZHI_AUTO_GAIN, enabled)

    /**
     * AI 降噪：调唤醒插件里的 GTCRN 模型把背景噪声压下去（默认关）。
     * 模型和 so 都在插件里，所以插件没装或者版本太旧时这个开关打不开。
     */
    fun isXiaozhiAiDenoise(context: Context): Boolean =
        preferences(context).getBoolean(KEY_XIAOZHI_AI_DENOISE, false)

    fun setXiaozhiAiDenoise(context: Context, enabled: Boolean) =
        setEnabled(context, KEY_XIAOZHI_AI_DENOISE, enabled)

    /** 允许 AI 拍照：开了小智的工具列表里才会出现拍照工具（默认关） */
    fun isXiaozhiAllowPhoto(context: Context): Boolean =
        preferences(context).getBoolean(KEY_XIAOZHI_ALLOW_PHOTO, false)

    fun setXiaozhiAllowPhoto(context: Context, enabled: Boolean) =
        setEnabled(context, KEY_XIAOZHI_ALLOW_PHOTO, enabled)

    /**
     * 语音唤醒：开了才常驻监听「你好小智」（默认关）。
     * 需要先装「工作咩闹钟语音唤醒插件」，没装时开关会打不开。
     */
    fun isXiaozhiVoiceWake(context: Context): Boolean =
        preferences(context).getBoolean(KEY_XIAOZHI_VOICEWAKE, false)

    fun setXiaozhiVoiceWake(context: Context, enabled: Boolean) =
        setEnabled(context, KEY_XIAOZHI_VOICEWAKE, enabled)

    /**
     * 说话打断：播报中音量突然变高就当成人在说话，打断播报（默认关）。
     * 依赖 HAL 的 AEC 压 TTS 回声，降噪关掉时基本失效。
     */
    fun isXiaozhiTalkInterrupt(context: Context): Boolean =
        preferences(context).getBoolean(KEY_XIAOZHI_TALK_INTERRUPT, false)

    fun setXiaozhiTalkInterrupt(context: Context, enabled: Boolean) =
        setEnabled(context, KEY_XIAOZHI_TALK_INTERRUPT, enabled)

    /**
     * 触发智能启停：开了以后 /ai、语音AI、停止键 不再只是「唤醒/打断」，
     * 而是按会话状态来：没在对话=唤醒，聆听中=结束，其余状态=打断。
     * 语音唤醒的触发方式不受影响（默认关）。
     */
    fun isXiaozhiSmartToggle(context: Context): Boolean =
        preferences(context).getBoolean(KEY_XIAOZHI_SMART_TOGGLE, false)

    fun setXiaozhiSmartToggle(context: Context, enabled: Boolean) =
        setEnabled(context, KEY_XIAOZHI_SMART_TOGGLE, enabled)

    /** 语音唤醒词的原始文本（一行一个，sherpa 拼音 token 格式），在插件的设置界面里改 */
    fun getXiaozhiWakeKeywords(context: Context): String =
        preferences(context).getString(KEY_XIAOZHI_WAKE_KEYWORDS, null)
            ?: com.zyyme.workdayalarmclock.wake.WakeWordDefaults.KEYWORDS

    fun setXiaozhiWakeKeywords(context: Context, keywords: String) =
        preferences(context).edit()
            .putString(KEY_XIAOZHI_WAKE_KEYWORDS, keywords)
            .apply()

    /** 语音唤醒触发阈值，越小越灵敏（sherpa 默认 0.25） */
    fun getXiaozhiWakeThreshold(context: Context): Float =
        preferences(context).getFloat(
            KEY_XIAOZHI_WAKE_THRESHOLD,
            com.zyyme.workdayalarmclock.wake.WakeWordDefaults.THRESHOLD
        )

    fun setXiaozhiWakeThreshold(context: Context, threshold: Float) =
        preferences(context).edit()
            .putFloat(KEY_XIAOZHI_WAKE_THRESHOLD, threshold)
            .apply()

    /**
     * 待机监听唤醒词时的麦克风降噪：开=VOICE_COMMUNICATION（HAL 的 AEC），
     * 能把外放的音乐/视频当回声消掉，避免放着音乐被误唤醒；关=裸麦（默认关）。
     */
    fun isXiaozhiWakeDenoise(context: Context): Boolean =
        preferences(context).getBoolean(KEY_XIAOZHI_WAKE_DENOISE, false)

    fun setXiaozhiWakeDenoise(context: Context, enabled: Boolean) =
        setEnabled(context, KEY_XIAOZHI_WAKE_DENOISE, enabled)

    /** WoMic麦克风：开=在后台起 WO Mic 兼容服务，等官方电脑客户端来连（默认关） */
    fun isWomicMicEnabled(context: Context): Boolean =
        preferences(context).getBoolean(KEY_WOMIC_MIC, false)

    fun setWomicMicEnabled(context: Context, enabled: Boolean) =
        setEnabled(context, KEY_WOMIC_MIC, enabled)

    /** 蓝牙连接服务：开=同时监听蓝牙 RFCOMM，供 WoMic 电脑客户端蓝牙模式连接（默认关） */
    fun isWomicBluetoothEnabled(context: Context): Boolean =
        preferences(context).getBoolean(KEY_WOMIC_BLUETOOTH, false)

    fun setWomicBluetoothEnabled(context: Context, enabled: Boolean) =
        setEnabled(context, KEY_WOMIC_BLUETOOTH, enabled)

    /** WoMic麦克风降噪：开=VOICE_COMMUNICATION 通话音源，关=MIC 裸麦（默认关） */
    fun isWomicMicDenoise(context: Context): Boolean =
        preferences(context).getBoolean(KEY_WOMIC_MIC_DENOISE, false)

    fun setWomicMicDenoise(context: Context, enabled: Boolean) =
        setEnabled(context, KEY_WOMIC_MIC_DENOISE, enabled)

    /** WoMic 自动增益：按 20ms 帧做上行响度均衡（默认关） */
    fun isWomicMicAutoGain(context: Context): Boolean =
        preferences(context).getBoolean(KEY_WOMIC_MIC_AUTO_GAIN, false)

    fun setWomicMicAutoGain(context: Context, enabled: Boolean) =
        setEnabled(context, KEY_WOMIC_MIC_AUTO_GAIN, enabled)

    /** WoMic AI降噪：调唤醒插件里的 GTCRN 模型，只支持 16k（默认关） */
    fun isWomicMicAiDenoise(context: Context): Boolean =
        preferences(context).getBoolean(KEY_WOMIC_MIC_AI_DENOISE, false)

    fun setWomicMicAiDenoise(context: Context, enabled: Boolean) =
        setEnabled(context, KEY_WOMIC_MIC_AI_DENOISE, enabled)
}
