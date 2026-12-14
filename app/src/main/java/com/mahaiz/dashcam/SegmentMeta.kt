package com.mahaiz.dashcam

import org.json.JSONObject
import java.io.File

/**
 * Sidecar metadata for a temp segment — used after crash to repair missing moov.
 */
data class SegmentMeta(
    val segmentKey: String,
    val lensId: String,
    val resolutionId: String,
    val width: Int,
    val height: Int,
    val fps: Int = 30,
    val videoCodec: String, // "hevc" | "avc"
    val hasAudio: Boolean,
    val startedAtMs: Long,
) {
    fun toJson(): String = JSONObject().apply {
        put("segmentKey", segmentKey)
        put("lensId", lensId)
        put("resolutionId", resolutionId)
        put("width", width)
        put("height", height)
        put("fps", fps)
        put("videoCodec", videoCodec)
        put("hasAudio", hasAudio)
        put("startedAtMs", startedAtMs)
    }.toString()

    companion object {
        fun fromJson(raw: String): SegmentMeta? = try {
            val o = JSONObject(raw)
            SegmentMeta(
                segmentKey = o.getString("segmentKey"),
                lensId = o.getString("lensId"),
                resolutionId = o.getString("resolutionId"),
                width = o.getInt("width"),
                height = o.getInt("height"),
                fps = o.optInt("fps", 30),
                videoCodec = o.getString("videoCodec"),
                hasAudio = o.optBoolean("hasAudio", false),
                startedAtMs = o.optLong("startedAtMs", 0L),
            )
        } catch (_: Throwable) {
            null
        }

        fun read(file: File): SegmentMeta? {
            if (!file.exists()) return null
            return fromJson(file.readText())
        }

        fun write(file: File, meta: SegmentMeta) {
            file.parentFile?.mkdirs()
            file.writeText(meta.toJson())
        }
    }
}
