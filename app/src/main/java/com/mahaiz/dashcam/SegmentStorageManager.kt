package com.mahaiz.dashcam

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import android.content.ContentUris
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 分段文件的：
 * - 临时写入（MediaRecorder 需要绝对路径）
 * - 片段结束后复制到用户可见的 Movies/Dashcam（MediaStore）
 * - 循环删除（最旧优先，且跳过锁定文件）
 */
class SegmentStorageManager(
    private val context: Context,
    private val prefs: DashcamPrefs,
) {
    companion object {
        private const val TAG = "SegmentStorageManager"
        private const val TEMP_DIR_NAME = "dashcam_tmp_segments"
        private const val DEFAULT_SYSTEM_RESERVED_BYTES: Long = 5L * 1024L * 1024L * 1024L
    }

    // Use filesDir (not cacheDir) so incomplete segments survive process death for recovery.
    private val tempDirInternal: File =
        File(context.filesDir, TEMP_DIR_NAME).apply { if (!exists()) mkdirs() }

    fun tempDir(): File = tempDirInternal

    fun createTempFile(segmentKey: String): File {
        // 只用于临时写入，不直接暴露给用户；崩溃后由 SegmentRecovery 扫描修复。
        return File(tempDirInternal, "segment_$segmentKey.mp4")
    }

    fun metaFileForSegment(segmentKey: String): File {
        return File(tempDirInternal, "segment_$segmentKey.json")
    }

    fun writeSegmentMeta(meta: SegmentMeta) {
        SegmentMeta.write(metaFileForSegment(meta.segmentKey), meta)
    }

    fun fileNameForSegment(segmentKey: String, lens: LensId, resolutionMode: ResolutionMode): String {
        // dashcam_YYYYMMDD_HHMMSS_main_1080p.mp4
        val resolutionPart = resolutionMode.id
        return "dashcam_${segmentKey}_${lens.id}_${resolutionPart}.mp4"
    }

    fun segmentKeyFromFileName(displayName: String): String {
        val base = displayName.removeSuffix(".mp4")
        val parts = base.split("_")
        return if (parts.size >= 4 && parts[0] == "dashcam") {
            "${parts[1]}_${parts[2]}"
        } else base
    }

    /**
     * 把临时文件复制到 MediaStore，并返回最终 Uri。
     *
     * 注意：网络失败/定位失败必须“不影响录像”。复制失败则跳过并记录日志。
     */
    fun copyTempToMediaStore(
        tempFile: File,
        displayName: String,
    ): Uri? {
        if (!tempFile.exists()) return null
        try {
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, displayName)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/Dashcam")
                if (Build.VERSION.SDK_INT >= 29) {
                    put(MediaStore.Video.Media.IS_PENDING, 1)
                }
            }

            val uri = context.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                ?: return null

            context.contentResolver.openOutputStream(uri)?.use { out ->
                FileInputStream(tempFile).use { input ->
                    input.copyTo(out)
                    out.flush()
                }
            } ?: return null

            if (Build.VERSION.SDK_INT >= 29) {
                values.clear()
                values.put(MediaStore.Video.Media.IS_PENDING, 0)
                context.contentResolver.update(uri, values, null, null)
            }

            // 临时文件清理（含 sidecar）
            tempFile.delete()
            val keyGuess = tempFile.name
                .removePrefix("segment_")
                .removeSuffix(".mp4")
                .removeSuffix("_repaired")
            metaFileForSegment(keyGuess).delete()
            return uri
        } catch (t: Throwable) {
            Log.w(TAG, "copyTempToMediaStore failed: ${t.message}")
            return null
        }
    }

    /**
     * Finalize a just-closed temp segment: repair if needed, then publish to MediaStore.
     */
    fun finalizeSegmentToMediaStore(
        tempFile: File,
        displayName: String,
        meta: SegmentMeta?,
    ): Uri? {
        val repaired = Mp4Repair.repairIfNeeded(tempFile, meta)
        Log.i(TAG, "finalize ${tempFile.name}: ${repaired.message}")
        val playable = repaired.playableFile ?: return null
        val uri = copyTempToMediaStore(playable, displayName)
        if (uri != null && playable != tempFile) {
            tempFile.delete()
        }
        return uri
    }

    /**
     * 循环删除策略：最旧优先；锁定文件永不删除。
     *
     * @return true：满足容量约束，可继续录像；false：无法腾出空间，应停止录像并通知用户。
     */
    fun ensureSpaceOrStop(): Boolean {
        val limitGb = prefs.folderLimitGb.coerceAtLeast(1L)
        val folderLimitBytes = limitGb * 1024L * 1024L * 1024L
        val reservedBytes = DEFAULT_SYSTEM_RESERVED_BYTES

        while (true) {
            val stats = getFolderStats()
            val available = getExternalAvailableBytes()

            if (stats.folderBytes <= folderLimitBytes && available >= reservedBytes) {
                return true
            }

            val oldest = stats.oldestUnlockedToDelete(prefs.lockedSegments) ?: return false
            Log.i(TAG, "Deleting old unlocked segment: ${oldest.displayName}")
            val ok = context.contentResolver.delete(oldest.uri, null, null) > 0
            if (!ok) return false
        }
    }

    private data class FolderStats(
        val folderBytes: Long,
        val items: List<DashcamItem>,
    ) {
        fun oldestUnlockedToDelete(lockedKeys: Set<String>): DashcamItem? {
            return items
                .filter { !lockedKeys.contains(it.segmentKey) }
                .minByOrNull { it.startTimeMs }
        }
    }

    private data class DashcamItem(
        val uri: Uri,
        val displayName: String,
        val size: Long,
        val segmentKey: String,
        val startTimeMs: Long,
    )

    private fun getFolderStats(): FolderStats {
        val lockedKeys = prefs.lockedSegments
        val projection = arrayOf(
            MediaStore.Video.Media._ID,
            MediaStore.Video.Media.DISPLAY_NAME,
            MediaStore.Video.Media.SIZE,
        )
        val selection = "${MediaStore.Video.Media.DISPLAY_NAME} LIKE ?"
        val selectionArgs = arrayOf("dashcam_%")

        val items = mutableListOf<DashcamItem>()
        var sumBytes = 0L
        val cr = context.contentResolver
        cr.query(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, projection, selection, selectionArgs, null)
            ?.use { cursor ->
                val idIdx = cursor.getColumnIndexOrThrow(MediaStore.Video.Media._ID)
                val nameIdx = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DISPLAY_NAME)
                val sizeIdx = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.SIZE)

                while (cursor.moveToNext()) {
                    val id = cursor.getLong(idIdx)
                    val name = cursor.getString(nameIdx) ?: continue
                    val size = cursor.getLong(sizeIdx)
                    val uri = ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, id)
                    val segmentKey = segmentKeyFromFileName(name)
                    val startTimeMs = parseSegmentKeyToTimeMs(segmentKey)
                    items.add(DashcamItem(uri, name, size, segmentKey, startTimeMs))
                    sumBytes += size
                }
            }
        return FolderStats(sumBytes, items)
    }

    private fun parseSegmentKeyToTimeMs(segmentKey: String): Long {
        // YYYYMMDD_HHMMSS
        return try {
            val parts = segmentKey.split("_")
            if (parts.size != 2) return Long.MAX_VALUE
            val dt = parts[0] + parts[1]
            val sdf = SimpleDateFormat("yyyyMMddHHmmss", Locale.US)
            sdf.parse(dt)?.time ?: Long.MAX_VALUE
        } catch (_: Throwable) {
            Long.MAX_VALUE
        }
    }

    private fun getExternalAvailableBytes(): Long {
        val path = Environment.getExternalStorageDirectory().absolutePath
        val stat = android.os.StatFs(path)
        return stat.availableBytes
    }
}

