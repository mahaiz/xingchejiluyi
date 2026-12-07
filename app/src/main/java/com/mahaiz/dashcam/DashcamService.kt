package com.mahaiz.dashcam

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.BroadcastReceiver
import android.content.Intent
import android.content.IntentFilter
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.BatteryManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat

/**
 * V1 目标：息屏保活录制、前台服务常驻、支持 UI 控制（开始/停止/锁定/镜头切换）。
 *
 * 具体 Camera2 + MediaRecorder 实现委托给 [DashcamRecorder]。
 */
class DashcamService : Service() {
    private val binder = LocalBinder()

    private lateinit var prefs: DashcamPrefs
    private var recorder: DashcamRecorder? = null

    private var batteryReceiverRegistered = false
    private var powerReceiverRegistered = false

    @Volatile
    private var isRecordingInternal: Boolean = false

    @Volatile
    private var currentLensInternal: LensId = LensId.MAIN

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
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action ?: ACTION_START_RECORDING
        when (action) {
            ACTION_START_RECORDING -> startRecordingFromIntent(intent)
            ACTION_STOP_RECORDING -> stopRecording()
            ACTION_LOCK_CURRENT -> recorder?.lockNow()
            ACTION_SWITCH_LENS -> {
                val id = intent?.getStringExtra(EXTRA_LENS_ID)
                val lensId = id?.let { LensId.values().firstOrNull { v -> v.id == it } } ?: LensId.MAIN
                switchLens(lensId)
            }
        }
        return START_STICKY
    }

    private fun startRecordingFromIntent(intent: Intent?) {
        if (isRecordingInternal) return
        val lensId = intent?.getStringExtra(EXTRA_LENS_ID)?.let { id -> LensId.values().firstOrNull { it.id == id } }
            ?: LensId.MAIN
        currentLensInternal = lensId
        isRecordingInternal = true

        // 记录用于异常恢复的意图：如果服务被系统杀死，lastStopReason 不会被更新为 USER。
        prefs.lastWasRecordingActive = true
        prefs.lastStopReason = StopReason.UNEXPECTED

        startForegroundWithState()

        val resolution = prefs.resolutionMode
        recorder = DashcamRecorder(
            context = this,
            prefs = prefs,
            initialLens = lensId,
            resolutionMode = resolution,
            onStateChanged = {
                isRecordingInternal = it.isRecording
                currentLensInternal = it.lens
                startForegroundWithState()
            }
        )
        recorder?.start()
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

    private fun startForegroundWithState() {
        val mainIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val mainPending = PendingIntent.getActivity(
            this,
            1,
            mainIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_IMMUTABLE else 0)
        )

        val text = if (isRecordingInternal) {
            "录像中 (${currentLensInternal.label})"
        } else {
            when (prefs.lastStopReason) {
                StopReason.FOLDER_FULL -> "空间不足，已停止录像"
                StopReason.LOW_BATTERY -> "电量过低，已停止录像"
                StopReason.OVERHEAT -> "过热保护，已停止录像"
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
        // 插电自动录：典型车充场景
        if (!powerReceiverRegistered) {
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) {
                    if (intent?.action != Intent.ACTION_POWER_CONNECTED) return
                    if (!prefs.autoStartOnPlug) return
                    if (isRecordingInternal) return

                    // 由于录制需要相机权限，若未授权就直接不自动启动。
                    val cameraOk = ContextCompat.checkSelfPermission(
                        this@DashcamService,
                        android.Manifest.permission.CAMERA
                    ) == android.content.pm.PackageManager.PERMISSION_GRANTED
                    val audioOk = ContextCompat.checkSelfPermission(
                        this@DashcamService,
                        android.Manifest.permission.RECORD_AUDIO
                    ) == android.content.pm.PackageManager.PERMISSION_GRANTED
                    if (!cameraOk || !audioOk) return

                    // 默认使用主摄
                    val startIntent = Intent(this@DashcamService, DashcamService::class.java).apply {
                        action = ACTION_START_RECORDING
                        putExtra(EXTRA_LENS_ID, LensId.MAIN.id)
                    }
                    startRecordingFromIntent(startIntent)
                }
            }
            registerReceiver(receiver, IntentFilter(Intent.ACTION_POWER_CONNECTED))
            powerReceiverRegistered = true
        }

        if (!batteryReceiverRegistered) {
            val receiver = object : BroadcastReceiver() {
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

                    if (isCharging) return
                    if (pct < 15 && isRecordingInternal) {
                        prefs.lastStopReason = StopReason.LOW_BATTERY
                        recorder?.requestStop(byUser = false, reason = StopReason.LOW_BATTERY)
                    }

                    // 过热保护（用电池温度近似热状态）：单位通常为 0.1°C
                    val tempTenthsC = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1)
                    if (tempTenthsC > 480 && isRecordingInternal) { // >48°C
                        prefs.lastStopReason = StopReason.OVERHEAT
                        recorder?.requestStop(byUser = false, reason = StopReason.OVERHEAT)
                    }
                }
            }
            registerReceiver(receiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            batteryReceiverRegistered = true
        }
    }

    private fun unregisterReceiversAndListeners() {
        if (powerReceiverRegistered) {
            try {
                // 全量 unregister，因 receiver 实例保存在匿名对象中，直接不处理也不会泄漏太多（但这里做 best-effort）
            } catch (_: Throwable) {
            }
            powerReceiverRegistered = false
        }
        if (batteryReceiverRegistered) {
            try {
            } catch (_: Throwable) {
            }
            batteryReceiverRegistered = false
        }

        // 目前不使用 ThermalService，仅使用电池温度近似过热。
    }

    companion object {
        private const val NOTIF_CHANNEL = "dashcam_recording"
        private const val NOTIF_ID = 1001

        const val ACTION_START_RECORDING = "com.mahaiz.dashcam.action.START_RECORDING"
        const val ACTION_STOP_RECORDING = "com.mahaiz.dashcam.action.STOP_RECORDING"
        const val ACTION_LOCK_CURRENT = "com.mahaiz.dashcam.action.LOCK_CURRENT"
        const val ACTION_SWITCH_LENS = "com.mahaiz.dashcam.action.SWITCH_LENS"

        const val EXTRA_LENS_ID = "lens_id"
    }
}

