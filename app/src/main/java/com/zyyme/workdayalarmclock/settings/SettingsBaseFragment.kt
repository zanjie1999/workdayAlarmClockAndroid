package com.zyyme.workdayalarmclock.settings

import android.app.AlertDialog
import android.widget.Toast
import androidx.preference.EditTextPreference
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.TwoStatePreference
import com.zyyme.workdayalarmclock.MeUpdater

/**
 * 设置子页面公共逻辑：MeSettings 数据桥、开关的“先落盘同步再改 UI”绑定方式、通用弹窗。
 */
abstract class SettingsBaseFragment : PreferenceFragmentCompat() {

    protected val appContext get() = requireContext().applicationContext

    protected fun setupDataStore() {
        preferenceManager.preferenceDataStore = MePreferenceDataStore(requireContext())
    }

    /**
     * TwoStatePreference 默认是先改 UI 再落盘，这里反过来：先由 [onChanged] 写盘并做同步，
     * 返回 true 再回写勾选状态，返回 false 则保持原样（比如等权限授权、插件没装）。
     * 监听器最终返回 false，阻止 Preference 再走一遍它自己的落盘路径。
     */
    protected fun bindTwoState(pref: TwoStatePreference, onChanged: (Boolean) -> Boolean) {
        pref.onPreferenceChangeListener = Preference.OnPreferenceChangeListener { p, newValue ->
            val checked = newValue as Boolean
            if (onChanged(checked)) {
                (p as TwoStatePreference).isChecked = checked
            }
            false
        }
    }

    protected fun toast(text: String) {
        Toast.makeText(requireContext(), text, Toast.LENGTH_SHORT).show()
    }

    /**
     * 插件没装、或者版本低于 [MeUpdater.PLUGIN_MIN_VERSION_CODE] 时弹这个：
     * 下载走 MeUpdater 那套（GitHub Release 固定 tag=voicewake），下载完自动拉起安装器；
     * 装完回来再点一次开关就能开了。
     *
     * @param forDenoise 是「AI 降噪」触发的，正文换成降噪的说法
     */
    protected fun showVoiceWakeInstallDialog(forDenoise: Boolean = false) {
        val ctx = requireContext()
        val installedVersion = MeUpdater.pluginVersionName(ctx)
        val state = if (installedVersion == null) {
            "当前未安装"
        } else {
            "当前已装 $installedVersion，需要更新"
        }
        AlertDialog.Builder(ctx)
            .setTitle(if (installedVersion == null) "需要语音唤醒插件" else "需要更新语音唤醒插件")
            .setMessage(
                (if (forDenoise) {
                    "AI降噪功能放在语音唤醒插件里（约 40MB），装完才能开启。\n\n"
                } else {
                    "语音唤醒功能放在单独的插件里（约 40MB），装完才能开启。\n\n"
                }) + state + "\n安装后请重启APP"
            )
            .setPositiveButton(if (installedVersion == null) "下载" else "更新") { _, _ ->
                Toast.makeText(ctx, "开始下载，完成后会弹出安装", Toast.LENGTH_SHORT).show()
                MeUpdater.installPlugin(ctx)
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /** 输入弹窗换成按 key 定制输入法类型的版本（数字/密码/多行唤醒词） */
    override fun onDisplayPreferenceDialog(preference: Preference) {
        if (preference is EditTextPreference) {
            val key = preference.key ?: return
            val dialog = SettingsTextInputDialog.newInstance(key)
            dialog.setTargetFragment(this, 0)
            dialog.show(parentFragmentManager, SettingsTextInputDialog::class.java.name)
            return
        }
        super.onDisplayPreferenceDialog(preference)
    }
}
