package com.mahaiz.dashcam

import android.content.Context
import android.media.MediaMetadataRetriever
import android.util.Log
import java.io.File

/**
 * On app/service start: scan durable temp segments, repair missing-moov MP4s,
 * and publish recovered files into MediaStore so they appear in playback.
 *
 * Strict gates: do not claim "published" for empty/tiny crash leftovers.
 */
class SegmentRecovery(
    private val context: Context,
    private val prefs: DashcamPrefs,
) {
    companion object {
        private const val TAG = "SegmentRecovery"
        private const val MIN_BYTES = 64L * 1024L
        private const val MIN_DURATION_MS = 800L
    }

    private val storage = SegmentStorageManager(context, prefs)

    data class Summary(
        val scanned: Int,
        val alreadyPlayable: Int,
        val repaired: Int,
        val published: Int,
        val failed: Int,
        val skipped: Int,
    )

    fun scanAndRecover(): Summary {
        val dir = storage.tempDir()
        if (!dir.exists()) {
            return Summary(0, 0, 0, 0, 0, 0)
        }

        var scanned = 0
        var already = 0
        var repaired = 0
        var published = 0
        var failed = 0
        var skipped = 0

        val mp4s = dir.listFiles { f ->
            f.isFile && f.name.startsWith("segment_") && f.name.endsWith(".mp4") &&
                !f.name.contains("_repaired")
        }?.sortedBy { it.name } ?: emptyList()

        for (mp4 in mp4s) {
            scanned++
            if (!isRecoverableCandidate(mp4)) {
                Log.i(TAG, "skip tiny/invalid leftover ${mp4.name} size=${mp4.length()}")
                skipped++
                // Remove obvious crash leftovers so they don't keep triggering toasts.
                if (mp4.length() < MIN_BYTES) {
                    mp4.delete()
                    storage.metaFileForSegment(
                        mp4.name.removePrefix("segment_").removeSuffix(".mp4")
                    ).delete()
                }
                continue
            }

            val key = mp4.name.removePrefix("segment_").removeSuffix(".mp4")
            val metaFile = storage.metaFileForSegment(key)
            val meta = SegmentMeta.read(metaFile)

            val result = Mp4Repair.repairIfNeeded(mp4, meta)
            Log.i(TAG, "recover ${mp4.name}: ${result.message}")

            val candidate = result.playableFile
            if (candidate == null || !isRecoverableCandidate(candidate)) {
                failed++
                continue
            }
            if (result.repaired) repaired++ else already++

            val lens = meta?.lensId?.let { id -> LensId.values().firstOrNull { it.id == id } } ?: LensId.MAIN
            val res = meta?.resolutionId?.let { ResolutionMode.fromId(it) } ?: prefs.resolutionMode
            val displayName = storage.fileNameForSegment(key, lens, res)

            val uri = storage.copyTempToMediaStore(candidate, displayName)
            if (uri != null) {
                published++
                if (candidate != mp4) {
                    mp4.delete()
                }
                metaFile.delete()
            } else {
                failed++
            }
        }

        dir.listFiles { f -> f.isFile && f.name.endsWith("_repaired.mp4") }?.forEach { repairedFile ->
            if (!isRecoverableCandidate(repairedFile)) {
                repairedFile.delete()
                skipped++
                return@forEach
            }
            if (Mp4Repair.isPlayable(repairedFile)) {
                val key = repairedFile.name
                    .removePrefix("segment_")
                    .removeSuffix("_repaired.mp4")
                val meta = SegmentMeta.read(storage.metaFileForSegment(key))
                val lens = meta?.lensId?.let { id -> LensId.values().firstOrNull { it.id == id } } ?: LensId.MAIN
                val res = meta?.resolutionId?.let { ResolutionMode.fromId(it) } ?: prefs.resolutionMode
                val displayName = storage.fileNameForSegment(key, lens, res)
                if (storage.copyTempToMediaStore(repairedFile, displayName) != null) {
                    published++
                    storage.metaFileForSegment(key).delete()
                }
            }
        }

        Log.i(
            TAG,
            "scan done scanned=$scanned already=$already repaired=$repaired published=$published failed=$failed skipped=$skipped"
        )
        return Summary(scanned, already, repaired, published, failed, skipped)
    }

    private fun isRecoverableCandidate(file: File): Boolean {
        if (!file.exists() || file.length() < MIN_BYTES) return false
        // Playable files must have a real duration; otherwise they are crash leftovers.
        if (Mp4Repair.isPlayable(file)) {
            return durationMs(file) >= MIN_DURATION_MS
        }
        // Large but not playable → allow moov repair attempt.
        return true
    }

    private fun durationMs(file: File): Long {
        return try {
            val retriever = MediaMetadataRetriever()
            retriever.setDataSource(file.absolutePath)
            val duration = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull() ?: 0L
            retriever.release()
            duration
        } catch (_: Throwable) {
            0L
        }
    }
}
