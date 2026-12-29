package com.zyyme.workdayalarmclock.settings

import android.app.AlertDialog
import android.os.Bundle
import android.view.KeyEvent
import androidx.preference.Preference
import com.zyyme.workdayalarmclock.KeyBindings
import com.zyyme.workdayalarmclock.R

/**
 * 按键绑定子页面：每个功能一行，点行开始抓键，绑定后立即保存；
 * 已绑定的行在抓键弹窗里可以「解除绑定」（原来弹窗里的删除按钮）。
 */
class KeyBindingFragment : SettingsBaseFragment() {

    private val actionPreferences = LinkedHashMap<String, Preference>()

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        setupDataStore()
        setPreferencesFromResource(R.xml.settings_key_binding, rootKey)
        findPreference<Preference>("key_binding_intro")?.isPersistent = false

        val root = preferenceScreen ?: return
        KeyBindings.ensureLoaded(requireContext())
        KeyBindings.actions.forEach { action ->
            val pref = Preference(requireContext()).apply {
                key = "key_binding_${action.id}"
                title = action.label
                isPersistent = false
                setOnPreferenceClickListener {
                    startCapture(action)
                    true
                }
            }
            actionPreferences[action.id] = pref
            root.addPreference(pref)
        }
    }

    override fun onResume() {
        super.onResume()
        (activity as? SettingsActivity)?.setSettingsTitle("按键绑定")
        KeyBindings.ensureLoaded(requireContext())
        refreshAll()
    }

    private fun refreshAll() {
        val snapshot = KeyBindings.snapshot()
        KeyBindings.actions.forEach { action ->
            val keyCode = snapshot[action.id]
            actionPreferences[action.id]?.summary =
                if (keyCode == null) "未绑定" else KeyBindings.keyName(keyCode)
        }
    }

    private fun startCapture(action: KeyBindings.Action) {
        var captured = false
        var captureDialog: AlertDialog? = null

        fun finish(keyCode: Int) {
            if (captured) return
            captured = true
            val draft = LinkedHashMap(KeyBindings.snapshot())
            KeyBindings.bind(draft, action.id, keyCode)
            KeyBindings.save(appContext, draft)
            refreshAll()
            captureDialog?.dismiss()
        }

        val builder = AlertDialog.Builder(requireContext())
            .setTitle("绑定「${action.label}」")
            .setMessage("请按下要绑定的按键")
            .setNegativeButton("取消", null)
        if (KeyBindings.snapshot()[action.id] != null) {
            builder.setNeutralButton("解除绑定") { _, _ ->
                if (captured) return@setNeutralButton
                captured = true
                val draft = LinkedHashMap(KeyBindings.snapshot())
                draft.remove(action.id)
                KeyBindings.save(appContext, draft)
                refreshAll()
                captureDialog?.dismiss()
            }
        }
        val dialog = builder.create()
        captureDialog = dialog
        dialog.setOnShowListener { KeyBindings.beginCapture { finish(it) } }
        dialog.setOnDismissListener { KeyBindings.endCapture() }
        dialog.setOnKeyListener { _, keyCode, event ->
            if (event.action != KeyEvent.ACTION_DOWN || event.repeatCount > 0) {
                return@setOnKeyListener true
            }
            finish(keyCode)
            true
        }
        dialog.show()
    }
}
