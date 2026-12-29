package com.zyyme.workdayalarmclock.settings

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import androidx.preference.EditTextPreference
import androidx.preference.Preference
import androidx.preference.SeekBarPreference
import androidx.preference.SwitchPreferenceCompat
import com.zyyme.workdayalarmclock.MeService
import com.zyyme.workdayalarmclock.MeSettings
import com.zyyme.workdayalarmclock.MeUpdater
import com.zyyme.workdayalarmclock.R
import com.zyyme.workdayalarmclock.wake.WakeWordDefaults
import com.zyyme.workdayalarmclock.xiaozhi.XiaozhiAssistant
import com.zyyme.workdayalarmclock.xiaozhi.XiaozhiDeviceInfo

/**
 * 小智AI子页面：原来的一整个大弹窗。
 * 每项改动立刻落盘并走原来的 reloadConfig/syncXiaozhiSetting 同步；
 * 总开关和「允许拍照」保留权限申请流程，语音唤醒/AI降噪保留插件检查。
 */
class XiaozhiFragment : SettingsBaseFragment() {

    private lateinit var enablePref: SwitchPreferenceCompat
    private lateinit var activationPref: Preference
    private lateinit var deviceMacPref: EditTextPreference
    private lateinit var silencePref: EditTextPreference
    private lateinit var autoContinuePref: SwitchPreferenceCompat
    private lateinit var smartTogglePref: SwitchPreferenceCompat
    private lateinit var pauseMediaPref: SwitchPreferenceCompat
    private lateinit var micDenoisePref: SwitchPreferenceCompat
    private lateinit var autoGainPref: SwitchPreferenceCompat
    private lateinit var talkInterruptPref: SwitchPreferenceCompat
    private lateinit var allowPhotoPref: SwitchPreferenceCompat
    private lateinit var voiceWakePref: SwitchPreferenceCompat
    private lateinit var wakeDenoisePref: SwitchPreferenceCompat
    private lateinit var wakeKeywordsPref: EditTextPreference
    private lateinit var wakeSensitivityPref: SeekBarPreference
    private lateinit var aiDenoisePref: SwitchPreferenceCompat
    private lateinit var wsUrlPref: EditTextPreference
    private lateinit var tokenPref: EditTextPreference

    private val handler = Handler(Looper.getMainLooper())
    private val activationRefresher = object : Runnable {
        override fun run() {
            refreshActivationSummary()
            handler.postDelayed(this, ACTIVATION_REFRESH_INTERVAL_MS)
        }
    }

    companion object {
        private const val ACTIVATION_REFRESH_INTERVAL_MS = 800L
    }

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        setupDataStore()
        setPreferencesFromResource(R.xml.settings_xiaozhi, rootKey)

        enablePref = findPreference(MeSettings.KEY_XIAOZHI)!!
        activationPref = findPreference("xiaozhi_activation")!!
        activationPref.isPersistent = false
        deviceMacPref = findPreference(MeSettings.KEY_XIAOZHI_DEVICE_MAC)!!
        silencePref = findPreference(MeSettings.KEY_XIAOZHI_SILENCE_TIMEOUT)!!
        autoContinuePref = findPreference(MeSettings.KEY_XIAOZHI_AUTO_CONTINUE)!!
        smartTogglePref = findPreference(MeSettings.KEY_XIAOZHI_SMART_TOGGLE)!!
        pauseMediaPref = findPreference(MeSettings.KEY_XIAOZHI_PAUSE_MEDIA)!!
        micDenoisePref = findPreference(MeSettings.KEY_XIAOZHI_MIC_DENOISE)!!
        autoGainPref = findPreference(MeSettings.KEY_XIAOZHI_AUTO_GAIN)!!
        talkInterruptPref = findPreference(MeSettings.KEY_XIAOZHI_TALK_INTERRUPT)!!
        allowPhotoPref = findPreference(MeSettings.KEY_XIAOZHI_ALLOW_PHOTO)!!
        voiceWakePref = findPreference(MeSettings.KEY_XIAOZHI_VOICEWAKE)!!
        wakeDenoisePref = findPreference(MeSettings.KEY_XIAOZHI_WAKE_DENOISE)!!
        wakeKeywordsPref = findPreference(MeSettings.KEY_XIAOZHI_WAKE_KEYWORDS)!!
        wakeSensitivityPref = findPreference("xiaozhi_wake_sensitivity")!!
        aiDenoisePref = findPreference(MeSettings.KEY_XIAOZHI_AI_DENOISE)!!
        wsUrlPref = findPreference(MeSettings.KEY_XIAOZHI_WS_URL)!!
        tokenPref = findPreference(MeSettings.KEY_XIAOZHI_TOKEN)!!

        // 总开关：没有麦克风权限时先申请，授权回来再打开
        bindTwoState(enablePref) { checked ->
            if (checked && !hasRecordAudioPermission()) {
                requestPermissions(
                    arrayOf(Manifest.permission.RECORD_AUDIO),
                    SettingsActivity.REQUEST_XIAOZHI_PERMISSIONS
                )
                return@bindTwoState false
            }
            applyXiaozhiEnabled(checked)
            true
        }

        activationPref.setOnPreferenceClickListener {
            XiaozhiAssistant.requestActivation()
            refreshActivationSummary()
            true
        }

        findPreference<Preference>("xiaozhi_random_mac")!!.apply {
            isPersistent = false
            setOnPreferenceClickListener {
                val newMac = XiaozhiDeviceInfo.newMac()
                MeSettings.setXiaozhiDeviceMac(appContext, newMac)
                deviceMacPref.text = newMac
                deviceMacPref.summary = newMac
                toast("已生成新设备ID，需要到 xiaozhi.me 重新绑定")
                applyXiaozhiConfigChanged()
                true
            }
        }

        deviceMacPref.setOnPreferenceChangeListener { _, newValue ->
            val normalized = XiaozhiDeviceInfo.normalizeMac(newValue as String)
            MeSettings.setXiaozhiDeviceMac(appContext, normalized)
            deviceMacPref.text = normalized
            deviceMacPref.summary = normalized
            applyXiaozhiConfigChanged()
            false
        }

        silencePref.setOnPreferenceChangeListener { _, newValue ->
            val seconds = (newValue as String).trim().toIntOrNull()
                ?: MeSettings.DEFAULT_XIAOZHI_SILENCE_TIMEOUT
            MeSettings.setXiaozhiSilenceTimeout(appContext, seconds)
            val saved = MeSettings.getXiaozhiSilenceTimeout(appContext)
            silencePref.text = saved.toString()
            silencePref.summary = "$saved 秒"
            applyXiaozhiConfigChanged()
            false
        }

        bindTwoState(autoContinuePref) { checked ->
            MeSettings.setXiaozhiAutoContinue(appContext, checked)
            applyXiaozhiConfigChanged()
            true
        }
        bindTwoState(smartTogglePref) { checked ->
            MeSettings.setXiaozhiSmartToggle(appContext, checked)
            applyXiaozhiConfigChanged()
            true
        }
        bindTwoState(pauseMediaPref) { checked ->
            MeSettings.setXiaozhiPauseMedia(appContext, checked)
            applyXiaozhiConfigChanged()
            true
        }
        bindTwoState(micDenoisePref) { checked ->
            MeSettings.setXiaozhiMicDenoise(appContext, checked)
            applyXiaozhiConfigChanged()
            true
        }
        bindTwoState(autoGainPref) { checked ->
            MeSettings.setXiaozhiAutoGain(appContext, checked)
            applyXiaozhiConfigChanged()
            true
        }
        bindTwoState(talkInterruptPref) { checked ->
            MeSettings.setXiaozhiTalkInterrupt(appContext, checked)
            if (checked && !micDenoisePref.isChecked) {
                // 说话打断依赖降噪的回声消除
                MeSettings.setXiaozhiMicDenoise(appContext, true)
                micDenoisePref.isChecked = true
            }
            applyXiaozhiConfigChanged()
            true
        }

        findPreference<Preference>("accessibility_entry")?.setOnPreferenceClickListener {
            (activity as? SettingsActivity)?.openAccessibilitySettings()
            true
        }

        // 允许拍照：需要摄像头权限
        bindTwoState(allowPhotoPref) { checked ->
            if (checked && !hasCameraPermission()) {
                requestPermissions(
                    arrayOf(Manifest.permission.CAMERA),
                    SettingsActivity.REQUEST_XIAOZHI_CAMERA_PERMISSION
                )
                return@bindTwoState false
            }
            MeSettings.setXiaozhiAllowPhoto(appContext, checked)
            applyXiaozhiConfigChanged()
            true
        }

        // 语音唤醒：需要额外装一个插件 APK，没装就弹下载引导
        bindTwoState(voiceWakePref) { checked ->
            if (checked && !MeUpdater.isPluginInstalled(requireContext())) {
                showVoiceWakeInstallDialog()
                return@bindTwoState false
            }
            MeSettings.setXiaozhiVoiceWake(appContext, checked)
            updateWakeVisibility(checked)
            applyXiaozhiConfigChanged()
            true
        }
        bindTwoState(wakeDenoisePref) { checked ->
            MeSettings.setXiaozhiWakeDenoise(appContext, checked)
            applyXiaozhiConfigChanged()
            true
        }

        wakeKeywordsPref.setOnPreferenceChangeListener { _, newValue ->
            val text = newValue as String
            MeSettings.setXiaozhiWakeKeywords(appContext, text)
            wakeKeywordsPref.text = text
            applyXiaozhiConfigChanged()
            false
        }

        // 灵敏度滑条：页面显示 0~100，落盘仍是原来的阈值（越小越灵敏）
        wakeSensitivityPref.isPersistent = false
        wakeSensitivityPref.value = WakeWordDefaults.sensitivityOfThreshold(
            MeSettings.getXiaozhiWakeThreshold(appContext)
        )
        updateWakeSensitivitySummary(wakeSensitivityPref.value)
        wakeSensitivityPref.setOnPreferenceChangeListener { _, newValue ->
            val sensitivity = newValue as Int
            MeSettings.setXiaozhiWakeThreshold(
                appContext,
                WakeWordDefaults.thresholdOfSensitivity(sensitivity)
            )
            updateWakeSensitivitySummary(sensitivity)
            applyXiaozhiConfigChanged()
            true
        }

        // AI 降噪：模型和 so 都在唤醒插件里，没装或者版本太旧就弹下载引导
        bindTwoState(aiDenoisePref) { checked ->
            if (checked && !MeUpdater.isPluginInstalled(requireContext())) {
                showVoiceWakeInstallDialog(forDenoise = true)
                return@bindTwoState false
            }
            MeSettings.setXiaozhiAiDenoise(appContext, checked)
            if (checked) {
                // AI 降噪开了就关掉两个系统降噪开关，别叠一起
                if (micDenoisePref.isChecked) {
                    MeSettings.setXiaozhiMicDenoise(appContext, false)
                    micDenoisePref.isChecked = false
                }
                if (wakeDenoisePref.isChecked) {
                    MeSettings.setXiaozhiWakeDenoise(appContext, false)
                    wakeDenoisePref.isChecked = false
                }
            }
            applyXiaozhiConfigChanged()
            true
        }

        wsUrlPref.setOnPreferenceChangeListener { _, newValue ->
            MeSettings.setXiaozhiWsUrl(appContext, newValue as String)
            val saved = MeSettings.getXiaozhiWsUrl(appContext)
            wsUrlPref.text = saved
            wsUrlPref.summary = saved
            applyXiaozhiConfigChanged()
            false
        }

        tokenPref.setOnPreferenceChangeListener { _, newValue ->
            MeSettings.setXiaozhiToken(appContext, newValue as String)
            val saved = MeSettings.getXiaozhiToken(appContext)
            tokenPref.text = saved
            tokenPref.summary = if (saved.isEmpty()) {
                "未设置（走官方激活）"
            } else {
                "已设置（直接连，不再走官方激活）"
            }
            applyXiaozhiConfigChanged()
            false
        }

        updateWakeVisibility(MeSettings.isXiaozhiVoiceWake(appContext))
    }

    override fun onResume() {
        super.onResume()
        (activity as? SettingsActivity)?.setSettingsTitle("小智AI")
        refreshSummaries()
        updateWakeVisibility(voiceWakePref.isChecked)
        handler.removeCallbacks(activationRefresher)
        handler.postDelayed(activationRefresher, ACTIVATION_REFRESH_INTERVAL_MS)
    }

    override fun onPause() {
        handler.removeCallbacks(activationRefresher)
        super.onPause()
    }

    private fun refreshSummaries() {
        val mac = XiaozhiDeviceInfo.deviceMac(appContext)
        deviceMacPref.summary = mac
        silencePref.summary = "${MeSettings.getXiaozhiSilenceTimeout(appContext)} 秒"
        wsUrlPref.summary = MeSettings.getXiaozhiWsUrl(appContext)
        tokenPref.summary = if (MeSettings.getXiaozhiToken(appContext).isEmpty()) {
            "未设置（走官方激活）"
        } else {
            "已设置（直接连，不再走官方激活）"
        }
        updateWakeSensitivitySummary(wakeSensitivityPref.value)
        refreshActivationSummary()
    }

    private fun refreshActivationSummary() {
        activationPref.summary = XiaozhiAssistant.activationLabel
    }

    private fun updateWakeSensitivitySummary(sensitivity: Int) {
        val threshold = WakeWordDefaults.thresholdOfSensitivity(sensitivity)
        wakeSensitivityPref.summary = String.format(
            "灵敏度 %d（阈值 %.2f，越大越灵敏）", sensitivity, threshold
        )
    }

    private fun updateWakeVisibility(enabled: Boolean) {
        wakeDenoisePref.isVisible = enabled
        wakeKeywordsPref.isVisible = enabled
        wakeSensitivityPref.isVisible = enabled
    }

    /** 总开关：关掉时顺手结束正在进行的会话 */
    private fun applyXiaozhiEnabled(enabled: Boolean) {
        MeSettings.setEnabled(appContext, MeSettings.KEY_XIAOZHI, enabled)
        if (!enabled) XiaozhiAssistant.stop("设置里关闭")
        applyXiaozhiConfigChanged()
    }

    private fun applyXiaozhiConfigChanged() {
        MeService.me?.syncXiaozhiSetting()
        XiaozhiAssistant.reloadConfig()
    }

    private fun hasRecordAudioPermission(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.M ||
                ContextCompat.checkSelfPermission(requireContext(), Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED

    private fun hasCameraPermission(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.M ||
                ContextCompat.checkSelfPermission(requireContext(), Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        val granted = grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
        when (requestCode) {
            SettingsActivity.REQUEST_XIAOZHI_PERMISSIONS -> {
                if (granted) {
                    applyXiaozhiEnabled(true)
                    enablePref.isChecked = true
                } else {
                    toast("麦克风权限未授权，小智无法使用")
                }
            }
            SettingsActivity.REQUEST_XIAOZHI_CAMERA_PERMISSION -> {
                if (granted) {
                    MeSettings.setXiaozhiAllowPhoto(appContext, true)
                    allowPhotoPref.isChecked = true
                    applyXiaozhiConfigChanged()
                } else {
                    toast("摄像头权限未授权，无法拍照")
                }
            }
        }
    }
}
