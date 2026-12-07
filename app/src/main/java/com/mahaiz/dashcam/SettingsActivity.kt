package com.mahaiz.dashcam

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.EditText
import android.widget.Spinner
import android.widget.ArrayAdapter
import android.widget.Switch
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity

class SettingsActivity : AppCompatActivity() {
    private val prefs by lazy { DashcamPrefs(this) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)

        val autoStartSwitch: Switch = findViewById(R.id.autoStartSwitch)
        val silentSwitch: Switch = findViewById(R.id.silentSwitch)
        val folderLimitEdit: EditText = findViewById(R.id.folderLimitEdit)
        val resolutionSpinner: Spinner = findViewById(R.id.resolutionSpinner)
        val amapKeyEdit: EditText = findViewById(R.id.amapKeyEdit)
        val guideButton: Button = findViewById(R.id.guideButton)
        val saveButton: Button = findViewById(R.id.saveButton)

        autoStartSwitch.isChecked = prefs.autoStartOnPlug
        silentSwitch.isChecked = prefs.silent
        folderLimitEdit.setText(prefs.folderLimitGb.toString())

        val modes = listOf(ResolutionMode.F1080, ResolutionMode.F4K)
        val resAdapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, modes.map { it.id })
        resAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        resolutionSpinner.adapter = resAdapter
        resolutionSpinner.setSelection(modes.indexOf(prefs.resolutionMode).coerceAtLeast(0))

        amapKeyEdit.setText(prefs.amapApiKey)

        guideButton.setOnClickListener {
            showFirstGuideDialog(force = true)
        }

        saveButton.setOnClickListener {
            prefs.autoStartOnPlug = autoStartSwitch.isChecked
            prefs.silent = silentSwitch.isChecked
            prefs.folderLimitGb = folderLimitEdit.text.toString().toLongOrNull() ?: 20L
            prefs.resolutionMode = modes.getOrNull(resolutionSpinner.selectedItemPosition) ?: ResolutionMode.F1080
            prefs.amapApiKey = amapKeyEdit.text.toString().trim()
            Toast.makeText(this, "已保存", Toast.LENGTH_SHORT).show()
            showFirstGuideDialog(force = false)
        }

        showFirstGuideDialog(force = false)
    }

    private fun showFirstGuideDialog(force: Boolean) {
        if (!force && prefs.hasShownFirstGuide) return

        prefs.hasShownFirstGuide = true

        AlertDialog.Builder(this)
            .setTitle("澎湃 OS / 小米保活引导")
            .setMessage(
                """
                仅需做一次：
                1) 允许应用自启动
                2) 后台任务加锁（最近任务卡片锁定）
                3) 电池：设置为“无限制/不受限制”
                4) 通知权限：允许
                
                若未打开，可能导致息屏后录像被系统中断。
                """.trimIndent()
            )
            .setPositiveButton("打开电池无限制选项") { _, _ ->
                try {
                    startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                } catch (_: Throwable) {
                    // ignore
                }
            }
            .setNeutralButton("打开通知设置") { _, _ ->
                val intent = Intent()
                intent.action = Settings.ACTION_APP_NOTIFICATION_SETTINGS
                intent.putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
                startActivity(intent)
            }
            .setNegativeButton("稍后再说", null)
            .show()
    }
}

