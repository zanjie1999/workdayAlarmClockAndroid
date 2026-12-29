package com.zyyme.workdayalarmclock.settings

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.core.content.ContextCompat
import androidx.preference.SwitchPreferenceCompat
import com.zyyme.workdayalarmclock.MeService
import com.zyyme.workdayalarmclock.MeSettings
import com.zyyme.workdayalarmclock.MeUpdater
import com.zyyme.workdayalarmclock.R

/**
 * WoMic麦克风子页面：总开关/蓝牙连接服务带权限申请，降噪/增益/AI降噪改完直接 syncWomicMicSetting。
 */
class WomicMicFragment : SettingsBaseFragment() {

    private lateinit var enablePref: SwitchPreferenceCompat
    private lateinit var bluetoothPref: SwitchPreferenceCompat
    private lateinit var micDenoisePref: SwitchPreferenceCompat
    private lateinit var autoGainPref: SwitchPreferenceCompat
    private lateinit var aiDenoisePref: SwitchPreferenceCompat

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        setupDataStore()
        setPreferencesFromResource(R.xml.settings_womic, rootKey)

        enablePref = findPreference(MeSettings.KEY_WOMIC_MIC)!!
        bluetoothPref = findPreference(MeSettings.KEY_WOMIC_BLUETOOTH)!!
        micDenoisePref = findPreference(MeSettings.KEY_WOMIC_MIC_DENOISE)!!
        autoGainPref = findPreference(MeSettings.KEY_WOMIC_MIC_AUTO_GAIN)!!
        aiDenoisePref = findPreference(MeSettings.KEY_WOMIC_MIC_AI_DENOISE)!!

        bindTwoState(enablePref) { checked ->
            if (checked && !hasRecordAudioPermission()) {
                requestPermissions(
                    arrayOf(Manifest.permission.RECORD_AUDIO),
                    SettingsActivity.REQUEST_WOMIC_MIC_PERMISSION
                )
                return@bindTwoState false
            }
            applyWomicMicEnabled(checked)
            true
        }

        bindTwoState(bluetoothPref) { checked ->
            if (checked && !hasBluetoothConnectPermission()) {
                requestPermissions(
                    arrayOf(Manifest.permission.BLUETOOTH_CONNECT),
                    SettingsActivity.REQUEST_WOMIC_BLUETOOTH_PERMISSION
                )
                return@bindTwoState false
            }
            applyWomicBluetoothEnabled(checked)
            true
        }

        bindTwoState(micDenoisePref) { checked ->
            MeSettings.setWomicMicDenoise(appContext, checked)
            MeService.me?.syncWomicMicSetting()
            true
        }

        bindTwoState(autoGainPref) { checked ->
            MeSettings.setWomicMicAutoGain(appContext, checked)
            MeService.me?.syncWomicMicSetting()
            true
        }

        bindTwoState(aiDenoisePref) { checked ->
            if (checked && !MeUpdater.isPluginInstalled(requireContext())) {
                showVoiceWakeInstallDialog(forDenoise = true)
                return@bindTwoState false
            }
            MeSettings.setWomicMicAiDenoise(appContext, checked)
            if (checked && micDenoisePref.isChecked) {
                MeSettings.setWomicMicDenoise(appContext, false)
                micDenoisePref.isChecked = false
            }
            MeService.me?.syncWomicMicSetting()
            true
        }
    }

    override fun onResume() {
        super.onResume()
        (activity as? SettingsActivity)?.setSettingsTitle("WoMic麦克风")
        enablePref.isChecked = MeSettings.isWomicMicEnabled(appContext)
        bluetoothPref.isChecked = MeSettings.isWomicBluetoothEnabled(appContext)
        micDenoisePref.isChecked = MeSettings.isWomicMicDenoise(appContext)
        autoGainPref.isChecked = MeSettings.isWomicMicAutoGain(appContext)
        aiDenoisePref.isChecked = MeSettings.isWomicMicAiDenoise(appContext)
    }

    private fun applyWomicMicEnabled(enabled: Boolean) {
        MeSettings.setWomicMicEnabled(appContext, enabled)
        MeService.me?.syncWomicMicSetting()
    }

    private fun applyWomicBluetoothEnabled(enabled: Boolean) {
        MeSettings.setWomicBluetoothEnabled(appContext, enabled)
        if (MeSettings.isWomicMicEnabled(appContext)) {
            MeService.me?.syncWomicMicSetting()
        }
    }

    private fun hasRecordAudioPermission(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.M ||
                ContextCompat.checkSelfPermission(requireContext(), Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED

    private fun hasBluetoothConnectPermission(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
                ContextCompat.checkSelfPermission(requireContext(), Manifest.permission.BLUETOOTH_CONNECT) ==
                PackageManager.PERMISSION_GRANTED

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        val granted = grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
        when (requestCode) {
            SettingsActivity.REQUEST_WOMIC_MIC_PERMISSION -> {
                if (granted) {
                    applyWomicMicEnabled(true)
                    enablePref.isChecked = true
                } else {
                    toast("麦克风权限未授权，WoMic麦克风无法使用")
                }
            }
            SettingsActivity.REQUEST_WOMIC_BLUETOOTH_PERMISSION -> {
                if (granted) {
                    applyWomicBluetoothEnabled(true)
                    bluetoothPref.isChecked = true
                } else {
                    toast("蓝牙权限未授权，蓝牙连接服务无法使用")
                }
            }
        }
    }
}
