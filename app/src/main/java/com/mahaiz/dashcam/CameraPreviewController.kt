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
import android.util.Log
import android.view.Surface
import android.view.TextureView
import androidx.core.content.ContextCompat

/**
 * Idle live preview for the main UI. Stops before recording so DashcamRecorder can own the camera.
 */
class CameraPreviewController(
    private val context: Context,
    private val textureView: TextureView,
) {
    companion object {
        private const val TAG = "CameraPreview"
    }

    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var desiredLens: LensId = LensId.MAIN
    @Volatile
    private var enabled = false

    fun setLens(lens: LensId) {
        desiredLens = lens
        if (enabled && textureView.isAvailable) {
            restart()
        }
    }

    fun start() {
        enabled = true
        ensureThread()
        if (textureView.isAvailable) {
            openPreview(textureView.surfaceTexture!!)
        } else {
            textureView.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
                    if (enabled) openPreview(surface)
                }

                override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {}
                override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                    // Keep enabled so preview can restart when a new surface arrives.
                    closeCamera()
                    return true
                }

                override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {}
            }
        }
    }

    fun stop() {
        enabled = false
        closeCamera()
    }

    private fun restart() {
        closeCamera()
        if (enabled && textureView.isAvailable) {
            openPreview(textureView.surfaceTexture!!)
        }
    }

    private fun ensureThread() {
        if (thread != null) return
        thread = HandlerThread("dashcam-preview").also { it.start() }
        handler = Handler(thread!!.looper)
    }

    private fun openPreview(surfaceTexture: SurfaceTexture) {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA)
            != PackageManager.PERMISSION_GRANTED
        ) {
            Log.w(TAG, "CAMERA permission missing; skip preview")
            return
        }
        ensureThread()
        closeCamera()
        val cameraId = selectCameraId(desiredLens)
        try {
            surfaceTexture.setDefaultBufferSize(1280, 720)
            val surface = Surface(surfaceTexture)
            cameraManager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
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
                        camera.close()
                    }
                }

                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    Log.w(TAG, "preview camera error=$error")
                    camera.close()
                }
            }, handler)
        } catch (t: Throwable) {
            Log.w(TAG, "openCamera failed: ${t.message}")
        }
    }

    private fun closeCamera() {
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

    fun release() {
        stop()
        try {
            thread?.quitSafely()
        } catch (_: Throwable) {
        }
        thread = null
        handler = null
    }
}
