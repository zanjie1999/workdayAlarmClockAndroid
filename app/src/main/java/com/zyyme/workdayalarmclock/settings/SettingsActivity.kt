package com.zyyme.workdayalarmclock.settings

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.Toolbar
import androidx.core.net.toUri
import androidx.fragment.app.Fragment
import com.zyyme.workdayalarmclock.MeDeviceAdminReceiver
import com.zyyme.workdayalarmclock.R

/**
 * 设置页：Preference 主页 + 各子页面，菜单/权限/跳系统设置页的杂活集中在这里。
 */
class SettingsActivity : AppCompatActivity() {

    companion object {
        const val REQUEST_MEDIA_SERVER_PERMISSIONS = 102
        const val REQUEST_AMBIENT_CAMERA_PERMISSION = 103
        const val REQUEST_XIAOZHI_PERMISSIONS = 104
        const val REQUEST_XIAOZHI_CAMERA_PERMISSION = 105
        const val REQUEST_WOMIC_MIC_PERMISSION = 106
        const val REQUEST_WOMIC_BLUETOOTH_PERMISSION = 107
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)
        val toolbar = findViewById<Toolbar>(R.id.settings_toolbar)
        setSupportActionBar(toolbar)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.setDisplayShowHomeEnabled(true)
        title = "设置"
    }

    override fun onSupportNavigateUp(): Boolean {
        if (supportFragmentManager.backStackEntryCount > 0) {
            supportFragmentManager.popBackStack()
        } else {
            finish()
        }
        return true
    }

    fun setSettingsTitle(title: String) {
        supportActionBar?.title = title
    }

    fun openSubPage(fragment: Fragment) {
        supportFragmentManager.beginTransaction()
            .replace(R.id.settings_container, fragment)
            .addToBackStack(null)
            .commit()
    }

    fun hasDeviceAdminPermission(): Boolean {
        val manager = getSystemService(DEVICE_POLICY_SERVICE) as? DevicePolicyManager ?: return false
        return manager.isAdminActive(ComponentName(this, MeDeviceAdminReceiver::class.java))
    }

    fun openDeviceAdminSettings() {
        try {
            val devicePolicyManager = getSystemService(DEVICE_POLICY_SERVICE) as? DevicePolicyManager
            if (devicePolicyManager == null) {
                Toast.makeText(this, "打开设备管理员设置失败", Toast.LENGTH_LONG).show()
                return
            }
            val adminComponentName = ComponentName(this, MeDeviceAdminReceiver::class.java)
            if (devicePolicyManager.isAdminActive(adminComponentName)) {
                try {
                    startActivity(Intent("android.settings.DEVICE_ADMIN_SETTINGS"))
                    Toast.makeText(this, "熄屏权限已授权", Toast.LENGTH_LONG).show()
                } catch (e: Exception) {
                    try {
                        startActivity(Intent(Settings.ACTION_SECURITY_SETTINGS))
                        Toast.makeText(this, "请在安全设置中打开设备管理应用", Toast.LENGTH_LONG).show()
                    } catch (e: Exception) {
                        Toast.makeText(this, "打开设备管理员设置失败", Toast.LENGTH_LONG).show()
                    }
                }
                return
            }

            val intent = Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN).apply {
                putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, adminComponentName)
                putExtra(
                    DevicePolicyManager.EXTRA_ADD_EXPLANATION,
                    "远程锁屏需要这个权限"
                )
            }
            startActivity(intent)
            Toast.makeText(this, "请激活设备管理员权限\n远程锁屏需要这个权限\n卸载app需要在这里卸载", Toast.LENGTH_LONG).show()
        } catch (e: Exception) {
            Toast.makeText(this, "打开设备管理员设置失败", Toast.LENGTH_LONG).show()
        }
    }

    fun openAccessibilitySettings() {
        try {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            Toast.makeText(this, "请开启工作咩闹钟辅助功能", Toast.LENGTH_LONG).show()
            Toast.makeText(this, "如果提示“受限制的设置”，请在系统设置，“应用”中", Toast.LENGTH_LONG).show()
            Toast.makeText(this, "找到工作咩闹钟，并在右上角菜单“允许受限制的设置”", Toast.LENGTH_LONG).show()
        } catch (e: Exception) {
            try {
                startActivity(Intent(Settings.ACTION_SETTINGS))
                Toast.makeText(this, "请在系统设置中开启辅助功能", Toast.LENGTH_LONG).show()
            } catch (e: Exception) {
                Toast.makeText(this, "打开辅助功能设置失败", Toast.LENGTH_LONG).show()
            }
        }
    }

    fun requestWriteSettingsPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.System.canWrite(this)) return
        Toast.makeText(this, "请允许修改系统设置，用于调节系统亮度", Toast.LENGTH_LONG).show()
        try {
            startActivity(
                Intent(
                    Settings.ACTION_MANAGE_WRITE_SETTINGS,
                    "package:$packageName".toUri()
                )
            )
        } catch (_: Exception) {
            Toast.makeText(this, "无法打开修改系统设置页面，将使用应用内亮度", Toast.LENGTH_LONG).show()
        }
    }

    /**
     * 开发者选项没启用时，目标页在 onCreate 里直接 finish，startActivity 不抛异常，
     * 表现就是「点了没反应」。所以要先判断开关、尽量自己打开，再决定进哪个页面。
     */
    fun openDeveloperOptions() {
        if (isDevelopmentSettingsEnabled()) {
            startDevelopmentSettings()
            return
        }
        if (enableDevelopmentSettings()) {
            Toast.makeText(this, "已开启开发者选项", Toast.LENGTH_SHORT).show()
            startDevelopmentSettings()
            return
        }
        // 没有 WRITE_SECURE_SETTINGS，只能带用户去「关于手机」连点版本号
        Toast.makeText(this, "请在「版本号」上连续点击 7 次开启开发者选项", Toast.LENGTH_LONG).show()
        if (!startDeviceInfoSettings()) {
            startDevelopmentSettings()
        }
    }

    /** 开发者选项是否已启用。4.2 才开始隐藏这个入口，更低版本直接当作已启用 */
    private fun isDevelopmentSettingsEnabled(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.JELLY_BEAN_MR1) return true
        return try {
            Settings.Global.getInt(contentResolver, "development_settings_enabled", 0) == 1
        } catch (_: Exception) {
            true
        }
    }

    /** 直接写开关，有 root 或 adb 授权过 WRITE_SECURE_SETTINGS 时能成功 */
    private fun enableDevelopmentSettings(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.JELLY_BEAN_MR1) return true
        return try {
            Settings.Global.putInt(contentResolver, "development_settings_enabled", 1)
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun startDevelopmentSettings() {
        try {
            startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS))
        } catch (_: Exception) {
            try {
                startActivity(Intent(Settings.ACTION_SETTINGS))
            } catch (_: Exception) {
                Toast.makeText(this, "打开开发者选项失败", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun startDeviceInfoSettings(): Boolean = try {
        startActivity(Intent(Settings.ACTION_DEVICE_INFO_SETTINGS))
        true
    } catch (_: Exception) {
        false
    }
}
