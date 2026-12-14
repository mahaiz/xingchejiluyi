package com.mahaiz.dashcam

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLUtils
import android.util.Log
import android.view.Surface
import java.util.concurrent.atomic.AtomicReference

/**
 * OpenGL ES 烧录 OSD 到录制帧（输出到 [outputSurface]）。
 *
 * 实现要点（按 V1 文档）：
 * - Camera2 输出到 SurfaceTexture -> OES 外部纹理
 * - Canvas 绘制文字 -> 纹理叠加
 * - 渲染到 MediaRecorder 的输入 Surface
 *
 * [orientationHint] matches MediaRecorder.setOrientationHint: OSD is placed on the buffer
 * edge that becomes the bottom after players apply that clockwise rotation, so landscape
 * (hint 0 / 180) and portrait (hint 90 / 270) both keep an upright bottom watermark.
 */
class OsdGlRenderer(
    private val outputSurface: Surface,
    private val outputWidth: Int,
    private val outputHeight: Int,
    private val orientationHint: Int = 0,
    private val landscape: Boolean = true,
) {
    companion object {
        private const val TAG = "OsdGlRenderer"
        private const val EGL_RECORDABLE_ANDROID = 0x3142
    }

    private val currentOsd = AtomicReference<OsdData?>()

    private val frameLock = Object()
    @Volatile
    private var frameAvailable = false
    @Volatile
    private var running = false
    private var renderThread: Thread? = null

    // Must be created only after eglMakeCurrent — glGenTextures without a current
    // context can native-crash on HyperOS / Xiaomi (matches 闪退 reports).
    private var externalTextureId: Int = 0
    private var cameraSurfaceTexture: SurfaceTexture? = null

    // EGL
    private lateinit var eglDisplay: EGLDisplay
    private var eglContext: EGLContext? = null
    private lateinit var eglConfig: EGLConfig
    private lateinit var eglSurface: EGLSurface

    // GL programs
    private var cameraProgram = 0
    private var overlayProgram = 0

    // OES camera handles
    private var aPosCamera = 0
    private var aTexCamera = 0
    private var uSTMatrixCamera = 0
    private var uTextureOesCamera = 0

    // overlay handles
    private var aPosOverlay = 0
    private var aTexOverlay = 0
    private var uTextureOverlay = 0

    private var overlayTextureId = 0
    private var overlayBitmap: Bitmap
    private val overlayPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    private var lastOverlayKey: String? = null
    private val osdEdge: OsdBufferEdge = RecordingOrientation.osdBufferEdge(orientationHint)
    private val overlayAlongWidth: Boolean =
        osdEdge == OsdBufferEdge.BOTTOM || osdEdge == OsdBufferEdge.TOP

    init {
        // Landscape encode buffer is always outputWidth x outputHeight (e.g. 1920x1080).
        // Bar thickness: a bit thinner in landscape so it stays out of the road center.
        val thicknessFrac = if (landscape) 0.14f else 0.18f
        val thicknessPx = if (overlayAlongWidth) {
            (outputHeight * thicknessFrac).toInt().coerceAtLeast(120)
        } else {
            (outputWidth * thicknessFrac).toInt().coerceAtLeast(120)
        }
        val bitmapW = if (overlayAlongWidth) outputWidth else thicknessPx
        val bitmapH = if (overlayAlongWidth) thicknessPx else outputHeight
        overlayBitmap = Bitmap.createBitmap(bitmapW, bitmapH, Bitmap.Config.ARGB_8888)
        overlayPaint.color = Color.WHITE
        overlayPaint.isAntiAlias = true
        overlayBitmap.eraseColor(Color.TRANSPARENT)
        Log.i(
            TAG,
            "OSD edge=$osdEdge landscape=$landscape hint=$orientationHint bar=${bitmapW}x${bitmapH}"
        )
    }

    /** NDC quad for the OSD bar on the chosen buffer edge (TRIANGLE_STRIP order). */
    private fun overlayPositionCoords(): FloatArray {
        val alongFrac = if (overlayAlongWidth) {
            overlayBitmap.height.toFloat() / outputHeight.toFloat()
        } else {
            overlayBitmap.width.toFloat() / outputWidth.toFloat()
        }
        val span = alongFrac * 2f
        return when (osdEdge) {
            OsdBufferEdge.BOTTOM -> floatArrayOf(
                -1f, -1f,
                1f, -1f,
                -1f, -1f + span,
                1f, -1f + span,
            )
            OsdBufferEdge.TOP -> floatArrayOf(
                -1f, 1f - span,
                1f, 1f - span,
                -1f, 1f,
                1f, 1f,
            )
            OsdBufferEdge.LEFT -> floatArrayOf(
                -1f, -1f,
                -1f + span, -1f,
                -1f, 1f,
                -1f + span, 1f,
            )
            OsdBufferEdge.RIGHT -> floatArrayOf(
                1f - span, -1f,
                1f, -1f,
                1f - span, 1f,
                1f, 1f,
            )
        }
    }

    private fun overlayTexCoords(): FloatArray = floatArrayOf(
        0f, 1f,
        1f, 1f,
        0f, 0f,
        1f, 0f,
    )

    fun getCameraSurfaceTexture(): SurfaceTexture {
        return cameraSurfaceTexture
            ?: throw IllegalStateException("OsdGlRenderer.start() must be called before camera setup")
    }

    /**
     * Initialize EGL/GL on the dedicated render thread (required on HyperOS — using a
     * context from another thread causes native crashes).
     */
    fun start() {
        val ready = java.util.concurrent.CountDownLatch(1)
        var initError: Throwable? = null
        var posBufferCamera: java.nio.FloatBuffer? = null
        var texBufferCamera: java.nio.FloatBuffer? = null
        var posBufferOverlay: java.nio.FloatBuffer? = null
        var texBufferOverlay: java.nio.FloatBuffer? = null

        running = true
        renderThread = Thread({
            try {
                eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
                if (eglDisplay == EGL14.EGL_NO_DISPLAY) {
                    throw IllegalStateException("eglGetDisplay failed")
                }
                val version = IntArray(2)
                if (!EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) {
                    throw IllegalStateException("eglInitialize failed")
                }
                eglConfig = chooseEglConfig(eglDisplay)
                eglContext = createEglContext(eglDisplay, eglConfig)
                eglSurface = createEglWindowSurface(eglDisplay, eglConfig, outputSurface)

                if (!EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) {
                    throw IllegalStateException("eglMakeCurrent failed")
                }

                externalTextureId = createExternalTexture()
                cameraSurfaceTexture = SurfaceTexture(externalTextureId).also { st ->
                    st.setDefaultBufferSize(outputWidth, outputHeight)
                    st.setOnFrameAvailableListener {
                        synchronized(frameLock) {
                            frameAvailable = true
                            frameLock.notifyAll()
                        }
                    }
                }

                cameraProgram = createCameraProgram()
                overlayProgram = createOverlayProgram()
                setupOverlayTexture()

                GLES20.glDisable(GLES20.GL_DEPTH_TEST)
                GLES20.glEnable(GLES20.GL_BLEND)
                GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA)
                GLES20.glClearColor(0f, 0f, 0f, 1f)

                posBufferCamera = createFloatBuffer(
                    floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)
                )
                texBufferCamera = createFloatBuffer(
                    floatArrayOf(0f, 1f, 1f, 1f, 0f, 0f, 1f, 0f)
                )
                posBufferOverlay = createFloatBuffer(overlayPositionCoords())
                texBufferOverlay = createFloatBuffer(overlayTexCoords())

                GLES20.glUseProgram(cameraProgram)
                aPosCamera = GLES20.glGetAttribLocation(cameraProgram, "aPosition")
                aTexCamera = GLES20.glGetAttribLocation(cameraProgram, "aTexCoord")
                uSTMatrixCamera = GLES20.glGetUniformLocation(cameraProgram, "uSTMatrix")
                uTextureOesCamera = GLES20.glGetUniformLocation(cameraProgram, "sTextureOES")

                GLES20.glUseProgram(overlayProgram)
                aPosOverlay = GLES20.glGetAttribLocation(overlayProgram, "aPosition")
                aTexOverlay = GLES20.glGetAttribLocation(overlayProgram, "aTexCoord")
                uTextureOverlay = GLES20.glGetUniformLocation(overlayProgram, "sTexture2D")
                GLES20.glUseProgram(0)
                GLES20.glViewport(0, 0, outputWidth, outputHeight)

                ready.countDown()
                renderLoop(
                    posBufferCamera!!,
                    texBufferCamera!!,
                    posBufferOverlay!!,
                    texBufferOverlay!!
                )
            } catch (t: Throwable) {
                initError = t
                Log.e(TAG, "GL init/render failed: ${t.message}", t)
                running = false
                ready.countDown()
            }
        }, "dashcam-gl").also { it.start() }

        if (!ready.await(5, java.util.concurrent.TimeUnit.SECONDS)) {
            running = false
            throw IllegalStateException("GL render thread init timed out")
        }
        initError?.let { throw it }
        if (cameraSurfaceTexture == null) {
            throw IllegalStateException("GL SurfaceTexture was not created")
        }
    }

    private fun renderLoop(
        posBufferCamera: java.nio.FloatBuffer,
        texBufferCamera: java.nio.FloatBuffer,
        posBufferOverlay: java.nio.FloatBuffer,
        texBufferOverlay: java.nio.FloatBuffer
    ) {
        // Ensure this thread owns the context for the whole loop.
        if (!EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) {
            Log.e(TAG, "eglMakeCurrent failed on render thread")
            return
        }
        val stMatrix = FloatArray(16)
        while (running) {
            var shouldRender: Boolean
            synchronized(frameLock) {
                while (!frameAvailable && running) {
                    try {
                        frameLock.wait(100)
                    } catch (_: InterruptedException) {
                        // ignore
                    }
                }
                shouldRender = frameAvailable
                frameAvailable = false
            }
            if (!shouldRender) continue

            val st = cameraSurfaceTexture ?: continue
            st.updateTexImage()
            st.getTransformMatrix(stMatrix)

            // Update OSD texture if needed.
            val osd = currentOsd.get()
            if (osd != null && osd.renderKey != lastOverlayKey) {
                drawOverlayBitmap(osd)
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, overlayTextureId)
                // Re-upload the whole bitmap; OSD 更新频率约 1Hz，不会成为瓶颈。
                GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, overlayBitmap, 0)
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
                lastOverlayKey = osd.renderKey
            }

            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

            // Camera background
            GLES20.glUseProgram(cameraProgram)
            GLES20.glUniformMatrix4fv(uSTMatrixCamera, 1, false, stMatrix, 0)
            posBufferCamera.position(0)
            GLES20.glVertexAttribPointer(aPosCamera, 2, GLES20.GL_FLOAT, false, 0, posBufferCamera)
            GLES20.glEnableVertexAttribArray(aPosCamera)
            texBufferCamera.position(0)
            GLES20.glVertexAttribPointer(aTexCamera, 2, GLES20.GL_FLOAT, false, 0, texBufferCamera)
            GLES20.glEnableVertexAttribArray(aTexCamera)

            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, externalTextureId)
            GLES20.glUniform1i(uTextureOesCamera, 0)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

            // Overlay
            GLES20.glUseProgram(overlayProgram)
            posBufferOverlay.position(0)
            GLES20.glVertexAttribPointer(aPosOverlay, 2, GLES20.GL_FLOAT, false, 0, posBufferOverlay)
            GLES20.glEnableVertexAttribArray(aPosOverlay)
            texBufferOverlay.position(0)
            GLES20.glVertexAttribPointer(aTexOverlay, 2, GLES20.GL_FLOAT, false, 0, texBufferOverlay)
            GLES20.glEnableVertexAttribArray(aTexOverlay)

            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, overlayTextureId)
            GLES20.glUniform1i(uTextureOverlay, 0)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

            eglSwap()
        }
    }

    private fun eglSwap() {
        EGL14.eglSwapBuffers(eglDisplay, eglSurface)
    }

    fun updateOsd(osd: OsdData) {
        currentOsd.set(osd)
    }

    private fun drawOverlayBitmap(osd: OsdData) {
        // Draw an upright horizontal bar for the *viewing* orientation, then rotate it onto
        // the buffer edge that becomes the bottom after MediaRecorder orientationHint.
        val viewBarWidth = if (overlayAlongWidth) outputWidth else outputHeight
        val viewBarHeight = if (overlayAlongWidth) overlayBitmap.height else overlayBitmap.width
        val temp = Bitmap.createBitmap(viewBarWidth, viewBarHeight, Bitmap.Config.ARGB_8888)
        val tempCanvas = Canvas(temp)
        val bgPaint = Paint().apply {
            color = Color.argb(120, 0, 0, 0)
            style = Paint.Style.FILL
        }
        tempCanvas.drawRect(0f, 0f, viewBarWidth.toFloat(), viewBarHeight.toFloat(), bgPaint)

        overlayPaint.typeface = android.graphics.Typeface.MONOSPACE
        overlayPaint.color = Color.WHITE
        val textSize = (viewBarHeight * 0.16f).coerceAtLeast(18f)
        overlayPaint.textSize = textSize
        val x = viewBarWidth * 0.03f
        var y = viewBarHeight * 0.22f
        val step = viewBarHeight * 0.20f
        val lines = listOf(
            osd.timeText,
            "速率: ${osd.speedText}",
            osd.locationText,
            "海拔: ${osd.altitudeText} m",
        )
        for (line in lines) {
            tempCanvas.drawText(line, x, y, overlayPaint)
            y += step
        }

        overlayBitmap.eraseColor(Color.TRANSPARENT)
        val c = Canvas(overlayBitmap)
        val matrix = Matrix()
        when (osdEdge) {
            OsdBufferEdge.BOTTOM -> Unit
            OsdBufferEdge.TOP -> {
                matrix.postRotate(180f)
                matrix.postTranslate(viewBarWidth.toFloat(), viewBarHeight.toFloat())
            }
            OsdBufferEdge.LEFT -> {
                // CCW 90° so player CW 90° leaves text upright on the bottom.
                matrix.postRotate(-90f)
                matrix.postTranslate(0f, viewBarWidth.toFloat())
            }
            OsdBufferEdge.RIGHT -> {
                matrix.postRotate(90f)
                matrix.postTranslate(viewBarHeight.toFloat(), 0f)
            }
        }
        c.drawBitmap(temp, matrix, null)
        temp.recycle()
    }

    private fun setupOverlayTexture() {
        val tex = IntArray(1)
        GLES20.glGenTextures(1, tex, 0)
        overlayTextureId = tex[0]
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, overlayTextureId)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

        // Initial upload
        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, overlayBitmap, 0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
    }

    private fun createExternalTexture(): Int {
        val tex = IntArray(1)
        GLES20.glGenTextures(1, tex, 0)
        val textureId = tex[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_MIN_FILTER,
            GLES20.GL_LINEAR
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_MAG_FILTER,
            GLES20.GL_LINEAR
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_WRAP_S,
            GLES20.GL_CLAMP_TO_EDGE
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_WRAP_T,
            GLES20.GL_CLAMP_TO_EDGE
        )
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)
        return textureId
    }

    private fun createCameraProgram(): Int {
        val vertex = """
            attribute vec2 aPosition;
            attribute vec2 aTexCoord;
            uniform mat4 uSTMatrix;
            varying vec2 vTexCoord;
            void main() {
                gl_Position = vec4(aPosition, 0.0, 1.0);
                vec4 st = uSTMatrix * vec4(aTexCoord, 0.0, 1.0);
                vTexCoord = st.xy;
            }
        """.trimIndent()
        val fragment = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            uniform samplerExternalOES sTextureOES;
            varying vec2 vTexCoord;
            void main() {
                gl_FragColor = texture2D(sTextureOES, vTexCoord);
            }
        """.trimIndent()
        return linkProgram(vertex, fragment)
    }

    private fun createOverlayProgram(): Int {
        val vertex = """
            attribute vec2 aPosition;
            attribute vec2 aTexCoord;
            varying vec2 vTexCoord;
            void main() {
                gl_Position = vec4(aPosition, 0.0, 1.0);
                vTexCoord = aTexCoord;
            }
        """.trimIndent()
        val fragment = """
            precision mediump float;
            uniform sampler2D sTexture2D;
            varying vec2 vTexCoord;
            void main() {
                vec4 c = texture2D(sTexture2D, vTexCoord);
                gl_FragColor = c;
            }
        """.trimIndent()
        return linkProgram(vertex, fragment)
    }

    private fun linkProgram(vertexSrc: String, fragmentSrc: String): Int {
        val vertex = loadShader(GLES20.GL_VERTEX_SHADER, vertexSrc)
        val fragment = loadShader(GLES20.GL_FRAGMENT_SHADER, fragmentSrc)
        val program = GLES20.glCreateProgram()
        GLES20.glAttachShader(program, vertex)
        GLES20.glAttachShader(program, fragment)
        GLES20.glLinkProgram(program)
        val linkStatus = IntArray(1)
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, linkStatus, 0)
        if (linkStatus[0] != GLES20.GL_TRUE) {
            val log = GLES20.glGetProgramInfoLog(program)
            Log.e(TAG, "Program link failed: $log")
            GLES20.glDeleteProgram(program)
            throw IllegalStateException("Program link failed")
        }
        return program
    }

    private fun loadShader(type: Int, src: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, src)
        GLES20.glCompileShader(shader)
        val compileStatus = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, compileStatus, 0)
        if (compileStatus[0] != GLES20.GL_TRUE) {
            val log = GLES20.glGetShaderInfoLog(shader)
            Log.e(TAG, "Shader compile failed: $log")
            GLES20.glDeleteShader(shader)
            throw IllegalStateException("Shader compile failed")
        }
        return shader
    }

    private fun chooseEglConfig(display: EGLDisplay): EGLConfig {
        val attribList = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL_RECORDABLE_ANDROID, 1,
            EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfig = IntArray(1)
        EGL14.eglChooseConfig(display, attribList, 0, configs, 0, 1, numConfig, 0)
        return configs[0] ?: throw IllegalStateException("No EGLConfig")
    }

    private fun createEglContext(display: EGLDisplay, config: EGLConfig): EGLContext {
        val attribList = intArrayOf(
            EGL14.EGL_CONTEXT_CLIENT_VERSION, 2,
            EGL14.EGL_NONE
        )
        return EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT, attribList, 0)
            ?: throw IllegalStateException("eglCreateContext failed")
    }

    private fun createEglWindowSurface(display: EGLDisplay, config: EGLConfig, surface: Surface): EGLSurface {
        val surfaceAttribs = intArrayOf(EGL14.EGL_NONE)
        return EGL14.eglCreateWindowSurface(display, config, surface, surfaceAttribs, 0)
            ?: throw IllegalStateException("eglCreateWindowSurface failed")
    }

    private fun createFloatBuffer(array: FloatArray): java.nio.FloatBuffer {
        val bb = java.nio.ByteBuffer.allocateDirect(array.size * 4)
            .order(java.nio.ByteOrder.nativeOrder())
        val fb = bb.asFloatBuffer()
        fb.put(array)
        return fb
    }

    fun stop() {
        running = false
        synchronized(frameLock) {
            frameLock.notifyAll()
        }
        try {
            renderThread?.join(1000)
        } catch (_: Throwable) {
        }
        try {
            EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            EGL14.eglDestroySurface(eglDisplay, eglSurface)
            eglSurface = EGL14.EGL_NO_SURFACE
            eglContext?.let { EGL14.eglDestroyContext(eglDisplay, it) }
            EGL14.eglReleaseThread()
            EGL14.eglTerminate(eglDisplay)
        } catch (_: Throwable) {
        }
        try {
            cameraSurfaceTexture?.release()
        } catch (_: Throwable) {
        }
        cameraSurfaceTexture = null
        outputSurface.release()
    }
}

