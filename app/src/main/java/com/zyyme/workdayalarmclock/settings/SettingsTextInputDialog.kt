package com.zyyme.workdayalarmclock.settings

import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.EditText
import androidx.preference.EditTextPreferenceDialogFragmentCompat
import com.zyyme.workdayalarmclock.MeSettings

/**
 * EditTextPreference 的输入弹窗，只按 key 换输入法类型/多行显示；
 * 标题、确定取消、写入 Preference 都沿用原生行为。
 */
class SettingsTextInputDialog : EditTextPreferenceDialogFragmentCompat() {

    override fun onBindDialogView(view: View) {
        super.onBindDialogView(view)
        val editText = view.findViewById<EditText>(android.R.id.edit)
        when (preference?.key) {
            MeSettings.KEY_XIAOZHI_WAKE_KEYWORDS -> {
                editText.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
                editText.gravity = Gravity.TOP or Gravity.START
                editText.minLines = 6
                editText.isSingleLine = false
            }
            MeSettings.KEY_XIAOZHI_TOKEN ->
                editText.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            MeSettings.KEY_XIAOZHI_SILENCE_TIMEOUT,
            MeSettings.KEY_CAMERA_AUTO_WAKE_LEVEL,
            MeSettings.KEY_LIGHT_SENSOR_WAKE_LUX,
            MeSettings.KEY_LIGHT_SENSOR_CLOSE_LUX ->
                editText.inputType = InputType.TYPE_CLASS_NUMBER
            MeSettings.KEY_CAMERA_BRIGHTNESS_INTERVAL ->
                editText.inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            MeSettings.KEY_CAMERA_PASSWORD,
            MeSettings.KEY_TODO_URL,
            MeSettings.KEY_NOTIFICATION_FORWARD_URL,
            MeSettings.KEY_XIAOZHI_WS_URL ->
                editText.inputType = InputType.TYPE_CLASS_TEXT or
                        InputType.TYPE_TEXT_VARIATION_URI or
                        InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            else -> {}
        }
    }

    companion object {
        fun newInstance(key: String): SettingsTextInputDialog {
            val fragment = SettingsTextInputDialog()
            val args = Bundle()
            args.putString(ARG_KEY, key)
            fragment.arguments = args
            return fragment
        }
    }
}
