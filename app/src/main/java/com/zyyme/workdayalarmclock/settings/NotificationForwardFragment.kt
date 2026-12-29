package com.zyyme.workdayalarmclock.settings

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.preference.CheckBoxPreference
import androidx.preference.EditTextPreference
import androidx.preference.Preference
import androidx.preference.PreferenceCategory
import androidx.preference.SwitchPreferenceCompat
import com.zyyme.workdayalarmclock.MeSettings
import com.zyyme.workdayalarmclock.R
import com.zyyme.workdayalarmclock.notification.MeNotificationListenerService

/**
 * 通知转发设置子页面：转发 URL、仅息屏推送、应用黑名单。
 * 原来点保存才落盘，这里改一项存一项；URL 变更时按原逻辑检查/申请通知读取权限。
 */
class NotificationForwardFragment : SettingsBaseFragment() {

    private lateinit var urlPref: EditTextPreference
    private lateinit var screenOffPref: SwitchPreferenceCompat

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        setupDataStore()
        setPreferencesFromResource(R.xml.settings_notification_forward, rootKey)

        urlPref = findPreference(MeSettings.KEY_NOTIFICATION_FORWARD_URL)!!
        screenOffPref = findPreference(MeSettings.KEY_NOTIFICATION_FORWARD_SCREEN_OFF_ONLY)!!

        urlPref.setOnPreferenceChangeListener { _, newValue ->
            val url = (newValue as String).trim()
            MeSettings.setNotificationForwardUrl(appContext, url)
            val saved = MeSettings.getNotificationForwardUrl(appContext)
            urlPref.text = saved
            updateUrlSummary(saved)
            if (saved.isEmpty()) {
                toast("通知转发功能已关闭")
            } else {
                requestNotificationListenerPermissionIfNeeded()
            }
            false
        }

        buildBlacklist()
        updateUrlSummary(MeSettings.getNotificationForwardUrl(appContext))
    }

    override fun onResume() {
        super.onResume()
        (activity as? SettingsActivity)?.setSettingsTitle("通知转发设置")
        updateUrlSummary(MeSettings.getNotificationForwardUrl(appContext))
        screenOffPref.isChecked = MeSettings.isEnabled(
            appContext,
            MeSettings.KEY_NOTIFICATION_FORWARD_SCREEN_OFF_ONLY
        )
    }

    private fun updateUrlSummary(url: String) {
        urlPref.summary = if (url.isEmpty()) {
            "通知内容将拼在URL末端推送，也支持标签替换：应用{app}包名{pkg}标题{title}内容{msg}"
        } else {
            url
        }
    }

    private fun buildBlacklist() {
        val category = findPreference<PreferenceCategory>("notification_blacklist_category") ?: return
        val ctx = requireContext()
        val savedBlacklist = MeSettings.getNotificationForwardBlacklist(appContext)
        val recentPackageNames = MeNotificationListenerService.getRecentPackageNames()
        val recentPackageSet = recentPackageNames.toSet()

        fun appDisplayName(packageName: String): String {
            return try {
                val applicationInfo = ctx.packageManager.getApplicationInfo(packageName, 0)
                ctx.packageManager.getApplicationLabel(applicationInfo).toString()
            } catch (_: Exception) {
                packageName
            }
        }

        val recentChoices = recentPackageNames.map { it to appDisplayName(it) }
        val blacklistOnlyChoices = savedBlacklist
            .filterNot { it in recentPackageSet }
            .map { it to appDisplayName(it) }
            .sortedBy { it.second.lowercase() }
        val appChoices = recentChoices + blacklistOnlyChoices

        if (appChoices.isEmpty()) {
            category.addPreference(Preference(ctx).apply {
                key = "notification_blacklist_empty"
                title = "暂无最近转发过通知的应用"
                isSelectable = false
                isPersistent = false
            })
            return
        }

        appChoices.forEach { (packageName, displayName) ->
            val checkBox = CheckBoxPreference(ctx).apply {
                key = "notification_blacklist_$packageName"
                title = displayName
                summary = if (displayName == packageName) null else packageName
                isPersistent = false
                isChecked = packageName in savedBlacklist
            }
            bindTwoState(checkBox) { checked ->
                setBlacklistEntry(packageName, checked)
                true
            }
            category.addPreference(checkBox)
        }
    }

    private fun setBlacklistEntry(packageName: String, blocked: Boolean) {
        val current = MeSettings.getNotificationForwardBlacklist(appContext).toMutableSet()
        if (blocked) current.add(packageName) else current.remove(packageName)
        MeSettings.setNotificationForwardBlacklist(appContext, current)
    }

    private fun requestNotificationListenerPermissionIfNeeded() {
        val ctx = requireContext()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.JELLY_BEAN_MR2) {
            Toast.makeText(ctx, "当前系统不支持通知读取权限", Toast.LENGTH_LONG).show()
            return
        }
        if (isNotificationListenerEnabled()) {
            Toast.makeText(ctx, "通知读取权限已授权", Toast.LENGTH_SHORT).show()
            return
        }
        try {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
            Toast.makeText(ctx, "请开启${getString(R.string.app_name)}通知读取权限", Toast.LENGTH_LONG).show()
        } catch (e: Exception) {
            try {
                startActivity(Intent(Settings.ACTION_SETTINGS))
                Toast.makeText(ctx, "请在系统设置中开启通知读取权限", Toast.LENGTH_LONG).show()
            } catch (e: Exception) {
                Toast.makeText(ctx, "打开通知读取权限设置失败", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun isNotificationListenerEnabled(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.JELLY_BEAN_MR2) {
            return false
        }
        val ctx = requireContext()
        val enabledListeners = Settings.Secure.getString(ctx.contentResolver, "enabled_notification_listeners")
            ?: return false
        val expectedComponent = ComponentName(ctx, MeNotificationListenerService::class.java)
        return enabledListeners.split(":").any { listener ->
            val component = ComponentName.unflattenFromString(listener)
            component?.packageName == expectedComponent.packageName &&
                    component.className == expectedComponent.className
        }
    }
}
