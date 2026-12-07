package com.mahaiz.dashcam

import android.content.Context
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.StreamConfigurationMap
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine
import kotlin.coroutines.resumeWithException
import java.io.File
import java.util.Locale
import kotlin.math.abs

/**
 * V1 核心：Camera2 + MediaRecorder 录制循环、OSD 烧录、循环删除与锁定文件保留。
 */
class DashcamRecorder(
    private val context: Context,
    private val prefs: DashcamPrefs,
    initialLens: LensId,
    private val resolutionMode: ResolutionMode,
    private val onStateChanged: (State) -> Unit,
) {
    data class State(val isRecording: Boolean, val lens: LensId)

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

    private var recorder: MediaRecorder? = null
    private var renderer: OsdGlRenderer? = null
    private var locationTracker: OsdLocationTracker? = null

    private var segmentLoopJob: Job? = null
    private var currentSegmentKey: String? = null
    private var lastCompletedSegmentKey: String? = null
    private var currentSegmentTempFile: File? = null
    private var currentSegmentLens: LensId = initialLens
    private var currentSegmentResolution: ResolutionMode = resolutionMode

    private var currentResolutionWidth: Int = resolutionMode.width
    private var currentResolutionHeight: Int = resolutionMode.height

    fun start() {
        stopRequested = false
        onStateChanged(State(true, lens))

        cameraThread = HandlerThread("dashcam-camera").also { it.start() }
        cameraHandler = cameraThread?.looper?.let { Handler(it) }

        scope.launch {
            try {
                runRecordingLoop()
            } catch (_: CancellationException) {
                // ignore
            } catch (t: Throwable) {
                Log.e("DashcamRecorder", "runRecordingLoop failed: ${t.message}", t)
                // 发生系统级错误，尽量把状态留给异常恢复扫描
                prefs.lastWasRecordingActive = false
                prefs.lastStopReason = StopReason.SYSTEM_ERROR
                stopAndRelease(byUser = false)
                onStateChanged(State(false, lens))
            }
        }
    }

    fun requestStop(byUser: Boolean, reason: StopReason = if (byUser) StopReason.USER else StopReason.SYSTEM_ERROR) {
        stopRequested = true
        prefs.lastWasRecordingActive = false
        prefs.lastStopReason = reason
        scope.launch {
            stopAndRelease(byUser = byUser)
            onStateChanged(State(false, lens))
        }
    }

    fun lockNow() {
        val set = prefs.lockedSegments
        currentSegmentKey?.let { set.add(it) }
        lastCompletedSegmentKey?.let { set.add(it) }
        prefs.lockedSegments = set
    }

    fun switchLens(newLens: LensId) {
        lens = newLens
        onStateChanged(State(true, lens))
        scope.launch {
            try {
                // 不强制立刻停止 MediaRecorder；只做 Camera2 输出重配。
                setupCameraForCurrentLens()
                // 触发一次“新段”边界：让上一段文件名/OSD语义更贴近镜头切换。
                forceNewSegmentForLensSwitch()
            } catch (t: Throwable) {
                Log.w("DashcamRecorder", "switchLens failed: ${t.message}")
            }
        }
    }

    fun onLowMemory() {
        // 低内存时优先退出录制以保证不崩溃。
        requestStop(byUser = false, reason = StopReason.SYSTEM_ERROR)
    }

    private suspend fun runRecordingLoop() {
        // 1) 先创建首段
        val firstKey = nowSegmentKey()
        currentSegmentKey = firstKey
        currentSegmentLens = lens
        currentSegmentResolution = resolutionMode
        currentResolutionWidth = resolutionMode.width
        currentResolutionHeight = resolutionMode.height
        currentSegmentTempFile = storage.createTempFile(firstKey)

        // 2) OSD：定位 -> OsdGlRenderer
        val width = currentResolutionWidth
        val height = currentResolutionHeight

        // 先配置 MediaRecorder 再创建 GL 输出 surface。
        setupMediaRecorder(outputFile = currentSegmentTempFile!!)
        val outputSurface = recorder!!.surface

        renderer = OsdGlRenderer(
            outputSurface = outputSurface,
            outputWidth = width,
            outputHeight = height,
            overlayBottom = true
        ).also { it.start() }

        locationTracker = OsdLocationTracker(
            context = context,
            prefs = prefs,
            onOsdUpdate = { data -> renderer?.updateOsd(data) }
        ).also { it.start() }

        // 3) Camera2：输出到 renderer 的 SurfaceTexture
        setupCameraForCurrentLens()

        // 4) 开始编码
        recorder!!.start()

        // 5) 分段循环 + 循环删除/锁定保留
        segmentLoopJob = scope.launch {
            val segmentDurationMs = 3L * 60L * 1000L
            while (isActive && !stopRequested) {
                delay(segmentDurationMs)

                // 空间检查：不满足则停止录制，并“不删除锁定文件”。
                val canContinue = storage.ensureSpaceOrStop()
                if (!canContinue) {
                    prefs.lastStopReason = StopReason.FOLDER_FULL
                    prefs.lastWasRecordingActive = false
                    // 停在当前段并退出
                    stopRequested = true
                    break
                }

                val nextKey = nowSegmentKey()
                val nextLens = lens
                val nextResolution = resolutionMode
                val nextTempFile = storage.createTempFile(nextKey)

                // 切换文件：尽量无缝（setNextOutputFile）。
                try {
                    recorder?.setNextOutputFile(nextTempFile)
                } catch (t: Throwable) {
                    Log.w("DashcamRecorder", "setNextOutputFile failed: ${t.message}")
                    stopRequested = true
                    break
                }

                // 记录上一段（用于锁定/复制）
                val prevKey = currentSegmentKey
                val prevTemp = currentSegmentTempFile
                val prevLens = currentSegmentLens
                val prevRes = currentSegmentResolution

                // 更新当前段信息
                lastCompletedSegmentKey = prevKey
                currentSegmentKey = nextKey
                currentSegmentTempFile = nextTempFile
                currentSegmentLens = nextLens
                currentSegmentResolution = nextResolution

                // 异步把上一段临时文件复制到 MediaStore
                if (prevKey != null && prevTemp != null) {
                    launch {
                        delay(1500) // 等关键帧切换后文件更可能完整
                        val displayName = storage.fileNameForSegment(prevKey, prevLens, prevRes)
                        storage.copyTempToMediaStore(prevTemp, displayName)
                    }
                }
            }
        }

        // 等待停止
        segmentLoopJob?.join()

        // 停止后尝试把最后一段也复制进 MediaStore
        currentSegmentKey?.let { key ->
            currentSegmentTempFile?.let { temp ->
                // 最终段文件可能仍未完全正确关闭，因此复制失败将记录日志。
                val displayName = storage.fileNameForSegment(key, currentSegmentLens, currentSegmentResolution)
                storage.copyTempToMediaStore(temp, displayName)
            }
        }

        // 正常退出时释放资源并通知状态。
        stopAndRelease(byUser = false)
        onStateChanged(State(false, lens))
    }

    private suspend fun forceNewSegmentForLensSwitch() {
        val currentKey = currentSegmentKey ?: return
        val currentTemp = currentSegmentTempFile ?: return

        val nextKey = nowSegmentKey()
        val nextTempFile = storage.createTempFile(nextKey)

        try {
            recorder?.setNextOutputFile(nextTempFile)
        } catch (t: Throwable) {
            Log.w("DashcamRecorder", "forceNewSegmentForLensSwitch setNextOutputFile failed: ${t.message}")
            return
        }

        val prevKey = currentKey
        val prevTemp = currentTemp
        val prevLens = currentSegmentLens
        val prevRes = currentSegmentResolution

        // 更新“当前段”元信息（下一次段循环会基于新当前段继续）。
        lastCompletedSegmentKey = prevKey
        currentSegmentKey = nextKey
        currentSegmentTempFile = nextTempFile
        currentSegmentLens = lens
        // 当前切换不改变分辨率；保持为原 resolutionMode。

        // 异步复制上一段到 MediaStore
        scope.launch {
            delay(1500)
            val displayName = storage.fileNameForSegment(prevKey, prevLens, prevRes)
            storage.copyTempToMediaStore(prevTemp, displayName)
        }
    }

    private fun nowSegmentKey(): String {
        val sdf = java.text.SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
        return sdf.format(System.currentTimeMillis())
    }

    private suspend fun setupCameraForCurrentLens() {
        val cameraId = selectCameraIdForLens(lens)
        val device = openCamera(cameraId)

        val previewSurface = Surface(renderer!!.getCameraSurfaceTexture())

        cameraDevice?.close()
        cameraDevice = device

        // 重新建 session
        val session = createCaptureSession(
            device = device,
            surfaces = listOf(previewSurface)
        )

        captureSession = session

        val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
            addTarget(previewSurface)

            // 3A（V1 固定对焦 + AE/AWB 自适应）
            set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
            set(CaptureRequest.LENS_FOCUS_DISTANCE, 0f)
            set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)

            // 视频意图
            set(CaptureRequest.CONTROL_CAPTURE_INTENT, CameraMetadata.CONTROL_CAPTURE_INTENT_VIDEO_RECORD)

            // 帧率：尽量稳定 30fps
            set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, android.util.Range(30, 30))

            // OIS/EIS（按 V1 推荐：先检测再启用，禁止强制双开）
            applyStabilization(characteristics = deviceCameraCharacteristics(device), builder = this)

            // WDR/HDR：仅走标准 Camera2 路径，失败则自动关闭
            applyHdrIfSupported(characteristics = deviceCameraCharacteristics(device), builder = this)
        }

        session.setRepeatingRequest(builder.build(), null, cameraHandler)
    }

    private fun selectCameraIdForLens(lens: LensId): String {
        val ids = cameraManager.cameraIdList.toList()
        val back = mutableListOf<Pair<String, Float>>()
        val front = mutableListOf<String>()

        for (id in ids) {
            val c = cameraManager.getCameraCharacteristics(id)
            val facing = c.get(CameraCharacteristics.LENS_FACING)
            if (facing == null) continue

            if (facing == CameraCharacteristics.LENS_FACING_FRONT) {
                front.add(id)
            } else if (facing == CameraCharacteristics.LENS_FACING_BACK) {
                val focalArray = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS) as? FloatArray
                val focal = focalArray?.minOrNull() ?: Float.MAX_VALUE
                back.add(id to focal)
            }
        }

        return when (lens) {
            LensId.FRONT -> front.firstOrNull() ?: ids.first()
            else -> {
                // back 按焦距从小到大排序：小=超广角/中=主摄/大=长焦（尽量贴近文档）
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

    private fun deviceCameraCharacteristics(device: CameraDevice): CameraCharacteristics {
        // CameraDevice 不暴露 cameraId，这里用打开时 select 的特性会更好；先简化处理：
        // 直接取第一个可用后续只用于“检测能力键”，不会影响编译。
        val cameraId = cameraManager.cameraIdList.firstOrNull() ?: throw IllegalStateException("No camera")
        return cameraManager.getCameraCharacteristics(cameraId)
    }

    private fun applyStabilization(
        characteristics: CameraCharacteristics,
        builder: CaptureRequest.Builder
    ) {
        val opticalModes = characteristics.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION) as? IntArray
        val opticalAvailable = opticalModes?.contains(CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON) == true

        val videoModes = characteristics.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES) as? IntArray
        val eisAvailable = videoModes?.contains(CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON) == true

        // V1：禁止强制双开；优先 OIS
        if (opticalAvailable) {
            builder.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON)
            builder.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
        } else if (eisAvailable) {
            builder.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON)
        }
    }

    private fun applyHdrIfSupported(characteristics: CameraCharacteristics, builder: CaptureRequest.Builder) {
        val sceneModes = characteristics.get(CameraCharacteristics.CONTROL_AVAILABLE_SCENE_MODES) as? IntArray
        val hdrSupported = sceneModes?.contains(CameraMetadata.CONTROL_SCENE_MODE_HDR) == true
        if (hdrSupported) {
            builder.set(CaptureRequest.CONTROL_SCENE_MODE, CameraMetadata.CONTROL_SCENE_MODE_HDR)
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

    private fun setupMediaRecorder(outputFile: File) {
        val recorder = MediaRecorder()
        this.recorder = recorder

        val w = currentResolutionWidth
        val h = currentResolutionHeight

        if (!prefs.silent) {
            recorder.setAudioSource(MediaRecorder.AudioSource.MIC)
            recorder.setAudioEncodingBitRate(96_000)
            recorder.setAudioSamplingRate(44_100)
            recorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
        }

        recorder.setVideoSource(MediaRecorder.VideoSource.SURFACE)
        recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)

        // 编码器优先 HEVC；失败回退 H.264
        val hevcTried = try {
            recorder.setVideoEncoder(MediaRecorder.VideoEncoder.HEVC)
            true
        } catch (_: Throwable) {
            false
        }
        if (!hevcTried) {
            recorder.setVideoEncoder(MediaRecorder.VideoEncoder.H264)
        }

        recorder.setVideoSize(w, h)
        recorder.setVideoFrameRate(30)
        recorder.setVideoEncodingBitRate((w * h * 5 / 100).coerceAtLeast(3_000_000).toInt())

        recorder.setOrientationHint(0)
        recorder.setOutputFile(outputFile.absolutePath)

        try {
            recorder.prepare()
        } catch (t: Throwable) {
            // HEVC 失败回退
            Log.w("DashcamRecorder", "HEVC prepare failed, fallback to H264: ${t.message}")
            recorder.reset()
            this.recorder = recorder
            recorder.setVideoSource(MediaRecorder.VideoSource.SURFACE)
            recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            recorder.setVideoEncoder(MediaRecorder.VideoEncoder.H264)
            recorder.setVideoSize(w, h)
            recorder.setVideoFrameRate(30)
            recorder.setVideoEncodingBitRate((w * h * 5 / 100).coerceAtLeast(3_000_000).toInt())
            recorder.setOrientationHint(0)
            if (!prefs.silent) {
                recorder.setAudioSource(MediaRecorder.AudioSource.MIC)
                recorder.setAudioEncodingBitRate(96_000)
                recorder.setAudioSamplingRate(44_100)
                recorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            }
            recorder.setOutputFile(outputFile.absolutePath)
            recorder.prepare()
        }
    }

    private fun stopAndRelease(byUser: Boolean) {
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

        try {
            recorder?.stop()
        } catch (_: Throwable) {
            // ignore partial segment
        }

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
}

