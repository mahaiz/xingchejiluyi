package com.mahaiz.dashcam

import android.os.Bundle
import android.content.Intent
import android.content.ServiceConnection
import android.content.ComponentName
import androidx.appcompat.app.AppCompatActivity
import android.Manifest
import android.content.pm.PackageManager
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {
    private lateinit var statusText: TextView
    private lateinit var startButton: Button
    private lateinit var stopButton: Button
    private lateinit var lockButton: Button
    private lateinit var playbackButton: Button
    private lateinit var settingsButton: Button
    private lateinit var lensSpinner: Spinner

    private var serviceBound = false
    private var service: DashcamService? = null

    private val prefs by lazy { DashcamPrefs(this) }

    private var pendingAutoResume = false

    private val requiredPermissions = arrayOf(
        Manifest.permission.CAMERA,
        Manifest.permission.RECORD_AUDIO,
        Manifest.permission.ACCESS_FINE_LOCATION,
        Manifest.permission.ACCESS_COARSE_LOCATION,
    )

    private val requestPermissionsLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { grantedMap ->
            val allGranted = requiredPermissions.all { grantedMap[it] == true }
            if (!allGranted) {
                Toast.makeText(this, getString(R.string.permission_required), Toast.LENGTH_LONG).show()
                return@registerForActivityResult
            }
            // 自动重试开始录制
            val lens = selectedLensId()
            startDashcam(lens)
        }

    private val requestNotificationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { _ ->
            // No-op：通知权限拒绝不影响录制继续。
        }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: android.os.IBinder?) {
            val localBinder = binder as? DashcamService.LocalBinder
            service = localBinder?.getService()
            serviceBound = true
            refreshUiFromService()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            serviceBound = false
            service = null
            refreshUiFromService()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        statusText = findViewById(R.id.statusText)
        startButton = findViewById(R.id.startButton)
        stopButton = findViewById(R.id.stopButton)
        lockButton = findViewById(R.id.lockButton)
        playbackButton = findViewById(R.id.playbackButton)
        settingsButton = findViewById(R.id.settingsButton)
        lensSpinner = findViewById(R.id.lensSpinner)

        setupLensSpinner()
        refreshUiFromService()

        // 启动时先扫描修复未闭合 MP4，再决定是否自动恢复录制。
        Thread {
            try {
                val summary = SegmentRecovery(this, prefs).scanAndRecover()
                runOnUiThread {
                    if (summary.repaired > 0 || summary.published > 0) {
                        Toast.makeText(
                            this,
                            "已恢复录像片段：修复 ${summary.repaired} / 发布 ${summary.published}",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                    maybeAutoResumeRecording()
                }
            } catch (_: Throwable) {
                runOnUiThread { maybeAutoResumeRecording() }
            }
        }.start()

        startButton.setOnClickListener {
            val lens = selectedLensId()
            val missing = requiredPermissions.filter {
                ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
            }
            if (missing.isNotEmpty()) {
                requestPermissionsLauncher.launch(missing.toTypedArray())
            } else {
                startDashcam(lens)
            }
        }

        stopButton.setOnClickListener {
            val intent = Intent(this, DashcamService::class.java).apply {
                action = DashcamService.ACTION_STOP_RECORDING
            }
            startService(intent)
        }

        lockButton.setOnClickListener {
            val intent = Intent(this, DashcamService::class.java).apply {
                action = DashcamService.ACTION_LOCK_CURRENT
            }
            startService(intent)
        }

        playbackButton.setOnClickListener {
            startActivity(Intent(this, PlaybackActivity::class.java))
        }

        settingsButton.setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
    }

    override fun onStart() {
        super.onStart()
        val intent = Intent(this, DashcamService::class.java)
        bindService(intent, serviceConnection, BIND_AUTO_CREATE)
    }

    override fun onStop() {
        super.onStop()
        if (serviceBound) {
            unbindService(serviceConnection)
            serviceBound = false
        }
    }

    private fun setupLensSpinner() {
        val lenses = listOf(LensId.MAIN, LensId.ULTRA_WIDE, LensId.TELE, LensId.FRONT)
        val adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_item,
            lenses.map { it.label }
        )
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        lensSpinner.adapter = adapter
    }

    private fun selectedLensId(): LensId {
        val idx = lensSpinner.selectedItemPosition
        val lenses = listOf(LensId.MAIN, LensId.ULTRA_WIDE, LensId.TELE, LensId.FRONT)
        return lenses.getOrNull(idx) ?: LensId.MAIN
    }

    private fun maybeAutoResumeRecording() {
        // 异常退出后自动恢复（用户主动停止不恢复）。
        pendingAutoResume = prefs.lastWasRecordingActive && prefs.lastStopReason != StopReason.USER
        if (!pendingAutoResume) return
        val missing = requiredPermissions.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) {
            startDashcam(selectedLensId())
        } else {
            requestPermissionsLauncher.launch(missing.toTypedArray())
        }
    }

    private fun startDashcam(lens: LensId) {
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                requestNotificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        val intent = Intent(this, DashcamService::class.java).apply {
            action = DashcamService.ACTION_START_RECORDING
            putExtra(DashcamService.EXTRA_LENS_ID, lens.id)
        }
        startForegroundService(intent)
    }

    private fun refreshUiFromService() {
        val recording = service?.isRecording ?: false
        statusText.text = if (recording) {
            "录像中 (${service?.currentLens?.label ?: ""})"
        } else {
            "已停止"
        }
        startButton.isEnabled = !recording
        stopButton.isEnabled = recording
        lockButton.isEnabled = recording
    }
}

