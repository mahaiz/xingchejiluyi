package com.mahaiz.dashcam

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlin.concurrent.thread

/**
 * V1 目标：息屏保活录制、前台服务常驻、支持 UI 控制（开始/停止/锁定/镜头切换）。
 */
class DashcamService : Service() {
    private val binder = LocalBinder()

    private lateinit var prefs: DashcamPrefs
    private var recorder: DashcamRecorder? = null

    private var powerReceiver: BroadcastReceiver? = null
    private var batteryReceiver: BroadcastReceiver? = null

    @Volatile
    private var isRecordingInternal: Boolean = false

    @Volatile
    private var currentLensInternal: LensId = LensId.MAIN

    @Volatile
    private var currentResolutionInternal: ResolutionMode = ResolutionMode.F1080

    private val mainHandler = Handler(Looper.getMainLooper())

    val isRecording: Boolean
        get() = isRecordingInternal

    val currentLens: LensId
        get() = currentLensInternal

    override fun onBind(intent: Intent?): IBinder = binder

    inner class LocalBinder : Binder() {
        fun getService(): DashcamService = this@DashcamService
    }

    override fun onCreate() {
        super.onCreate()
        prefs = DashcamPrefs(this)
        ensureNotificationChannel()
        registerPowerAndBatteryReceivers()
        // Recover incomplete segments as early as possible.
        thread(name = "dashcam-recovery") {
            try {
                val summary = SegmentRecovery(this, prefs).scanAndRecover()
                Log.i(TAG, "startup recovery: $summary")
            } catch (t: Throwable) {
                Log.w(TAG, "startup recovery failed: ${t.message}", t)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Critical: a null intent (START_STICKY restart after kill) must NOT auto-start recording.
        // That previously caused relaunch crash loops on HyperOS.
        val action = intent?.action
        if (action == null) {
            Log.i(TAG, "onStartCommand with null intent; staying idle")
            return if (isRecordingInternal) START_STICKY else START_NOT_STICKY
        }
        when (action) {
            ACTION_START_RECORDING -> startRecordingFromIntent(intent)
            ACTION_STOP_RECORDING -> stopRecording()
            ACTION_LOCK_CURRENT -> recorder?.lockNow()
            ACTION_SWITCH_LENS -> {
                val id = intent.getStringExtra(EXTRA_LENS_ID)
                val lensId = id?.let { LensId.values().firstOrNull { v -> v.id == it } } ?: LensId.MAIN
                switchLens(lensId)
            }
            ACTION_RECOVER_SEGMENTS -> {
                thread(name = "dashcam-recovery-manual") {
                    try {
                        SegmentRecovery(this, prefs).scanAndRecover()
                    } catch (t: Throwable) {
                        Log.w(TAG, "manual recovery failed: ${t.message}", t)
                    }
                }
            }
        }
        return if (isRecordingInternal) START_STICKY else START_NOT_STICKY
    }

    private fun startRecordingFromIntent(intent: Intent?) {
        if (isRecordingInternal) return
        val lensId = intent?.getStringExtra(EXTRA_LENS_ID)?.let { id -> LensId.values().firstOrNull { it.id == id } }
            ?: LensId.MAIN
        currentLensInternal = lensId
        currentResolutionInternal = prefs.resolutionMode

        // Enter foreground ASAP for Android 14+/16 FGS rules, but do not claim
        // lastWasRecordingActive until MediaRecorder.start() succeeds.
        isRecordingInternal = true
        try {
            startForegroundWithState()
        } catch (t: Throwable) {
            Log.e(TAG, "startForeground failed: ${t.message}", t)
            isRecordingInternal = false
            prefs.lastWasRecordingActive = false
            mainHandler.post {
                Toast.makeText(this, "无法进入前台服务：${t.message}", Toast.LENGTH_LONG).show()
            }
            stopSelf()
            return
        }

        try {
            recorder = DashcamRecorder(
                context = this,
                prefs = prefs,
                initialLens = lensId,
                resolutionMode = prefs.resolutionMode,
                onStateChanged = {
                    isRecordingInternal = it.isRecording
                    currentLensInternal = it.lens
                    currentResolutionInternal = it.resolution
                    try {
                        startForegroundWithState()
                    } catch (t: Throwable) {
                        Log.w(TAG, "update foreground failed: ${t.message}")
                    }
                    if (!it.isRecording) {
                        // Allow process to settle; UI will restart idle preview.
                        stopSelf()
                    }
                },
                onUserNotice = { msg ->
                    mainHandler.post {
                        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                        try {
                            startForegroundWithState(extraText = msg)
                        } catch (_: Throwable) {
                        }
                    }
                }
            )
            recorder?.start()
        } catch (t: Throwable) {
            Log.e(TAG, "recorder start failed: ${t.message}", t)
            isRecordingInternal = false
            prefs.lastWasRecordingActive = false
            prefs.lastStopReason = StopReason.SYSTEM_ERROR
            mainHandler.post {
                Toast.makeText(this, "录像启动失败：${t.message}", Toast.LENGTH_LONG).show()
            }
            try {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } catch (_: Throwable) {
            }
            stopSelf()
        }
    }

    private fun switchLens(lens: LensId) {
        currentLensInternal = lens
        recorder?.switchLens(lens)
        startForegroundWithState()
    }

    private fun stopRecording() {
        recorder?.requestStop(byUser = true, reason = StopReason.USER)
    }

    private fun ensureNotificationChannel() {
        val mgr = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            NOTIF_CHANNEL,
            "行车记录仪",
            NotificationManager.IMPORTANCE_LOW
        )
        mgr.createNotificationChannel(channel)
    }

    private fun startForegroundWithState(extraText: String? = null) {
        val mainIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val mainPending = PendingIntent.getActivity(
            this,
            1,
            mainIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_IMMUTABLE else 0)
        )

        val text = when {
            extraText != null -> extraText
            isRecordingInternal -> "录像中 (${currentLensInternal.label} / ${currentResolutionInternal.id})"
            else -> when (prefs.lastStopReason) {
                StopReason.FOLDER_FULL -> "空间不足，已停止录像"
                StopReason.LOW_BATTERY -> "电量过低，已停止录像"
                StopReason.OVERHEAT -> "过热保护，已停止/降档"
                else -> "已停止"
            }
        }

        val notif: Notification = NotificationCompat.Builder(this, NOTIF_CHANNEL)
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setContentTitle("行车记录仪")
            .setContentText(text)
            .setContentIntent(mainPending)
            .setOngoing(isRecordingInternal)
            .build()

        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(
                NOTIF_ID,
                notif,
                android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA or
                    android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION or
                    android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            )
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    override fun onDestroy() {
        recorder?.requestStop(byUser = false, reason = StopReason.SYSTEM_ERROR)
        recorder = null
        unregisterReceiversAndListeners()
        super.onDestroy()
    }

    override fun onLowMemory() {
        super.onLowMemory()
        recorder?.onLowMemory()
    }

    private fun registerPowerAndBatteryReceivers() {
        if (powerReceiver == null) {
            powerReceiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) {
                    if (intent?.action != Intent.ACTION_POWER_CONNECTED) return
                    if (!prefs.autoStartOnPlug) return
                    if (isRecordingInternal) return

                    val cameraOk = ContextCompat.checkSelfPermission(
                        this@DashcamService,
                        android.Manifest.permission.CAMERA
                    ) == android.content.pm.PackageManager.PERMISSION_GRANTED
                    val audioOk = ContextCompat.checkSelfPermission(
                        this@DashcamService,
                        android.Manifest.permission.RECORD_AUDIO
                    ) == android.content.pm.PackageManager.PERMISSION_GRANTED
                    if (!cameraOk || !audioOk) return

                    val startIntent = Intent(this@DashcamService, DashcamService::class.java).apply {
                        action = ACTION_START_RECORDING
                        putExtra(EXTRA_LENS_ID, LensId.MAIN.id)
                    }
                    startRecordingFromIntent(startIntent)
                }
            }
            registerReceiver(powerReceiver, IntentFilter(Intent.ACTION_POWER_CONNECTED))
        }

        if (batteryReceiver == null) {
            batteryReceiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) {
                    if (intent?.action != Intent.ACTION_BATTERY_CHANGED) return
                    val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                    val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
                    if (level < 0 || scale <= 0) return
                    val pct = (level * 100) / scale

                    val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
                    val isCharging =
                        status == BatteryManager.BATTERY_STATUS_CHARGING ||
                            status == BatteryManager.BATTERY_STATUS_FULL

                    if (!isCharging && pct < 15 && isRecordingInternal) {
                        prefs.lastStopReason = StopReason.LOW_BATTERY
                        recorder?.requestStop(byUser = false, reason = StopReason.LOW_BATTERY)
                    }

                    // Overheat approx via battery temp (0.1°C). Prefer downgrade then pause.
                    val tempTenthsC = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1)
                    if (tempTenthsC > 480 && isRecordingInternal) {
                        Log.w(TAG, "thermal warning batteryTemp=${tempTenthsC / 10.0}C")
                        recorder?.handleOverheat()
                    }
                }
            }
            registerReceiver(batteryReceiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }
    }

    private fun unregisterReceiversAndListeners() {
        try {
            powerReceiver?.let { unregisterReceiver(it) }
        } catch (_: Throwable) {
        }
        powerReceiver = null
        try {
            batteryReceiver?.let { unregisterReceiver(it) }
        } catch (_: Throwable) {
        }
        batteryReceiver = null
    }

    companion object {
        private const val TAG = "DashcamService"
        private const val NOTIF_CHANNEL = "dashcam_recording"
        private const val NOTIF_ID = 1001

        const val ACTION_START_RECORDING = "com.mahaiz.dashcam.action.START_RECORDING"
        const val ACTION_STOP_RECORDING = "com.mahaiz.dashcam.action.STOP_RECORDING"
        const val ACTION_LOCK_CURRENT = "com.mahaiz.dashcam.action.LOCK_CURRENT"
        const val ACTION_SWITCH_LENS = "com.mahaiz.dashcam.action.SWITCH_LENS"
        const val ACTION_RECOVER_SEGMENTS = "com.mahaiz.dashcam.action.RECOVER_SEGMENTS"

        const val EXTRA_LENS_ID = "lens_id"
    }
}
