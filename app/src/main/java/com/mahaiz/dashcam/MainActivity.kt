package com.mahaiz.dashcam

import android.Manifest
import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.view.TextureView
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {
    private lateinit var statusText: TextView
    private lateinit var hintText: TextView
    private lateinit var elapsedText: TextView
    private lateinit var recordingBadge: LinearLayout
    private lateinit var previewView: TextureView
    private lateinit var recordButton: ImageButton
    private lateinit var lockButton: ImageButton
    private lateinit var lockCaption: TextView
    private lateinit var playbackButton: ImageButton
    private lateinit var settingsButton: ImageButton
    private lateinit var lensSpinner: Spinner
    private lateinit var orientationButton: TextView

    private var serviceBound = false
    private var service: DashcamService? = null
    private var preview: CameraPreviewController? = null
    private var recordingStartElapsedRealtime = 0L
    private var wasRecording = false

    private val uiHandler = Handler(Looper.getMainLooper())
    private val prefs by lazy { DashcamPrefs(this) }

    private val requiredPermissions = arrayOf(
        Manifest.permission.CAMERA,
        Manifest.permission.RECORD_AUDIO,
        Manifest.permission.ACCESS_FINE_LOCATION,
        Manifest.permission.ACCESS_COARSE_LOCATION,
    )

    private val tickElapsed = object : Runnable {
        override fun run() {
            if (service?.isRecording == true) {
                val elapsedMs = android.os.SystemClock.elapsedRealtime() - recordingStartElapsedRealtime
                elapsedText.text = formatElapsed(elapsedMs)
                uiHandler.postDelayed(this, 500L)
            }
        }
    }

    private val pollService = object : Runnable {
        override fun run() {
            refreshUiFromService()
            uiHandler.postDelayed(this, 700L)
        }
    }

    private val requestPermissionsLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { grantedMap ->
            // Preview only needs camera; recording still needs the full set.
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
                == PackageManager.PERMISSION_GRANTED
            ) {
                ensurePreview()
            }
            val allGranted = requiredPermissions.all {
                grantedMap[it] == true ||
                    ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
            }
            if (!allGranted) {
                if (pendingStartAfterPermissions) {
                    Toast.makeText(this, getString(R.string.permission_required), Toast.LENGTH_LONG).show()
                    pendingStartAfterPermissions = false
                }
                return@registerForActivityResult
            }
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
        applyOrientationMode(prefs.orientationMode)
        enableDashcamEdgeToEdge()
        setContentView(R.layout.activity_main)
        findViewById<View>(R.id.topBar).padForSystemBars(top = true)
        findViewById<View>(R.id.bottomControls).padForSystemBars(bottom = true)

        statusText = findViewById(R.id.statusText)
        hintText = findViewById(R.id.hintText)
        elapsedText = findViewById(R.id.elapsedText)
        recordingBadge = findViewById(R.id.recordingBadge)
        previewView = findViewById(R.id.previewView)
        recordButton = findViewById(R.id.recordButton)
        lockButton = findViewById(R.id.lockButton)
        lockCaption = findViewById(R.id.lockCaption)
        playbackButton = findViewById(R.id.playbackButton)
        settingsButton = findViewById(R.id.settingsButton)
        lensSpinner = findViewById(R.id.lensSpinner)
        orientationButton = findViewById(R.id.orientationButton)

        setupLensSpinner()
        refreshOrientationButton()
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

        recordButton.setOnClickListener {
            if (service?.isRecording == true) {
                stopDashcam()
            } else {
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
        }

        lockButton.setOnClickListener {
            if (service?.isRecording != true) return@setOnClickListener
            val intent = Intent(this, DashcamService::class.java).apply {
                action = DashcamService.ACTION_LOCK_CURRENT
            }
            startService(intent)
            Toast.makeText(this, getString(R.string.locked_toast), Toast.LENGTH_SHORT).show()
        }

        playbackButton.setOnClickListener {
            startActivity(Intent(this, PlaybackActivity::class.java))
        }

        settingsButton.setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }

        orientationButton.setOnClickListener {
            val next = prefs.orientationMode.next()
            prefs.orientationMode = next
            applyOrientationMode(next)
            refreshOrientationButton()
            val toastRes = when (next) {
                OrientationMode.AUTO -> R.string.orientation_toast_auto
                OrientationMode.PORTRAIT -> R.string.orientation_toast_portrait
                OrientationMode.LANDSCAPE -> R.string.orientation_toast_landscape
            }
            Toast.makeText(this, getString(toastRes), Toast.LENGTH_SHORT).show()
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
        uiHandler.post(pollService)
    }

    override fun onStop() {
        super.onStop()
        uiHandler.removeCallbacks(pollService)
        uiHandler.removeCallbacks(tickElapsed)
        // Idle preview must not hold the camera in the background; onServiceConnected restarts it.
        if (service?.isRecording != true) {
            preview?.stop()
        }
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
            R.layout.item_spinner_lens_selected,
            lenses.map { it.label }
        )
        adapter.setDropDownViewResource(R.layout.item_spinner_lens)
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

        // The recording pipeline may only open the camera after the idle preview released it.
        val previewController = preview
        if (previewController != null) {
            previewController.stop { startRecordingService(lens) }
        } else {
            startRecordingService(lens)
        }
    }

    private fun startRecordingService(lens: LensId) {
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

    private fun stopDashcam() {
        val intent = Intent(this, DashcamService::class.java).apply {
            action = DashcamService.ACTION_STOP_RECORDING
        }
        startService(intent)
        // Preview will resume after service reports not recording.
        previewView.postDelayed({ ensurePreview() }, 800)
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
        val lensLabel = service?.currentLens?.label ?: selectedLensId().label

        if (recording && !wasRecording) {
            recordingStartElapsedRealtime = android.os.SystemClock.elapsedRealtime()
            uiHandler.removeCallbacks(tickElapsed)
            uiHandler.post(tickElapsed)
        }
        if (!recording && wasRecording) {
            uiHandler.removeCallbacks(tickElapsed)
            elapsedText.text = "00:00"
            ensurePreview()
        }
        wasRecording = recording

        recordingBadge.visibility = if (recording) View.VISIBLE else View.GONE
        statusText.text = if (recording) {
            "$lensLabel"
        } else {
            getString(R.string.status_ready)
        }
        hintText.text = if (recording) {
            getString(R.string.status_recording)
        } else {
            getString(R.string.status_ready)
        }

        recordButton.isSelected = recording
        recordButton.setImageResource(
            if (recording) R.drawable.bg_record_inner_active else R.drawable.bg_record_inner_idle
        )
        recordButton.contentDescription = getString(if (recording) R.string.stop else R.string.start)

        lockButton.isEnabled = recording
        lockButton.imageTintList = ContextCompat.getColorStateList(
            this,
            if (recording) R.color.dashcam_lock else R.color.dashcam_text_muted
        )
        lockCaption.setTextColor(
            ContextCompat.getColor(
                this,
                if (recording) R.color.dashcam_text_secondary else R.color.dashcam_text_muted
            )
        )

    }

    private fun formatElapsed(elapsedMs: Long): String {
        val totalSec = (elapsedMs / 1000L).coerceAtLeast(0L)
        val min = totalSec / 60L
        val sec = totalSec % 60L
        return String.format("%02d:%02d", min, sec)
    }

    private fun applyOrientationMode(mode: OrientationMode) {
        requestedOrientation = mode.toScreenOrientation()
    }

    private fun refreshOrientationButton() {
        val mode = prefs.orientationMode
        orientationButton.text = when (mode) {
            OrientationMode.AUTO -> getString(R.string.orientation_auto)
            OrientationMode.PORTRAIT -> getString(R.string.orientation_portrait)
            OrientationMode.LANDSCAPE -> getString(R.string.orientation_landscape)
        }
    }
}
