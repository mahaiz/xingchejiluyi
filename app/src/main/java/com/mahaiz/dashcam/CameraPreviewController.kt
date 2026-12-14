package com.mahaiz.dashcam

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Log
import android.view.Surface
import android.view.TextureView
import androidx.core.content.ContextCompat

/**
 * Idle live preview for the main UI. Stops before recording so DashcamRecorder can own the camera.
 *
 * Public methods are called on the main thread. All camera open/close work runs on the
 * "dashcam-preview" thread, and the camera fields below are only touched there.
 * start()/setLens() are idempotent: they never reopen a camera that is already open (or opening)
 * for the requested lens.
 */
class CameraPreviewController(
    private val context: Context,
    private val textureView: TextureView,
) {
    companion object {
        private const val TAG = "CameraPreview"
    }

    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val thread = HandlerThread("dashcam-preview").also { it.start() }
    private val handler = Handler(thread.looper)

    private var desiredLens: LensId = LensId.MAIN
    private var enabled = false
    private var released = false

    // Preview-thread confined.
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var openLens: LensId? = null
    private var opening = false
    private var generation = 0

    init {
        textureView.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
                if (enabled) openIfNeeded()
            }

            override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {}

            override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                // Release the texture only after the camera stopped writing into it.
                post {
                    closeCamera()
                    surface.release()
                }
                return false
            }

            override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {}
        }
    }

    fun setLens(lens: LensId) {
        if (lens == desiredLens) return
        desiredLens = lens
        if (enabled) openIfNeeded()
    }

    fun start() {
        if (released) return
        enabled = true
        openIfNeeded()
    }

    /** [onClosed] runs on the main thread once the camera has actually been released. */
    fun stop(onClosed: (() -> Unit)? = null) {
        enabled = false
        val queued = post {
            closeCamera()
            if (onClosed != null) mainHandler.post(onClosed)
        }
        if (!queued && onClosed != null) mainHandler.post(onClosed)
    }

    fun release() {
        stop()
        released = true
        thread.quitSafely()
    }

    private fun post(block: () -> Unit): Boolean = !released && handler.post(block)

    private fun openIfNeeded() {
        if (!textureView.isAvailable) return
        val texture = textureView.surfaceTexture ?: return
        val lens = desiredLens
        post { openOnThread(texture, lens) }
    }

    private fun openOnThread(surfaceTexture: SurfaceTexture, lens: LensId) {
        if ((device != null || opening) && openLens == lens) return
        closeCamera()
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA)
            != PackageManager.PERMISSION_GRANTED
        ) {
            Log.w(TAG, "CAMERA permission missing; skip preview")
            return
        }
        val gen = ++generation
        opening = true
        openLens = lens
        try {
            val cameraId = selectCameraId(lens)
            surfaceTexture.setDefaultBufferSize(1280, 720)
            val surface = Surface(surfaceTexture)
            cameraManager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    if (gen != generation) {
                        camera.close()
                        return
                    }
                    opening = false
                    device = camera
                    try {
                        val builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                            addTarget(surface)
                            set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
                            set(CaptureRequest.LENS_FOCUS_DISTANCE, 0f)
                            set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                            set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
                        }
                        camera.createCaptureSession(
                            listOf(surface),
                            object : CameraCaptureSession.StateCallback() {
                                override fun onConfigured(session: CameraCaptureSession) {
                                    if (gen != generation) {
                                        session.close()
                                        return
                                    }
                                    this@CameraPreviewController.session = session
                                    try {
                                        session.setRepeatingRequest(builder.build(), null, handler)
                                        Log.i(TAG, "preview running cameraId=$cameraId")
                                    } catch (t: Throwable) {
                                        Log.w(TAG, "preview request failed: ${t.message}")
                                    }
                                }

                                override fun onConfigureFailed(session: CameraCaptureSession) {
                                    Log.w(TAG, "preview session configure failed")
                                }
                            },
                            handler
                        )
                    } catch (t: Throwable) {
                        Log.w(TAG, "preview setup failed: ${t.message}")
                    }
                }

                override fun onDisconnected(camera: CameraDevice) {
                    Log.w(TAG, "preview camera disconnected")
                    onCameraLost(camera, gen)
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    Log.w(TAG, "preview camera error=$error")
                    onCameraLost(camera, gen)
                }
            }, handler)
        } catch (t: Throwable) {
            Log.w(TAG, "openCamera failed: ${t.message}")
            if (gen == generation) {
                opening = false
                openLens = null
            }
        }
    }

    private fun onCameraLost(camera: CameraDevice, gen: Int) {
        if (gen == generation) {
            closeCamera()
        } else {
            try {
                camera.close()
            } catch (_: Throwable) {
            }
        }
    }

    private fun closeCamera() {
        generation++
        opening = false
        openLens = null
        try {
            session?.close()
        } catch (_: Throwable) {
        }
        session = null
        try {
            device?.close()
        } catch (_: Throwable) {
        }
        device = null
    }

    private fun selectCameraId(lens: LensId): String {
        val ids = cameraManager.cameraIdList.toList()
        val back = mutableListOf<Pair<String, Float>>()
        val front = mutableListOf<String>()
        for (id in ids) {
            val c = cameraManager.getCameraCharacteristics(id)
            when (c.get(CameraCharacteristics.LENS_FACING)) {
                CameraCharacteristics.LENS_FACING_FRONT -> front.add(id)
                CameraCharacteristics.LENS_FACING_BACK -> {
                    val focal = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.minOrNull()
                        ?: Float.MAX_VALUE
                    back.add(id to focal)
                }
            }
        }
        val sorted = back.sortedBy { it.second }.map { it.first }
        return when (lens) {
            LensId.FRONT -> front.firstOrNull() ?: ids.first()
            LensId.ULTRA_WIDE -> sorted.getOrNull(0) ?: ids.first()
            LensId.MAIN -> sorted.getOrNull(1) ?: sorted.firstOrNull() ?: ids.first()
            LensId.TELE -> sorted.getOrNull(2) ?: sorted.lastOrNull() ?: ids.first()
        }
    }
}
