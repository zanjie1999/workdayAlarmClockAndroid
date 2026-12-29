package com.zyyme.workdayalarmclock.settings

import android.Manifest
import android.content.DialogInterface
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Window
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.preference.EditTextPreference
import androidx.preference.Preference
import androidx.preference.PreferenceCategory
import androidx.preference.SeekBarPreference
import androidx.preference.SwitchPreferenceCompat
import com.zyyme.workdayalarmclock.ClockActivity
import com.zyyme.workdayalarmclock.DeskActivity
import com.zyyme.workdayalarmclock.MainActivity
import com.zyyme.workdayalarmclock.MeService
import com.zyyme.workdayalarmclock.MeSettings
import com.zyyme.workdayalarmclock.R
import com.zyyme.workdayalarmclock.ScreenTimer
import com.zyyme.workdayalarmclock.camera.LightSensorScreenController
import java.util.Calendar

/**
 * 摄像头自动亮度子页面：原来带实时预览标题的大弹窗。
 * 进页面打开预览和状态轮询，离开页面收掉预览并把改动同步给服务
 * （预览期间不能直接 syncSettings，会把预览采样停掉）。
 */
class CameraAutoBrightnessFragment : SettingsBaseFragment() {

    private lateinit var statusPref: Preference
    private lateinit var enabledPref: SwitchPreferenceCompat
    private lateinit var deviceAdminPref: Preference
    private lateinit var faceWakePref: SwitchPreferenceCompat
    private lateinit var closeScreenPref: SwitchPreferenceCompat
    private lateinit var closeScreenLevel1Pref: SwitchPreferenceCompat
    private lateinit var keepScreenOnPref: SwitchPreferenceCompat
    private lateinit var wakeLevelPref: EditTextPreference
    private lateinit var intervalPref: EditTextPreference
    private var lightWakePref: EditTextPreference? = null
    private var lightClosePref: EditTextPreference? = null
    private lateinit var timerOnPref: Preference
    private lateinit var timerOffPref: Preference

    private val handler = Handler(Looper.getMainLooper())
    private var needsAmbientSync = false
    private val statusUpdater = object : Runnable {
        override fun run() {
            refreshStatus()
            handler.postDelayed(this, STATUS_REFRESH_INTERVAL_MS)
        }
    }

    companion object {
        private const val STATUS_REFRESH_INTERVAL_MS = 500L
    }

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        setupDataStore()
        setPreferencesFromResource(R.xml.settings_camera_auto_brightness, rootKey)

        statusPref = findPreference("camera_ambient_status")!!

        enabledPref = findPreference(MeSettings.KEY_CAMERA_AUTO_BRIGHTNESS)!!
        bindTwoState(enabledPref) { checked ->
            MeSettings.setEnabled(appContext, MeSettings.KEY_CAMERA_AUTO_BRIGHTNESS, checked)
            if (checked) (activity as? SettingsActivity)?.requestWriteSettingsPermission()
            needsAmbientSync = true
            true
        }

        faceWakePref = findPreference(MeSettings.KEY_CAMERA_FACE_WAKE)!!
        bindTwoState(faceWakePref) { checked ->
            MeSettings.setEnabled(appContext, MeSettings.KEY_CAMERA_FACE_WAKE, checked)
            MeService.me?.setAmbientPreviewFaceWakeEnabled(checked)
            needsAmbientSync = true
            true
        }

        deviceAdminPref = findPreference("device_admin_entry")!!
        deviceAdminPref.setOnPreferenceClickListener {
            (activity as? SettingsActivity)?.openDeviceAdminSettings()
            true
        }

        listOf(
            MeSettings.KEY_CAMERA_BRIGHTNESS_1,
            MeSettings.KEY_CAMERA_BRIGHTNESS_2,
            MeSettings.KEY_CAMERA_BRIGHTNESS_3,
            MeSettings.KEY_CAMERA_BRIGHTNESS_4
        ).forEach { key ->
            val pref = findPreference<SeekBarPreference>(key) ?: return@forEach
            pref.setOnPreferenceChangeListener { _, newValue ->
                applyManualSystemBrightness(newValue as Int)
                needsAmbientSync = true
                true
            }
        }

        closeScreenPref = bindCloseScreenSwitch(MeSettings.KEY_CAMERA_CLOSE_SCREEN)
        closeScreenLevel1Pref = bindCloseScreenSwitch(MeSettings.KEY_CAMERA_CLOSE_SCREEN_LEVEL_1)
        keepScreenOnPref = bindCloseScreenSwitch(MeSettings.KEY_CAMERA_CLOSE_SCREEN_KEEP_SCREEN_ON)

        wakeLevelPref = findPreference(MeSettings.KEY_CAMERA_AUTO_WAKE_LEVEL)!!
        wakeLevelPref.setOnPreferenceChangeListener { _, newValue ->
            val wake = (newValue as String).trim().toIntOrNull()
            if (wake == null || wake !in 0..4) {
                toast("请输入0到4")
                return@setOnPreferenceChangeListener false
            }
            MeSettings.setInt(appContext, MeSettings.KEY_CAMERA_AUTO_WAKE_LEVEL, wake)
            wakeLevelPref.text = wake.toString()
            wakeLevelPref.summary = wake.toString()
            needsAmbientSync = true
            false
        }

        intervalPref = findPreference(MeSettings.KEY_CAMERA_BRIGHTNESS_INTERVAL)!!
        intervalPref.setOnPreferenceChangeListener { _, newValue ->
            val normalized = (newValue as String).trim().ifEmpty { "0" }
            val minutes = normalized.toDoubleOrNull()
            if (minutes == null || minutes < 0.0) {
                toast("请输入大于等于0的分钟数")
                return@setOnPreferenceChangeListener false
            }
            MeSettings.setString(appContext, MeSettings.KEY_CAMERA_BRIGHTNESS_INTERVAL, normalized)
            intervalPref.text = normalized
            intervalPref.summary = normalized
            needsAmbientSync = true
            false
        }

        val sensorCategory = findPreference<PreferenceCategory>("light_sensor_category")
        if (LightSensorScreenController.hasLightSensor(requireContext())) {
            lightWakePref = findPreference<EditTextPreference>(MeSettings.KEY_LIGHT_SENSOR_WAKE_LUX)?.also { bindLuxPref(it) }
            lightClosePref = findPreference<EditTextPreference>(MeSettings.KEY_LIGHT_SENSOR_CLOSE_LUX)?.also { bindLuxPref(it) }
        } else if (sensorCategory != null) {
            preferenceScreen.removePreference(sensorCategory)
        }

        timerOnPref = findPreference("screen_timer_on_entry")!!
        timerOffPref = findPreference("screen_timer_off_entry")!!
        timerOnPref.setOnPreferenceClickListener {
            showTimePicker(MeSettings.KEY_SCREEN_TIMER_ON)
            true
        }
        timerOffPref.setOnPreferenceClickListener {
            showTimePicker(MeSettings.KEY_SCREEN_TIMER_OFF)
            true
        }
    }

    private fun bindCloseScreenSwitch(key: String): SwitchPreferenceCompat {
        val pref = findPreference<SwitchPreferenceCompat>(key)!!
        bindTwoState(pref) { checked ->
            if (checked && (activity as? SettingsActivity)?.hasDeviceAdminPermission() != true) {
                (activity as? SettingsActivity)?.openDeviceAdminSettings()
                return@bindTwoState false
            }
            MeSettings.setEnabled(appContext, key, checked)
            needsAmbientSync = true
            true
        }
        return pref
    }

    private fun bindLuxPref(pref: EditTextPreference) {
        pref.setOnPreferenceChangeListener { _, newValue ->
            val text = (newValue as String).trim()
            if (text.isNotEmpty() && LightSensorScreenController.parseLux(text) == null) {
                toast("请输入大于等于0的整数")
                return@setOnPreferenceChangeListener false
            }
            MeSettings.setString(appContext, pref.key, text)
            pref.text = text
            pref.summary = if (text.isEmpty()) "留空不启用" else text
            needsAmbientSync = true
            false
        }
    }

    override fun onResume() {
        super.onResume()
        (activity as? SettingsActivity)?.setSettingsTitle("摄像头自动亮度")
        needsAmbientSync = false

        refreshSwitchesAndSummaries()
        // 和原来弹窗打开时一致：进来就开预览、启环境光预览，离开页面在 onPause 收掉
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M ||
            ContextCompat.checkSelfPermission(requireContext(), Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        ) {
            MeService.me?.startAmbientBrightnessPreview()
        }
        MeService.me?.beginLightSensorPreview()
        handler.removeCallbacks(statusUpdater)
        handler.post(statusUpdater)
    }

    override fun onPause() {
        handler.removeCallbacks(statusUpdater)
        if (needsAmbientSync) {
            needsAmbientSync = false
            // 预览期间直接 syncSettings 会把预览采样停掉，这里先 sync 再收预览，让 endLivePreview 按新设置重启
            MeService.me?.syncAmbientBrightnessSetting()
        }
        MeService.me?.stopAmbientBrightnessPreview()
        MeService.me?.endLightSensorPreview()
        super.onPause()
    }

    private fun refreshSwitchesAndSummaries() {
        enabledPref.isChecked = MeSettings.isEnabled(appContext, MeSettings.KEY_CAMERA_AUTO_BRIGHTNESS)
        faceWakePref.isChecked = MeSettings.isEnabled(appContext, MeSettings.KEY_CAMERA_FACE_WAKE)
        closeScreenPref.isChecked = MeSettings.isEnabled(appContext, MeSettings.KEY_CAMERA_CLOSE_SCREEN)
        deviceAdminPref.summary =
            if ((activity as? SettingsActivity)?.hasDeviceAdminPermission() == true) "已授权" else "未授权"
        closeScreenLevel1Pref.isChecked = MeSettings.isEnabled(appContext, MeSettings.KEY_CAMERA_CLOSE_SCREEN_LEVEL_1)
        keepScreenOnPref.isChecked = MeSettings.isEnabled(appContext, MeSettings.KEY_CAMERA_CLOSE_SCREEN_KEEP_SCREEN_ON)
        wakeLevelPref.summary = MeSettings.getInt(appContext, MeSettings.KEY_CAMERA_AUTO_WAKE_LEVEL, 0).toString()
        intervalPref.summary = MeSettings.getString(appContext, MeSettings.KEY_CAMERA_BRIGHTNESS_INTERVAL, "0")
        lightWakePref?.let {
            val value = MeSettings.getString(appContext, MeSettings.KEY_LIGHT_SENSOR_WAKE_LUX, "")
            it.summary = if (value.isEmpty()) "留空不启用" else value
        }
        lightClosePref?.let {
            val value = MeSettings.getString(appContext, MeSettings.KEY_LIGHT_SENSOR_CLOSE_LUX, "")
            it.summary = if (value.isEmpty()) "留空不启用" else value
        }
        refreshTimerSummaries()
        refreshStatus()
    }

    private fun refreshStatus() {
        val level = MeService.me?.ambientBrightnessLevel() ?: 4
        val value = MeService.me?.ambientBrightnessValue() ?: 255
        val faceStatus = MeService.me?.ambientFaceStatus() ?: "未开启"
        val lux = MeService.me?.ambientLightLux()?.let { "，环境光${it.toInt()}lux" } ?: ""
        statusPref.summary = "当前等级 $level，系统亮度 $value，人脸：$faceStatus$lux"
    }

    private fun refreshTimerSummaries() {
        val on = ScreenTimer.parseTime(MeSettings.getString(appContext, MeSettings.KEY_SCREEN_TIMER_ON, ""))
        timerOnPref.summary = if (on != null) ScreenTimer.formatTime(on) else "留空不启用"
        val off = ScreenTimer.parseTime(MeSettings.getString(appContext, MeSettings.KEY_SCREEN_TIMER_OFF, ""))
        timerOffPref.summary = if (off != null) ScreenTimer.formatTime(off) else "留空不启用"
    }

    @Suppress("DEPRECATION")
    private fun showTimePicker(key: String) {
        val parsed = ScreenTimer.parseTime(MeSettings.getString(appContext, key, ""))
        val now = Calendar.getInstance()
        val picker = android.app.TimePickerDialog(
            requireContext(),
            { _, hour, minute ->
                MeSettings.setString(appContext, key, ScreenTimer.storeTime(hour * 100 + minute))
                val on = ScreenTimer.parseTime(MeSettings.getString(appContext, MeSettings.KEY_SCREEN_TIMER_ON, ""))
                val off = ScreenTimer.parseTime(MeSettings.getString(appContext, MeSettings.KEY_SCREEN_TIMER_OFF, ""))
                if (on != null && off != null && on == off) {
                    MeSettings.setString(appContext, MeSettings.KEY_SCREEN_TIMER_ON, "")
                    MeSettings.setString(appContext, MeSettings.KEY_SCREEN_TIMER_OFF, "")
                    toast("定时亮屏和定时熄屏时间相同，已清空")
                }
                refreshTimerSummaries()
                ScreenTimer.sync(appContext)
            },
            parsed?.div(100) ?: now.get(Calendar.HOUR_OF_DAY),
            parsed?.rem(100) ?: now.get(Calendar.MINUTE),
            true
        )
        picker.setButton(DialogInterface.BUTTON_NEUTRAL, "清除") { _, _ ->
            MeSettings.setString(appContext, key, "")
            refreshTimerSummaries()
            ScreenTimer.sync(appContext)
        }
        picker.show()
    }

    private fun applyManualSystemBrightness(value: Int) {
        val brightness = value.coerceIn(0, 255)
        try {
            android.provider.Settings.System.putInt(
                requireContext().contentResolver,
                android.provider.Settings.System.SCREEN_BRIGHTNESS_MODE,
                android.provider.Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL
            )
            android.provider.Settings.System.putInt(
                requireContext().contentResolver,
                android.provider.Settings.System.SCREEN_BRIGHTNESS,
                brightness
            )
        } catch (_: Exception) {
        }
        fun applyWindow(window: Window) {
            val attributes = window.attributes
            attributes.screenBrightness = brightness / 255f
            window.attributes = attributes
        }
        activity?.window?.let { applyWindow(it) }
        MainActivity.me?.let { applyWindow(it.window) }
        ClockActivity.me?.let { applyWindow(it.window) }
        DeskActivity.me?.let { applyWindow(it.window) }
    }
}
