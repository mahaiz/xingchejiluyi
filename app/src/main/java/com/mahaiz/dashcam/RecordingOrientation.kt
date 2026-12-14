package com.mahaiz.dashcam

import android.content.Context
import android.content.pm.ActivityInfo
import android.hardware.camera2.CameraCharacteristics
import android.view.Surface
import android.view.WindowManager

/**
 * Screen-lock mode + MediaRecorder orientation hint helpers.
 *
 * Bug D: [setOrientationHint] must combine [CameraCharacteristics.SENSOR_ORIENTATION]
 * with the current display rotation; a hard-coded 0 leaves MP4s without a usable rotation tag.
 */
enum class OrientationMode(val id: String) {
    AUTO("auto"),
    PORTRAIT("portrait"),
    LANDSCAPE("landscape");

    fun next(): OrientationMode = when (this) {
        AUTO -> PORTRAIT
        PORTRAIT -> LANDSCAPE
        LANDSCAPE -> AUTO
    }

    fun toScreenOrientation(): Int = when (this) {
        AUTO -> ActivityInfo.SCREEN_ORIENTATION_FULL_USER
        PORTRAIT -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        LANDSCAPE -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
    }

    companion object {
        fun fromId(id: String): OrientationMode =
            values().firstOrNull { it.id == id } ?: AUTO
    }
}

object RecordingOrientation {
    /** Display rotation in degrees: 0 / 90 / 180 / 270. */
    fun displayRotationDegrees(context: Context): Int {
        val rotation = if (android.os.Build.VERSION.SDK_INT >= 30) {
            context.display.rotation
        } else {
            @Suppress("DEPRECATION")
            (context.getSystemService(Context.WINDOW_SERVICE) as WindowManager).defaultDisplay.rotation
        }
        return when (rotation) {
            Surface.ROTATION_0 -> 0
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
    }

    fun isLandscape(displayDegrees: Int): Boolean =
        displayDegrees == 90 || displayDegrees == 270

    /**
     * Standard Camera2 / MediaRecorder orientation hint (degrees clockwise).
     * Players rotate the stored frames by this amount for upright playback.
     */
    fun mediaOrientationHint(
        characteristics: CameraCharacteristics,
        displayDegrees: Int,
    ): Int {
        val sensorOrientation =
            characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
        val facing = characteristics.get(CameraCharacteristics.LENS_FACING)
        return if (facing == CameraCharacteristics.LENS_FACING_FRONT) {
            (sensorOrientation + displayDegrees) % 360
        } else {
            (sensorOrientation - displayDegrees + 360) % 360
        }
    }

    /**
     * Which edge of the landscape encode buffer should hold the OSD bar so that after the
     * player applies [orientationHint] clockwise, the bar sits at the bottom of the view.
     */
    fun osdBufferEdge(orientationHint: Int): OsdBufferEdge = when ((orientationHint % 360 + 360) % 360) {
        90 -> OsdBufferEdge.LEFT
        180 -> OsdBufferEdge.TOP
        270 -> OsdBufferEdge.RIGHT
        else -> OsdBufferEdge.BOTTOM
    }
}

enum class OsdBufferEdge {
    BOTTOM,
    TOP,
    LEFT,
    RIGHT,
}
