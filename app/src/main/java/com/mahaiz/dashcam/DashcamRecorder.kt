package com.mahaiz.dashcam

import android.content.Context
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.media.MediaRecorder
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.suspendCoroutine

/**
 * V1 核心：Camera2 + MediaRecorder 录制循环、OSD 烧录、循环删除与锁定文件保留。
 */
class DashcamRecorder(
    private val context: Context,
    private val prefs: DashcamPrefs,
    initialLens: LensId,
    private val resolutionMode: ResolutionMode,
    private val onStateChanged: (State) -> Unit,
    private val onUserNotice: (String) -> Unit = {},
) {
    data class State(val isRecording: Boolean, val lens: LensId, val resolution: ResolutionMode)

    @Volatile
    private var lens: LensId = initialLens

    @Volatile
    private var stopRequested: Boolean = false

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val storage = SegmentStorageManager(context, prefs)

    private val cameraManager: CameraManager =
        context.getSystemService(Context.CAMERA_SERVICE) as CameraManager

    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null

    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var activeCameraId: String? = null

    private var recorder: MediaRecorder? = null
    private var renderer: OsdGlRenderer? = null
    private var locationTracker: OsdLocationTracker? = null

    private var segmentLoopJob: Job? = null
    private var currentSegmentKey: String? = null
    private var lastCompletedSegmentKey: String? = null
    private var currentSegmentTempFile: File? = null
    private var currentSegmentLens: LensId = initialLens
    private var currentSegmentResolution: ResolutionMode = resolutionMode
    private var currentSegmentMeta: SegmentMeta? = null
    private var usingHevc: Boolean = true

    private var sessionResolution: ResolutionMode = resolutionMode
    private var currentResolutionWidth: Int = resolutionMode.width
    private var currentResolutionHeight: Int = resolutionMode.height
    private var currentOrientationHint: Int = 0
    private var recordingLandscape: Boolean = true

    private val overheatHandled = AtomicBoolean(false)
    private val loggedStabilization = AtomicBoolean(false)
    private val segmentFinalized = AtomicBoolean(false)
    private val released = AtomicBoolean(false)

    /** Signaled when MediaRecorder finishes switching to the next output file. */
    private val nextFileStarted = AtomicReference<CompletableDeferred<Unit>?>(null)

    fun start() {
        stopRequested = false
        overheatHandled.set(false)
        segmentFinalized.set(false)
        released.set(false)
        // Do NOT mark recording-active until MediaRecorder.start() succeeds.
        // Premature true + auto-resume caused HyperOS relaunch crash loops.

        cameraThread = HandlerThread("dashcam-camera").also { it.start() }
        cameraHandler = cameraThread?.looper?.let { Handler(it) }

        scope.launch {
            try {
                runRecordingLoop()
            } catch (_: CancellationException) {
                // ignore
            } catch (t: Throwable) {
                Log.e(TAG, "runRecordingLoop failed: ${t.message}", t)
                prefs.lastWasRecordingActive = false
                prefs.lastStopReason = StopReason.SYSTEM_ERROR
                stopAndRelease()
                onStateChanged(State(false, lens, sessionResolution))
                onUserNotice("录像启动失败：${t.message ?: t.javaClass.simpleName}")
            }
        }
    }

    fun requestStop(byUser: Boolean, reason: StopReason = if (byUser) StopReason.USER else StopReason.SYSTEM_ERROR) {
        stopRequested = true
        prefs.lastWasRecordingActive = false
        prefs.lastStopReason = reason
        scope.launch {
            segmentLoopJob?.cancel()
            finalizeCurrentSegmentQuietly()
            stopAndRelease()
            onStateChanged(State(false, lens, sessionResolution))
        }
    }

    fun lockNow() {
        val set = prefs.lockedSegments
        currentSegmentKey?.let { set.add(it) }
        lastCompletedSegmentKey?.let { set.add(it) }
        prefs.lockedSegments = set
        Log.i(TAG, "lockNow current=$currentSegmentKey last=$lastCompletedSegmentKey")
    }

    fun switchLens(newLens: LensId) {
        lens = newLens
        onStateChanged(State(true, lens, sessionResolution))
        scope.launch {
            try {
                setupCameraForCurrentLens()
                forceNewSegmentForLensSwitch()
            } catch (t: Throwable) {
                Log.w(TAG, "switchLens failed: ${t.message}")
            }
        }
    }

    /**
     * V1 过热：先尝试 4K→1080P；已是 1080P 则暂停并提示。
     */
    fun handleOverheat() {
        if (!overheatHandled.compareAndSet(false, true)) return
        scope.launch {
            if (sessionResolution == ResolutionMode.F4K) {
                Log.w(TAG, "Overheat: downgrading 4K -> 1080p")
                onUserNotice("车内过热：已降到 1080P 继续录像")
                prefs.lastStopReason = StopReason.OVERHEAT
                // Soft restart at 1080p without clearing "was recording" so auto-resume stays meaningful if killed mid-switch.
                stopRequested = true
                segmentLoopJob?.cancel()
                finalizeCurrentSegmentQuietly()
                stopAndRelease()
                sessionResolution = ResolutionMode.F1080
                currentResolutionWidth = sessionResolution.width
                currentResolutionHeight = sessionResolution.height
                stopRequested = false
                segmentFinalized.set(false)
                released.set(false)
                overheatHandled.set(false)
                // Recreate camera thread after stopAndRelease quit it.
                cameraThread = HandlerThread("dashcam-camera").also { it.start() }
                cameraHandler = cameraThread?.looper?.let { Handler(it) }
                onStateChanged(State(true, lens, sessionResolution))
                try {
                    runRecordingLoop()
                } catch (t: Throwable) {
                    Log.e(TAG, "restart after overheat failed: ${t.message}", t)
                    prefs.lastWasRecordingActive = false
                    prefs.lastStopReason = StopReason.OVERHEAT
                    onStateChanged(State(false, lens, sessionResolution))
                }
            } else {
                Log.w(TAG, "Overheat at 1080p: pausing recording")
                onUserNotice("车内过热：已暂停录像")
                requestStop(byUser = false, reason = StopReason.OVERHEAT)
            }
        }
    }

    fun onLowMemory() {
        requestStop(byUser = false, reason = StopReason.SYSTEM_ERROR)
    }

    private suspend fun runRecordingLoop() {
        segmentFinalized.set(false)
        val firstKey = nowSegmentKey()
        currentSegmentKey = firstKey
        currentSegmentLens = lens
        currentSegmentResolution = sessionResolution
        currentResolutionWidth = sessionResolution.width
        currentResolutionHeight = sessionResolution.height
        currentSegmentTempFile = storage.createTempFile(firstKey)

        val width = currentResolutionWidth
        val height = currentResolutionHeight

        refreshRecordingOrientation()
        setupMediaRecorder(outputFile = currentSegmentTempFile!!)
        writeCurrentMeta(firstKey)
        val outputSurface = recorder!!.surface

        renderer = OsdGlRenderer(
            outputSurface = outputSurface,
            outputWidth = width,
            outputHeight = height,
            orientationHint = currentOrientationHint,
            landscape = recordingLandscape,
        ).also { it.start() }

        locationTracker = OsdLocationTracker(
            context = context,
            prefs = prefs,
            onOsdUpdate = { data -> renderer?.updateOsd(data) }
        ).also { it.start() }

        setupCameraForCurrentLens()
        recorder!!.start()
        // Only now is the session truly recording.
        prefs.lastWasRecordingActive = true
        prefs.lastStopReason = StopReason.UNEXPECTED
        onStateChanged(State(true, lens, sessionResolution))
        Log.i(TAG, "recording started lens=$lens res=${sessionResolution.id} hevc=$usingHevc silent=${prefs.silent}")

        segmentLoopJob = scope.launch {
            val segmentDurationMs = 3L * 60L * 1000L
            while (isActive && !stopRequested) {
                delay(segmentDurationMs)

                val canContinue = storage.ensureSpaceOrStop()
                if (!canContinue) {
                    prefs.lastStopReason = StopReason.FOLDER_FULL
                    prefs.lastWasRecordingActive = false
                    onUserNotice("空间不足：已停止录像（锁定文件不会删除）")
                    stopRequested = true
                    break
                }

                val nextKey = nowSegmentKey()
                val nextLens = lens
                val nextResolution = sessionResolution
                val nextTempFile = storage.createTempFile(nextKey)

                val prevKey = currentSegmentKey
                val prevTemp = currentSegmentTempFile
                val prevLens = currentSegmentLens
                val prevRes = currentSegmentResolution
                val prevMeta = currentSegmentMeta

                val switched = switchToNextOutputFile(nextTempFile)
                if (!switched) {
                    stopRequested = true
                    break
                }

                lastCompletedSegmentKey = prevKey
                currentSegmentKey = nextKey
                currentSegmentTempFile = nextTempFile
                currentSegmentLens = nextLens
                currentSegmentResolution = nextResolution
                writeCurrentMeta(nextKey)

                // Previous file is finalized by MediaRecorder only after NEXT_OUTPUT_FILE_STARTED.
                if (prevKey != null && prevTemp != null) {
                    launch {
                        val displayName = storage.fileNameForSegment(prevKey, prevLens, prevRes)
                        storage.finalizeSegmentToMediaStore(prevTemp, displayName, prevMeta)
                    }
                }
            }
        }

        segmentLoopJob?.join()
        finalizeCurrentSegmentQuietly()
        stopAndRelease()
        onStateChanged(State(false, lens, sessionResolution))
    }

    private fun finalizeCurrentSegmentQuietly() {
        if (!segmentFinalized.compareAndSet(false, true)) return
        val key = currentSegmentKey
        val temp = currentSegmentTempFile
        if (key != null && temp != null) {
            try {
                recorder?.stop()
            } catch (_: Throwable) {
                // Incomplete file — Mp4Repair will attempt moov rebuild.
            }
            try {
                recorder?.reset()
            } catch (_: Throwable) {
            }
            val displayName = storage.fileNameForSegment(key, currentSegmentLens, currentSegmentResolution)
            storage.finalizeSegmentToMediaStore(temp, displayName, currentSegmentMeta)
        }
        currentSegmentKey = null
        currentSegmentTempFile = null
    }

    private fun writeCurrentMeta(segmentKey: String) {
        val meta = SegmentMeta(
            segmentKey = segmentKey,
            lensId = currentSegmentLens.id,
            resolutionId = currentSegmentResolution.id,
            width = currentResolutionWidth,
            height = currentResolutionHeight,
            fps = 30,
            videoCodec = if (usingHevc) "hevc" else "avc",
            hasAudio = !prefs.silent,
            startedAtMs = System.currentTimeMillis(),
        )
        currentSegmentMeta = meta
        storage.writeSegmentMeta(meta)
    }

    private suspend fun forceNewSegmentForLensSwitch() {
        val currentKey = currentSegmentKey ?: return
        val currentTemp = currentSegmentTempFile ?: return

        val nextKey = nowSegmentKey()
        val nextTempFile = storage.createTempFile(nextKey)

        val prevKey = currentKey
        val prevTemp = currentTemp
        val prevLens = currentSegmentLens
        val prevRes = currentSegmentResolution
        val prevMeta = currentSegmentMeta

        if (!switchToNextOutputFile(nextTempFile)) {
            Log.w(TAG, "forceNewSegmentForLensSwitch setNextOutputFile failed")
            return
        }

        lastCompletedSegmentKey = prevKey
        currentSegmentKey = nextKey
        currentSegmentTempFile = nextTempFile
        currentSegmentLens = lens
        writeCurrentMeta(nextKey)

        scope.launch {
            val displayName = storage.fileNameForSegment(prevKey, prevLens, prevRes)
            storage.finalizeSegmentToMediaStore(prevTemp, displayName, prevMeta)
        }
    }

    /**
     * Switch MediaRecorder output and wait until the previous file is closed.
     * Copying before MEDIA_RECORDER_INFO_NEXT_OUTPUT_FILE_STARTED often yields unplayable MP4s.
     */
    private suspend fun switchToNextOutputFile(nextTempFile: File): Boolean {
        val waiter = CompletableDeferred<Unit>()
        nextFileStarted.set(waiter)
        return try {
            recorder?.setNextOutputFile(nextTempFile)
            val ok = withTimeoutOrNull(5_000L) { waiter.await() } != null
            if (!ok) {
                Log.w(TAG, "Timed out waiting for NEXT_OUTPUT_FILE_STARTED; publishing anyway after short settle")
                delay(500)
            }
            true
        } catch (t: Throwable) {
            Log.w(TAG, "setNextOutputFile failed: ${t.message}")
            nextFileStarted.getAndSet(null)?.completeExceptionally(t)
            false
        } finally {
            nextFileStarted.compareAndSet(waiter, null)
        }
    }

    private fun nowSegmentKey(): String {
        val sdf = java.text.SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
        return sdf.format(System.currentTimeMillis())
    }

    private suspend fun setupCameraForCurrentLens() {
        loggedStabilization.set(false)
        val cameraId = selectCameraIdForLens(lens)
        activeCameraId = cameraId
        val characteristics = cameraManager.getCameraCharacteristics(cameraId)
        val device = openCamera(cameraId)

        val previewSurface = Surface(renderer!!.getCameraSurfaceTexture())

        cameraDevice?.close()
        cameraDevice = device

        val session = createCaptureSession(device = device, surfaces = listOf(previewSurface))
        captureSession = session

        val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
            addTarget(previewSurface)
            set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
            set(CaptureRequest.LENS_FOCUS_DISTANCE, 0f)
            set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
            set(CaptureRequest.CONTROL_CAPTURE_INTENT, CameraMetadata.CONTROL_CAPTURE_INTENT_VIDEO_RECORD)
            set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, android.util.Range(30, 30))
            applyStabilization(characteristics, this)
            applyHdrIfSupported(characteristics, this)
        }

        val callback = object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureCompleted(
                session: CameraCaptureSession,
                request: CaptureRequest,
                result: TotalCaptureResult
            ) {
                if (!loggedStabilization.compareAndSet(false, true)) return
                val ois = result.get(CaptureResult.LENS_OPTICAL_STABILIZATION_MODE)
                val eis = result.get(CaptureResult.CONTROL_VIDEO_STABILIZATION_MODE)
                val scene = result.get(CaptureResult.CONTROL_SCENE_MODE)
                Log.i(
                    TAG,
                    "CaptureResult cameraId=$cameraId OIS=$ois EIS=$eis SCENE=$scene res=${sessionResolution.id}"
                )
            }
        }

        session.setRepeatingRequest(builder.build(), callback, cameraHandler)
    }

    private fun selectCameraIdForLens(lens: LensId): String {
        val ids = cameraManager.cameraIdList.toList()
        val back = mutableListOf<Pair<String, Float>>()
        val front = mutableListOf<String>()

        for (id in ids) {
            val c = cameraManager.getCameraCharacteristics(id)
            val facing = c.get(CameraCharacteristics.LENS_FACING) ?: continue
            if (facing == CameraCharacteristics.LENS_FACING_FRONT) {
                front.add(id)
            } else if (facing == CameraCharacteristics.LENS_FACING_BACK) {
                val focalArray = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
                val focal = focalArray?.minOrNull() ?: Float.MAX_VALUE
                back.add(id to focal)
            }
        }

        return when (lens) {
            LensId.FRONT -> front.firstOrNull() ?: ids.first()
            else -> {
                val sorted = back.sortedBy { it.second }.map { it.first }
                when (lens) {
                    LensId.ULTRA_WIDE -> sorted.getOrNull(0) ?: ids.first()
                    LensId.MAIN -> sorted.getOrNull(1) ?: sorted.firstOrNull() ?: ids.first()
                    LensId.TELE -> sorted.getOrNull(2) ?: sorted.lastOrNull() ?: ids.first()
                    else -> sorted.firstOrNull() ?: ids.first()
                }
            }
        }
    }

    private fun applyStabilization(
        characteristics: CameraCharacteristics,
        builder: CaptureRequest.Builder
    ) {
        val opticalModes = characteristics.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)
        val opticalAvailable = opticalModes?.contains(CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON) == true

        val videoModes = characteristics.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES)
        val eisAvailable = videoModes?.contains(CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON) == true

        // V1：禁止强制双开；主摄/长焦优先 OIS，无 OIS 时用标准 EIS。
        if (opticalAvailable) {
            builder.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON)
            builder.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
            Log.i(TAG, "Stabilization request: OIS=ON EIS=OFF (not forcing both)")
        } else if (eisAvailable) {
            builder.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON)
            Log.i(TAG, "Stabilization request: OIS=unavailable EIS=ON")
        } else {
            Log.i(TAG, "Stabilization request: none available")
        }
    }

    private fun applyHdrIfSupported(characteristics: CameraCharacteristics, builder: CaptureRequest.Builder) {
        val sceneModes = characteristics.get(CameraCharacteristics.CONTROL_AVAILABLE_SCENE_MODES)
        val hdrSupported = sceneModes?.contains(CameraMetadata.CONTROL_SCENE_MODE_HDR) == true
        // Do NOT force SCENE_MODE_HDR on the video path yet: on several OEMs (incl. Xiaomi)
        // it can be ignored, drop frames, or destabilize the session. Log capability only;
        // enable after Xiaomi 13 CaptureResult verification proves it is safe.
        if (hdrSupported) {
            Log.i(TAG, "WDR/HDR: SCENE_MODE_HDR available but left OFF pending device verification")
        } else {
            Log.i(TAG, "WDR/HDR: SCENE_MODE_HDR not available; left off")
        }
    }

    private suspend fun openCamera(cameraId: String): CameraDevice = suspendCoroutine { cont ->
        val handler = cameraHandler ?: Handler(context.mainLooper)
        try {
            cameraManager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    cont.resume(camera)
                }

                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    cont.resumeWithException(IllegalStateException("Camera error: $error"))
                }
            }, handler)
        } catch (e: CameraAccessException) {
            cont.resumeWithException(e)
        } catch (e: Throwable) {
            cont.resumeWithException(e)
        }
    }

    private suspend fun createCaptureSession(
        device: CameraDevice,
        surfaces: List<Surface>
    ): CameraCaptureSession = suspendCoroutine { cont ->
        try {
            val handler = cameraHandler ?: Handler(context.mainLooper)
            device.createCaptureSession(
                surfaces,
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        cont.resume(session)
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        cont.resumeWithException(IllegalStateException("Camera session configure failed"))
                    }
                },
                handler
            )
        } catch (t: Throwable) {
            cont.resumeWithException(t)
        }
    }

    private fun refreshRecordingOrientation() {
        val displayDegrees = RecordingOrientation.displayRotationDegrees(context)
        recordingLandscape = RecordingOrientation.isLandscape(displayDegrees)
        try {
            val cameraId = selectCameraIdForLens(lens)
            val characteristics = cameraManager.getCameraCharacteristics(cameraId)
            currentOrientationHint =
                RecordingOrientation.mediaOrientationHint(characteristics, displayDegrees)
            val sensorOrientation =
                characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: -1
            Log.i(
                TAG,
                "orientation display=$displayDegrees° landscape=$recordingLandscape " +
                    "sensor=$sensorOrientation hint=$currentOrientationHint cameraId=$cameraId"
            )
        } catch (t: Throwable) {
            // Fall back to a landscape-friendly hint for typical back sensors (90°).
            currentOrientationHint = if (recordingLandscape) 0 else 90
            Log.w(TAG, "orientation probe failed, using hint=$currentOrientationHint: ${t.message}")
        }
    }

    private fun setupMediaRecorder(outputFile: File) {
        val recorder = if (android.os.Build.VERSION.SDK_INT >= 31) {
            MediaRecorder(context)
        } else {
            @Suppress("DEPRECATION")
            MediaRecorder()
        }
        this.recorder = recorder

        val w = currentResolutionWidth
        val h = currentResolutionHeight
        val silent = prefs.silent
        val orientationHint = currentOrientationHint

        // MediaRecorder order: sources → format → encoders → size/bitrate → file → prepare
        // Silent mode: video-only (no audio track). Playback treats this as muted consistently.
        if (!silent) {
            recorder.setAudioSource(MediaRecorder.AudioSource.MIC)
        }
        recorder.setVideoSource(MediaRecorder.VideoSource.SURFACE)
        recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)

        usingHevc = true
        try {
            recorder.setVideoEncoder(MediaRecorder.VideoEncoder.HEVC)
        } catch (_: Throwable) {
            usingHevc = false
            recorder.setVideoEncoder(MediaRecorder.VideoEncoder.H264)
        }

        if (!silent) {
            recorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            recorder.setAudioEncodingBitRate(96_000)
            recorder.setAudioSamplingRate(44_100)
        }

        recorder.setVideoSize(w, h)
        recorder.setVideoFrameRate(30)
        recorder.setVideoEncodingBitRate((w * h * 5 / 100).coerceAtLeast(3_000_000))
        // Bug D fix: write a real rotation tag from SENSOR_ORIENTATION + display rotation.
        recorder.setOrientationHint(orientationHint)
        recorder.setOutputFile(outputFile.absolutePath)
        recorder.setOnInfoListener { _, what, _ ->
            // 802 == MEDIA_RECORDER_INFO_NEXT_OUTPUT_FILE_STARTED
            if (what == MediaRecorder.MEDIA_RECORDER_INFO_NEXT_OUTPUT_FILE_STARTED) {
                Log.i(TAG, "NEXT_OUTPUT_FILE_STARTED")
                nextFileStarted.getAndSet(null)?.complete(Unit)
            }
        }

        try {
            recorder.prepare()
            Log.i(
                TAG,
                "MediaRecorder prepared hevc=$usingHevc silent=$silent ${w}x$h hint=$orientationHint"
            )
        } catch (t: Throwable) {
            Log.w(TAG, "HEVC prepare failed, fallback to H264: ${t.message}")
            recorder.reset()
            usingHevc = false
            if (!silent) {
                recorder.setAudioSource(MediaRecorder.AudioSource.MIC)
            }
            recorder.setVideoSource(MediaRecorder.VideoSource.SURFACE)
            recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            recorder.setVideoEncoder(MediaRecorder.VideoEncoder.H264)
            if (!silent) {
                recorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                recorder.setAudioEncodingBitRate(96_000)
                recorder.setAudioSamplingRate(44_100)
            }
            recorder.setVideoSize(w, h)
            recorder.setVideoFrameRate(30)
            recorder.setVideoEncodingBitRate((w * h * 5 / 100).coerceAtLeast(3_000_000))
            recorder.setOrientationHint(orientationHint)
            recorder.setOutputFile(outputFile.absolutePath)
            recorder.setOnInfoListener { _, what, _ ->
                if (what == MediaRecorder.MEDIA_RECORDER_INFO_NEXT_OUTPUT_FILE_STARTED) {
                    nextFileStarted.getAndSet(null)?.complete(Unit)
                }
            }
            recorder.prepare()
            onUserNotice("设备不支持 HEVC，已回退 H.264")
        }
    }

    private fun stopAndRelease() {
        if (!released.compareAndSet(false, true)) return
        stopRequested = true
        segmentLoopJob?.cancel()
        segmentLoopJob = null

        try {
            locationTracker?.stop()
        } catch (_: Throwable) {
        }
        locationTracker = null

        try {
            captureSession?.stopRepeating()
        } catch (_: Throwable) {
        }
        try {
            captureSession?.close()
        } catch (_: Throwable) {
        }
        captureSession = null

        try {
            cameraDevice?.close()
        } catch (_: Throwable) {
        }
        cameraDevice = null
        activeCameraId = null

        // stop() may already have been called in finalizeCurrentSegmentQuietly
        try {
            recorder?.release()
        } catch (_: Throwable) {
        }
        recorder = null

        try {
            renderer?.stop()
        } catch (_: Throwable) {
        }
        renderer = null

        try {
            cameraThread?.quitSafely()
        } catch (_: Throwable) {
        }
        cameraThread = null
        cameraHandler = null
    }

    companion object {
        private const val TAG = "DashcamRecorder"
    }
}
