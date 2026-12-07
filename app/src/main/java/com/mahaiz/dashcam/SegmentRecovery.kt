package com.mahaiz.dashcam

import android.content.Context
import android.util.Log
import java.io.File

/**
 * On app/service start: scan durable temp segments, repair missing-moov MP4s,
 * and publish recovered files into MediaStore so they appear in playback.
 */
class SegmentRecovery(
    private val context: Context,
    private val prefs: DashcamPrefs,
) {
    companion object {
        private const val TAG = "SegmentRecovery"
    }

    private val storage = SegmentStorageManager(context, prefs)

    data class Summary(
        val scanned: Int,
        val alreadyPlayable: Int,
        val repaired: Int,
        val published: Int,
        val failed: Int,
    )

    fun scanAndRecover(): Summary {
        val dir = storage.tempDir()
        if (!dir.exists()) {
            return Summary(0, 0, 0, 0, 0)
        }

        var scanned = 0
        var already = 0
        var repaired = 0
        var published = 0
        var failed = 0

        val mp4s = dir.listFiles { f ->
            f.isFile && f.name.startsWith("segment_") && f.name.endsWith(".mp4") &&
                !f.name.contains("_repaired")
        }?.sortedBy { it.name } ?: emptyList()

        for (mp4 in mp4s) {
            scanned++
            val key = mp4.name.removePrefix("segment_").removeSuffix(".mp4")
            val metaFile = storage.metaFileForSegment(key)
            val meta = SegmentMeta.read(metaFile)

            val result = Mp4Repair.repairIfNeeded(mp4, meta)
            Log.i(TAG, "recover ${mp4.name}: ${result.message}")

            val candidate = result.playableFile
            if (candidate == null) {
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
                // Clean original incomplete + sidecar after successful publish.
                if (candidate != mp4) {
                    mp4.delete()
                }
                metaFile.delete()
                // If repair wrote a sibling and copy deleted the candidate, we're done.
            } else {
                failed++
            }
        }

        // Also attempt orphan repaired files left from a previous crash mid-publish.
        dir.listFiles { f -> f.isFile && f.name.endsWith("_repaired.mp4") }?.forEach { repairedFile ->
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

        Log.i(TAG, "scan done scanned=$scanned already=$already repaired=$repaired published=$published failed=$failed")
        return Summary(scanned, already, repaired, published, failed)
    }
}
