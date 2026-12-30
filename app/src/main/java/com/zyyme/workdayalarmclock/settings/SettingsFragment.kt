package com.zyyme.workdayalarmclock.settings

import android.Manifest
import android.app.role.RoleManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.core.content.ContextCompat
import androidx.preference.EditTextPreference
import androidx.preference.Preference
import androidx.preference.SwitchPreferenceCompat
import com.zyyme.workdayalarmclock.MeService
import com.zyyme.workdayalarmclock.MeSettings
import com.zyyme.workdayalarmclock.R
import com.zyyme.workdayalarmclock.WebActivity

/**
 * 设置主页：菜单里从「按键绑定」往下的项都搬到这里，按类别分组。
 * 普通开关直接由 MePreferenceDataStore 落盘；需要权限、同步服务、弹确认的走各自监听器。
 */
class SettingsFragment : SettingsBaseFragment() {

    private lateinit var homeLauncherPref: SwitchPreferenceCompat
    private lateinit var cameraServerPref: SwitchPreferenceCompat
    private lateinit var computerSpeakerPref: SwitchPreferenceCompat
    private lateinit var deviceAdminPref: Preference
    private lateinit var cameraPasswordPref: EditTextPreference
    private lateinit var todoUrlPref: EditTextPreference

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        setupDataStore()
        setPreferencesFromResource(R.xml.settings_root, rootKey)

        findPreference<Preference>("tutorial_entry")?.setOnPreferenceClickListener {
            startActivity(Intent(requireContext(), WebActivity::class.java).apply {
                putExtra(
                    WebActivity.EXTRA_URL,
                    "https://code.zyyme.com/zanjie1999/workdayAlarmClockAndroid/blob/master/README.md#%E5%8A%9F%E8%83%BD%E4%BB%8B%E7%BB%8D"
                )
            })
            true
        }
        homeLauncherPref = findPreference("home_launcher_entry")!!
        homeLauncherPref.isPersistent = false
        homeLauncherPref.onPreferenceChangeListener = Preference.OnPreferenceChangeListener { _, newValue ->
            toggleHomeLauncher(newValue as Boolean)
            false
        }

        findPreference<Preference>("write_settings_entry")?.setOnPreferenceClickListener {
            (activity as? SettingsActivity)?.requestWriteSettingsPermission()
            true
        }
        deviceAdminPref = findPreference("device_admin_entry")!!
        deviceAdminPref.setOnPreferenceClickListener {
            (activity as? SettingsActivity)?.openDeviceAdminSettings()
            true
        }
        findPreference<Preference>("accessibility_entry")?.setOnPreferenceClickListener {
            (activity as? SettingsActivity)?.openAccessibilitySettings()
            true
        }
        findPreference<Preference>("developer_options_entry")?.setOnPreferenceClickListener {
            (activity as? SettingsActivity)?.openDeveloperOptions()
            true
        }
        findPreference<Preference>("android_settings_entry")?.setOnPreferenceClickListener {
            try {
                startActivity(Intent(Settings.ACTION_SETTINGS))
            } catch (_: Exception) {
                toast("打开安卓设置失败")
            }
            true
        }
        findPreference<Preference>("key_binding_entry")?.setOnPreferenceClickListener {
            (activity as? SettingsActivity)?.openSubPage(KeyBindingFragment())
            true
        }
        findPreference<Preference>("notification_forward_entry")?.setOnPreferenceClickListener {
            (activity as? SettingsActivity)?.openSubPage(NotificationForwardFragment())
            true
        }
        findPreference<Preference>("womic_entry")?.setOnPreferenceClickListener {
            (activity as? SettingsActivity)?.openSubPage(WomicMicFragment())
            true
        }
        findPreference<Preference>("xiaozhi_entry")?.setOnPreferenceClickListener {
            (activity as? SettingsActivity)?.openSubPage(XiaozhiFragment())
            true
        }
        findPreference<Preference>("camera_auto_brightness_entry")?.setOnPreferenceClickListener {
            openCameraAutoBrightness()
            true
        }

        cameraServerPref = findPreference(MeSettings.KEY_CAMERA_SERVER)!!
        cameraServerPref.onPreferenceChangeListener = Preference.OnPreferenceChangeListener { _, newValue ->
            onCameraServerSwitch(newValue as Boolean)
            false
        }

        computerSpeakerPref = findPreference(MeSettings.KEY_COMPUTER_SPEAKER)!!
        bindTwoState(computerSpeakerPref) { checked ->
            MeSettings.setEnabled(appContext, MeSettings.KEY_COMPUTER_SPEAKER, checked)
            MeService.me?.syncCameraServerSetting()
            true
        }

        cameraPasswordPref = findPreference(MeSettings.KEY_CAMERA_PASSWORD)!!
        cameraPasswordPref.setOnPreferenceChangeListener { _, newValue ->
            val password = (newValue as String).trim().trim('/')
            if (password.any { it == '/' || it == '?' || it == '#' }) {
                toast("密码不能包含 /、?、#")
                return@setOnPreferenceChangeListener false
            }
            MeSettings.setCameraPassword(appContext, password)
            cameraPasswordPref.text = password
            updateCameraPasswordSummary(password)
            MeService.me?.updateCameraPassword()
            false
        }

        todoUrlPref = findPreference(MeSettings.KEY_TODO_URL)!!
        todoUrlPref.setOnPreferenceChangeListener { _, newValue ->
            MeSettings.setTodoUrl(appContext, newValue as String)
            val saved = MeSettings.getTodoUrl(appContext)
            todoUrlPref.text = saved
            updateTodoUrlSummary(saved)
            MeService.me?.refreshTodoNow()
            false
        }
    }

    override fun onResume() {
        super.onResume()
        (activity as? SettingsActivity)?.setSettingsTitle("设置")
        homeLauncherPref.isChecked = isHomeLauncherEnabled()
        cameraServerPref.isChecked = MeSettings.isEnabled(appContext, MeSettings.KEY_CAMERA_SERVER)
        computerSpeakerPref.isChecked = MeSettings.isEnabled(appContext, MeSettings.KEY_COMPUTER_SPEAKER)
        deviceAdminPref.summary =
            if ((activity as? SettingsActivity)?.hasDeviceAdminPermission() == true) "已授权" else "未授权"

        val password = MeSettings.getCameraPassword(appContext)
        cameraPasswordPref.text = password
        updateCameraPasswordSummary(password)
        val todoUrl = MeSettings.getTodoUrl(appContext)
        todoUrlPref.text = todoUrl
        updateTodoUrlSummary(todoUrl)
    }

    private fun updateCameraPasswordSummary(password: String) {
        cameraPasswordPref.summary = if (password.isEmpty()) "未设置" else password
    }

    private fun updateTodoUrlSummary(url: String) {
        todoUrlPref.summary =
            if (url.isEmpty()) "需要返回[\"待办1\",\"待办2\"]的jsonArray或纯文本" else url
    }

    // ---- 作为桌面 ----

    private fun homeLauncherComponent() =
        ComponentName(requireContext().packageName, requireContext().packageName + ".HomeLauncherAlias")

    private fun isHomeLauncherEnabled(): Boolean {
        return requireContext().packageManager.getComponentEnabledSetting(homeLauncherComponent()) ==
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED
    }

    private fun toggleHomeLauncher(enable: Boolean) {
        try {
            requireContext().packageManager.setComponentEnabledSetting(
                homeLauncherComponent(),
                if (enable) {
                    PackageManager.COMPONENT_ENABLED_STATE_ENABLED
                } else {
                    PackageManager.COMPONENT_ENABLED_STATE_DISABLED
                },
                PackageManager.DONT_KILL_APP
            )
            homeLauncherPref.isChecked = enable
        } catch (_: Exception) {
            homeLauncherPref.isChecked = isHomeLauncherEnabled()
            toast("桌面设置修改失败")
            return
        }

        if (enable) {
            requestDefaultHomeSelection()
        } else {
            toast("已取消作为桌面")
        }
    }

    private fun requestDefaultHomeSelection() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val roleManager = requireContext().getSystemService(RoleManager::class.java)
            if (roleManager.isRoleAvailable(RoleManager.ROLE_HOME)) {
                if (roleManager.isRoleHeld(RoleManager.ROLE_HOME)) {
                    toast("当前已是默认桌面")
                } else {
                    startActivity(roleManager.createRequestRoleIntent(RoleManager.ROLE_HOME))
                }
                return
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            try {
                startActivity(Intent(Settings.ACTION_HOME_SETTINGS))
                return
            } catch (_: Exception) {
            }
        }

        toast("请按Home键并选择${getString(R.string.app_name)}作为桌面")
    }

    // ---- IP摄像头 ----

    private fun onCameraServerSwitch(enable: Boolean) {
        if (!enable) {
            MeSettings.setEnabled(appContext, MeSettings.KEY_CAMERA_SERVER, false)
            cameraServerPref.isChecked = false
            MeService.me?.syncCameraServerSetting()
            return
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val missingPermissions = listOf(
                Manifest.permission.CAMERA,
                Manifest.permission.RECORD_AUDIO
            ).filter {
                ContextCompat.checkSelfPermission(requireContext(), it) != PackageManager.PERMISSION_GRANTED
            }
            if (missingPermissions.isNotEmpty()) {
                requestPermissions(
                    missingPermissions.toTypedArray(),
                    SettingsActivity.REQUEST_MEDIA_SERVER_PERMISSIONS
                )
                return
            }
        }
        enableCameraServer()
    }

    private fun enableCameraServer() {
        MeSettings.setEnabled(appContext, MeSettings.KEY_CAMERA_SERVER, true)
        cameraServerPref.isChecked = true
        MeService.me?.syncCameraServerSetting()
    }

    // ---- 摄像头自动亮度入口 ----

    private fun openCameraAutoBrightness() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
            ContextCompat.checkSelfPermission(requireContext(), Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(
                arrayOf(Manifest.permission.CAMERA),
                SettingsActivity.REQUEST_AMBIENT_CAMERA_PERMISSION
            )
            return
        }
        (activity as? SettingsActivity)?.openSubPage(CameraAutoBrightnessFragment())
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        when (requestCode) {
            SettingsActivity.REQUEST_AMBIENT_CAMERA_PERMISSION -> {
                val granted = grantResults.isNotEmpty() &&
                        grantResults[0] == PackageManager.PERMISSION_GRANTED
                if (granted) {
                    (activity as? SettingsActivity)?.openSubPage(CameraAutoBrightnessFragment())
                } else {
                    toast("摄像头权限未授权，无法使用自动亮度")
                }
            }
            SettingsActivity.REQUEST_MEDIA_SERVER_PERMISSIONS -> {
                val hasCamera = ContextCompat.checkSelfPermission(
                    requireContext(),
                    Manifest.permission.CAMERA
                ) == PackageManager.PERMISSION_GRANTED
                val hasMicrophone = ContextCompat.checkSelfPermission(
                    requireContext(),
                    Manifest.permission.RECORD_AUDIO
                ) == PackageManager.PERMISSION_GRANTED
                if (hasCamera || hasMicrophone) {
                    enableCameraServer()
                } else {
                    MeSettings.setEnabled(appContext, MeSettings.KEY_CAMERA_SERVER, false)
                    cameraServerPref.isChecked = false
                    toast("摄像头和麦克风权限都未授权")
                }
            }
        }
    }
}
