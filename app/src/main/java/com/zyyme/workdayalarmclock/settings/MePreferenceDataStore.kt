package com.zyyme.workdayalarmclock.settings

import android.content.Context
import androidx.preference.PreferenceDataStore
import com.zyyme.workdayalarmclock.MeSettings
import com.zyyme.workdayalarmclock.xiaozhi.XiaozhiDeviceInfo

/**
 * Preference 页面读写 MeSettings 的桥。
 * 走 MeSettings 而不是直接拿 SharedPreferences，保证 me_settings 的读写规则（空值删键、trim、范围限制）
 * 和内存缓存（小智/无屏模式）跟原来菜单里的开关一致。
 */
class MePreferenceDataStore(context: Context) : PreferenceDataStore() {

    private val appContext = context.applicationContext

    override fun putBoolean(key: String, value: Boolean) {
        // setRaw 按 MeSettings 里的类型表写入，不认识的 key 直接忽略
        MeSettings.setRaw(appContext, key, value.toString())
    }

    override fun putInt(key: String, value: Int) {
        if (key == MeSettings.KEY_XIAOZHI_SILENCE_TIMEOUT) {
            MeSettings.setXiaozhiSilenceTimeout(appContext, value)
        } else {
            MeSettings.setInt(appContext, key, value)
        }
    }

    override fun putFloat(key: String, value: Float) {
        if (key == MeSettings.KEY_XIAOZHI_WAKE_THRESHOLD) {
            MeSettings.setXiaozhiWakeThreshold(appContext, value)
        }
    }

    override fun putString(key: String, value: String?) {
        val v = value.orEmpty()
        when (key) {
            // EditTextPreference 是按字符串落盘的，这两个键实际存的是整数
            MeSettings.KEY_CAMERA_AUTO_WAKE_LEVEL ->
                v.trim().toIntOrNull()?.let { MeSettings.setInt(appContext, key, it) }
            MeSettings.KEY_XIAOZHI_SILENCE_TIMEOUT ->
                MeSettings.setXiaozhiSilenceTimeout(
                    appContext,
                    v.trim().toIntOrNull() ?: MeSettings.DEFAULT_XIAOZHI_SILENCE_TIMEOUT
                )
            MeSettings.KEY_NOTIFICATION_FORWARD_URL -> MeSettings.setNotificationForwardUrl(appContext, v)
            MeSettings.KEY_TODO_URL -> MeSettings.setTodoUrl(appContext, v)
            MeSettings.KEY_CAMERA_PASSWORD -> MeSettings.setCameraPassword(appContext, v)
            MeSettings.KEY_XIAOZHI_OTA_URL -> MeSettings.setXiaozhiOtaUrl(appContext, v)
            MeSettings.KEY_XIAOZHI_WS_URL -> MeSettings.setXiaozhiWsUrl(appContext, v)
            MeSettings.KEY_XIAOZHI_TOKEN -> MeSettings.setXiaozhiToken(appContext, v)
            MeSettings.KEY_XIAOZHI_DEVICE_MAC -> MeSettings.setXiaozhiDeviceMac(appContext, v)
            MeSettings.KEY_XIAOZHI_CLIENT_ID -> MeSettings.setXiaozhiClientId(appContext, v)
            MeSettings.KEY_XIAOZHI_MODE -> MeSettings.setXiaozhiMode(appContext, v)
            MeSettings.KEY_XIAOZHI_WAKE_KEYWORDS -> MeSettings.setXiaozhiWakeKeywords(appContext, v)
            else -> MeSettings.setString(appContext, key, v)
        }
    }

    override fun putStringSet(key: String, values: Set<String>?) {
        if (key == MeSettings.KEY_NOTIFICATION_FORWARD_BLACKLIST) {
            MeSettings.setNotificationForwardBlacklist(appContext, values.orEmpty())
        }
    }

    override fun getBoolean(key: String, defValue: Boolean): Boolean =
        MeSettings.isEnabled(appContext, key, defValue)

    override fun getInt(key: String, defValue: Int): Int =
        MeSettings.getInt(appContext, key, defValue)

    override fun getFloat(key: String, defValue: Float): Float =
        if (key == MeSettings.KEY_XIAOZHI_WAKE_THRESHOLD) {
            MeSettings.getXiaozhiWakeThreshold(appContext)
        } else {
            defValue
        }

    override fun getString(key: String, defValue: String?): String? = when (key) {
        // 这两个键在 MeSettings 里是 int 存的，EditTextPreference 按字符串读，不能直接走 getString
        MeSettings.KEY_CAMERA_AUTO_WAKE_LEVEL ->
            MeSettings.getInt(appContext, key, defValue?.toIntOrNull() ?: 0).toString()
        MeSettings.KEY_XIAOZHI_SILENCE_TIMEOUT ->
            MeSettings.getXiaozhiSilenceTimeout(appContext).toString()
        MeSettings.KEY_XIAOZHI_WS_URL -> MeSettings.getXiaozhiWsUrl(appContext)
        MeSettings.KEY_XIAOZHI_WAKE_KEYWORDS -> MeSettings.getXiaozhiWakeKeywords(appContext)
        MeSettings.KEY_XIAOZHI_DEVICE_MAC -> XiaozhiDeviceInfo.deviceMac(appContext)
        else -> MeSettings.getString(appContext, key, defValue.orEmpty())
    }

    override fun getStringSet(key: String, defValues: Set<String>?): Set<String>? {
        if (key == MeSettings.KEY_NOTIFICATION_FORWARD_BLACKLIST) {
            val saved = MeSettings.getNotificationForwardBlacklist(appContext)
            if (saved.isNotEmpty()) return saved
        }
        return defValues
    }
}
