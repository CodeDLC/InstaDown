package com.example.data

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "downloads")
data class DownloadItem(
    @PrimaryKey(autoGenerate = true) val id: Int = 0,
    val title: String,
    val originalUrl: String,
    val downloadUrl: String,
    val localUri: String?,
    val fileType: String, // "video", "photo", "audio", "unknown"
    val fileSize: Long,
    val timestamp: Long = System.currentTimeMillis(),
    val status: String, // "pending", "downloading", "success", "failed"
    val downloadId: Long? = null // Mapped to Android's DownloadManager ID
)
