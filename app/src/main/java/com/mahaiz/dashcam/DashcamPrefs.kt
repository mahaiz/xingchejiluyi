package com.mahaiz.dashcam

import android.content.Context
import android.content.SharedPreferences

class DashcamPrefs(context: Context) {
    private val prefs: SharedPreferences =
        context.getSharedPreferences("dashcam_prefs", Context.MODE_PRIVATE)

    var autoStartOnPlug: Boolean
        get() = prefs.getBoolean(KEY_AUTO_START_ON_PLUG, true)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_START_ON_PLUG, value).apply()

    var silent: Boolean
        get() = prefs.getBoolean(KEY_SILENT, false)
        set(value) = prefs.edit().putBoolean(KEY_SILENT, value).apply()

    var folderLimitGb: Long
        get() = prefs.getLong(KEY_FOLDER_LIMIT_GB, DEFAULT_FOLDER_LIMIT_GB)
        set(value) = prefs.edit().putLong(KEY_FOLDER_LIMIT_GB, value).apply()

    var amapApiKey: String
        get() = prefs.getString(KEY_AMAP_API_KEY, "") ?: ""
        set(value) = prefs.edit().putString(KEY_AMAP_API_KEY, value).apply()

    var resolutionMode: ResolutionMode
        get() {
            val raw = prefs.getString(KEY_RESOLUTION_MODE, ResolutionMode.F1080.id) ?: ResolutionMode.F1080.id
            return ResolutionMode.fromId(raw)
        }
        set(value) = prefs.edit().putString(KEY_RESOLUTION_MODE, value.id).apply()

    var lockedSegments: MutableSet<String>
        get() = prefs.getStringSet(KEY_LOCKED_SEGMENTS, emptySet())?.toMutableSet() ?: mutableSetOf()
        set(value) = prefs.edit().putStringSet(KEY_LOCKED_SEGMENTS, value).apply()

    var lastStopReason: StopReason
        get() {
            val raw = prefs.getString(KEY_LAST_STOP_REASON, StopReason.UNEXPECTED.id) ?: StopReason.UNEXPECTED.id
            return StopReason.fromId(raw)
        }
        set(value) = prefs.edit().putString(KEY_LAST_STOP_REASON, value.id).apply()

    var lastWasRecordingActive: Boolean
        get() = prefs.getBoolean(KEY_LAST_WAS_RECORDING_ACTIVE, false)
        set(value) = prefs.edit().putBoolean(KEY_LAST_WAS_RECORDING_ACTIVE, value).apply()

    var hasShownFirstGuide: Boolean
        get() = prefs.getBoolean(KEY_HAS_SHOWN_FIRST_GUIDE, false)
        set(value) = prefs.edit().putBoolean(KEY_HAS_SHOWN_FIRST_GUIDE, value).apply()

    /** AUTO follows the phone; PORTRAIT / LANDSCAPE lock the activity. */
    var orientationMode: OrientationMode
        get() {
            val raw = prefs.getString(KEY_ORIENTATION_MODE, OrientationMode.AUTO.id)
                ?: OrientationMode.AUTO.id
            return OrientationMode.fromId(raw)
        }
        set(value) = prefs.edit().putString(KEY_ORIENTATION_MODE, value.id).apply()

    fun clearLastStopReason() {
        prefs.edit().remove(KEY_LAST_STOP_REASON).apply()
    }

    companion object {
        private const val KEY_AUTO_START_ON_PLUG = "auto_start_on_plug"
        private const val KEY_SILENT = "silent"
        private const val KEY_FOLDER_LIMIT_GB = "folder_limit_gb"
        private const val KEY_AMAP_API_KEY = "amap_api_key"
        private const val KEY_RESOLUTION_MODE = "resolution_mode"
        private const val KEY_LOCKED_SEGMENTS = "locked_segments"

        private const val KEY_LAST_STOP_REASON = "last_stop_reason"
        private const val KEY_LAST_WAS_RECORDING_ACTIVE = "last_was_recording_active"
        private const val KEY_HAS_SHOWN_FIRST_GUIDE = "has_shown_first_guide"
        private const val KEY_ORIENTATION_MODE = "orientation_mode"

        private const val DEFAULT_FOLDER_LIMIT_GB: Long = 20L
    }
}

enum class ResolutionMode(val id: String, val width: Int, val height: Int) {
    F1080("1080p", 1920, 1080),
    F4K("4k", 3840, 2160);

    companion object {
        fun fromId(id: String): ResolutionMode = values().firstOrNull { it.id == id } ?: F1080
    }
}

enum class StopReason(val id: String) {
    USER("user"),
    LOW_BATTERY("low_battery"),
    FOLDER_FULL("folder_full"),
    POWER_DISCONNECTED("power_disconnected"),
    OVERHEAT("overheat"),
    SYSTEM_ERROR("system_error"),
    UNEXPECTED("unexpected");

    companion object {
        fun fromId(id: String): StopReason = values().firstOrNull { it.id == id } ?: UNEXPECTED
    }
}

