package com.mahaiz.dashcam

import android.Manifest
import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.IBinder
import android.view.TextureView
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {
    private lateinit var statusText: TextView
    private lateinit var previewView: TextureView
    private lateinit var startButton: Button
    private lateinit var stopButton: Button
    private lateinit var lockButton: Button
    private lateinit var playbackButton: Button
    private lateinit var settingsButton: Button
    private lateinit var lensSpinner: Spinner

    private var serviceBound = false
    private var service: DashcamService? = null
    private var preview: CameraPreviewController? = null

    private val prefs by lazy { DashcamPrefs(this) }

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
            // Permissions ok: show preview first; only start recording if user just pressed Start.
            ensurePreview()
            if (pendingStartAfterPermissions) {
                pendingStartAfterPermissions = false
                startDashcam(selectedLensId())
            }
        }

    private val requestNotificationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            // Denial must NOT crash. Recording can continue; notification may be limited on Android 13+.
            if (!granted) {
                Toast.makeText(this, "未授予通知权限：录像仍可继续，但状态栏可能无常驻通知", Toast.LENGTH_LONG).show()
            }
        }

    private var pendingStartAfterPermissions = false

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val localBinder = binder as? DashcamService.LocalBinder
            service = localBinder?.getService()
            serviceBound = true
            refreshUiFromService()
            if (service?.isRecording == true) {
                preview?.stop()
            } else {
                ensurePreview()
            }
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
        previewView = findViewById(R.id.previewView)
        startButton = findViewById(R.id.startButton)
        stopButton = findViewById(R.id.stopButton)
        lockButton = findViewById(R.id.lockButton)
        playbackButton = findViewById(R.id.playbackButton)
        settingsButton = findViewById(R.id.settingsButton)
        lensSpinner = findViewById(R.id.lensSpinner)

        setupLensSpinner()
        refreshUiFromService()
        preview = CameraPreviewController(this, previewView)

        // Safe recovery: never crash the UI; only toast when a real clip was published.
        Thread {
            try {
                val summary = SegmentRecovery(this, prefs).scanAndRecover()
                runOnUiThread {
                    if (summary.published > 0) {
                        Toast.makeText(
                            this,
                            "已恢复录像片段：修复 ${summary.repaired} / 发布 ${summary.published}",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                    // Auto-resume only when a prior session actually started recording.
                    maybeAutoResumeRecording()
                }
            } catch (t: Throwable) {
                android.util.Log.w("MainActivity", "recovery failed: ${t.message}", t)
                runOnUiThread { maybeAutoResumeRecording() }
            }
        }.start()

        startButton.setOnClickListener {
            val missing = requiredPermissions.filter {
                ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
            }
            if (missing.isNotEmpty()) {
                pendingStartAfterPermissions = true
                requestPermissionsLauncher.launch(missing.toTypedArray())
            } else {
                startDashcam(selectedLensId())
            }
        }

        stopButton.setOnClickListener {
            val intent = Intent(this, DashcamService::class.java).apply {
                action = DashcamService.ACTION_STOP_RECORDING
            }
            startService(intent)
            // Preview will resume after service reports not recording.
            previewView.postDelayed({ ensurePreview() }, 800)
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

        // First-run: request camera/mic/location so idle preview can start.
        // Do NOT auto-start recording — that caused the 1.0.1 force-close after mic grant.
        val missing = requiredPermissions.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            pendingStartAfterPermissions = false
            requestPermissionsLauncher.launch(missing.toTypedArray())
        } else {
            ensurePreview()
        }
    }

    override fun onStart() {
        super.onStart()
        // Bind without auto-creating a recording session. Service may already be running.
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

    override fun onDestroy() {
        preview?.release()
        preview = null
        super.onDestroy()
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
        lensSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: android.view.View?, position: Int, id: Long) {
                val lens = lenses.getOrNull(position) ?: LensId.MAIN
                preview?.setLens(lens)
                if (service?.isRecording == true) {
                    val intent = Intent(this@MainActivity, DashcamService::class.java).apply {
                        action = DashcamService.ACTION_SWITCH_LENS
                        putExtra(DashcamService.EXTRA_LENS_ID, lens.id)
                    }
                    startService(intent)
                }
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
    }

    private fun selectedLensId(): LensId {
        val idx = lensSpinner.selectedItemPosition
        val lenses = listOf(LensId.MAIN, LensId.ULTRA_WIDE, LensId.TELE, LensId.FRONT)
        return lenses.getOrNull(idx) ?: LensId.MAIN
    }

    private fun maybeAutoResumeRecording() {
        // Only resume if a previous session had actually started encoding.
        if (!prefs.lastWasRecordingActive) return
        if (prefs.lastStopReason == StopReason.USER) return
        val missing = requiredPermissions.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            // Don't request permissions automatically for resume — wait for user tap.
            Toast.makeText(this, "上次录像异常中断，授权后可点「开始」继续", Toast.LENGTH_LONG).show()
            return
        }
        startDashcam(selectedLensId())
    }

    private fun startDashcam(lens: LensId) {
        // Stop idle preview so the recording pipeline can open the camera.
        preview?.stop()

        // Ask for notifications, but never block or crash if denied.
        if (android.os.Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            try {
                requestNotificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            } catch (t: Throwable) {
                android.util.Log.w("MainActivity", "notification permission request failed: ${t.message}")
            }
        }

        val intent = Intent(this, DashcamService::class.java).apply {
            action = DashcamService.ACTION_START_RECORDING
            putExtra(DashcamService.EXTRA_LENS_ID, lens.id)
        }
        try {
            startForegroundService(intent)
        } catch (t: Throwable) {
            android.util.Log.e("MainActivity", "startForegroundService failed: ${t.message}", t)
            Toast.makeText(this, "无法启动录像服务：${t.message}", Toast.LENGTH_LONG).show()
            prefs.lastWasRecordingActive = false
            ensurePreview()
        }
    }

    private fun ensurePreview() {
        if (service?.isRecording == true) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
            != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        preview?.setLens(selectedLensId())
        preview?.start()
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
        if (!recording) {
            ensurePreview()
        }
    }
}
