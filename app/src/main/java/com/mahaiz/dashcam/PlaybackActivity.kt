package com.mahaiz.dashcam

import android.content.ContentResolver
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import android.content.ContentUris
import android.widget.ArrayAdapter
import android.widget.ListView
import android.widget.Button
import android.widget.Toast
import android.widget.VideoView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity

class PlaybackActivity : AppCompatActivity() {
    private lateinit var listView: ListView
    private lateinit var videoView: VideoView
    private lateinit var shareButton: Button
    private lateinit var deleteButton: Button
    private lateinit var unlockButton: Button

    private val prefs by lazy { DashcamPrefs(this) }
    private val files = mutableListOf<DashcamVideoItem>()
    private var currentSelected: DashcamVideoItem? = null

    data class DashcamVideoItem(
        val uri: Uri,
        val displayName: String,
        val segmentKey: String,
        val locked: Boolean
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_playback)

        listView = findViewById(R.id.videoList)
        videoView = findViewById(R.id.videoView)
        shareButton = findViewById(R.id.shareButton)
        deleteButton = findViewById(R.id.deleteButton)
        unlockButton = findViewById(R.id.unlockButton)

        loadVideos()

        shareButton.setOnClickListener {
            currentSelected?.let { item ->
                shareVideo(item.uri)
            } ?: toast("未选择视频")
        }

        deleteButton.setOnClickListener {
            currentSelected?.let { item ->
                if (item.locked) {
                    toast("已锁定文件不能直接删除")
                } else {
                    confirmDelete(item)
                }
            } ?: toast("未选择视频")
        }

        unlockButton.setOnClickListener {
            currentSelected?.let { item ->
                if (!item.locked) {
                    toast("当前文件未锁定")
                    return@setOnClickListener
                }
                unlockSegment(item.segmentKey)
            } ?: toast("未选择视频")
        }
    }

    override fun onResume() {
        super.onResume()
        loadVideos()
    }

    private fun loadVideos() {
        files.clear()
        val locked = prefs.lockedSegments

        val projection = arrayOf(
            MediaStore.Video.Media._ID,
            MediaStore.Video.Media.DISPLAY_NAME
        )

        val selection = "${MediaStore.Video.Media.DISPLAY_NAME} LIKE ?"
        val selectionArgs = arrayOf("dashcam_%")

        val sortOrder = "${MediaStore.Video.Media.DATE_ADDED} DESC"

        val cr = contentResolver
        cr.query(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, projection, selection, selectionArgs, sortOrder)
            ?.use { cursor ->
                val idIdx = cursor.getColumnIndexOrThrow(MediaStore.Video.Media._ID)
                val nameIdx = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DISPLAY_NAME)
                while (cursor.moveToNext()) {
                    val id = cursor.getLong(idIdx)
                    val name = cursor.getString(nameIdx)
                    val uri = ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, id)
                    val segmentKey = parseSegmentKey(name)
                    val isLocked = locked.contains(segmentKey)
                    files.add(DashcamVideoItem(uri, name, segmentKey, isLocked))
                }
            }

        val labels = files.map { item ->
            if (item.locked) "[锁定] ${item.displayName}" else item.displayName
        }
        val adapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, labels)
        listView.adapter = adapter
        listView.setOnItemClickListener { _, _, position, _ ->
            if (position !in files.indices) return@setOnItemClickListener
            currentSelected = files[position]
            playSelected()
        }
        currentSelected = null
        videoView.stopPlayback()
    }

    private fun playSelected() {
        val item = currentSelected ?: return
        videoView.setVideoURI(item.uri)
        videoView.start()
    }

    private fun shareVideo(uri: Uri) {
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "video/mp4"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(intent, "分享视频"))
    }

    private fun confirmDelete(item: DashcamVideoItem) {
        AlertDialog.Builder(this)
            .setMessage(getString(R.string.confirm_delete))
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val deleted = contentResolver.delete(item.uri, null, null) > 0
                if (deleted) {
                    toast("已删除")
                } else {
                    toast("删除失败")
                }
                loadVideos()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun unlockSegment(segmentKey: String) {
        val set = prefs.lockedSegments
        set.remove(segmentKey)
        prefs.lockedSegments = set
        Toast.makeText(this, "已解锁", Toast.LENGTH_SHORT).show()
        loadVideos()
    }

    private fun parseSegmentKey(displayName: String): String {
        // dashcam_YYYYMMDD_HHMMSS_main_1080p.mp4
        val base = displayName.removeSuffix(".mp4")
        val parts = base.split("_")
        return if (parts.size >= 3) "${parts[1]}_${parts[2]}" else base
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }
}

