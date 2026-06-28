package com.example.ui

import android.app.DownloadManager
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.util.Patterns
import android.webkit.MimeTypeMap
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.DownloadItem
import com.example.data.DownloadRepository
import com.example.data.api.CobaltApi
import com.example.data.api.CobaltPickerItem
import com.example.data.api.CobaltRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

sealed class DownloadUiState {
    object Idle : DownloadUiState()
    object Checking : DownloadUiState()
    object Fetching : DownloadUiState()
    data class Downloading(val progress: Int) : DownloadUiState()
    object Success : DownloadUiState()
    data class Error(val message: String) : DownloadUiState()
}

class DownloadViewModel(
    private val context: Context,
    private val repository: DownloadRepository
) : ViewModel() {

    // Expose all downloaded items
    val downloads: StateFlow<List<DownloadItem>> = repository.allDownloads
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = emptyList()
        )

    // Track active downloads for polling
    val activeTrackedDownloads: StateFlow<List<DownloadItem>> = downloads
        .map { list -> list.filter { it.status == "downloading" && it.downloadId != null } }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = emptyList()
        )

    private val _uiState = MutableStateFlow<DownloadUiState>(DownloadUiState.Idle)
    val uiState: StateFlow<DownloadUiState> = _uiState.asStateFlow()

    private val _pickerItems = MutableStateFlow<List<CobaltPickerItem>?>(null)
    val pickerItems: StateFlow<List<CobaltPickerItem>?> = _pickerItems.asStateFlow()

    private val _originalUrl = MutableStateFlow("")
    val originalUrl: StateFlow<String> = _originalUrl.asStateFlow()

    init {
        startProgressPolling()
    }

    fun clearPicker() {
        _pickerItems.value = null
        _originalUrl.value = ""
    }

    fun checkClipboardAndDownload() {
        viewModelScope.launch {
            _uiState.value = DownloadUiState.Checking
            delay(500) // Visual smooth transitions

            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clipData = clipboard.primaryClip
            val clipboardText = if (clipData != null && clipData.itemCount > 0) {
                clipData.getItemAt(0).text?.toString()?.trim()
            } else null

            if (clipboardText.isNullOrEmpty()) {
                _uiState.value = DownloadUiState.Error("Clipboard is empty. Copy a link first!")
                resetToIdleAfterDelay()
                return@launch
            }

            if (!isValidUrl(clipboardText)) {
                _uiState.value = DownloadUiState.Error("No valid link found in clipboard: $clipboardText")
                resetToIdleAfterDelay()
                return@launch
            }

            processUrl(clipboardText)
        }
    }

    fun processManualUrl(url: String) {
        viewModelScope.launch {
            if (url.trim().isEmpty() || !isValidUrl(url.trim())) {
                _uiState.value = DownloadUiState.Error("Please enter a valid URL link.")
                resetToIdleAfterDelay()
                return@launch
            }
            processUrl(url.trim())
        }
    }

    private suspend fun processUrl(url: String) {
        _uiState.value = DownloadUiState.Fetching
        _originalUrl.value = url

        // 1. Check if it's a direct file URL
        if (isDirectFileUrl(url)) {
            val fileType = guessFileTypeFromUrl(url)
            val title = "Direct Media"
            enqueueDownload(url, url, title, fileType)
            _uiState.value = DownloadUiState.Success
            resetToIdleAfterDelay()
            return
        }

        // 2. Resolve via Cobalt API
        try {
            val response = withContext(Dispatchers.IO) {
                CobaltApi.service.resolveLink(CobaltRequest(url = url))
            }

            when (response.status) {
                "redirect", "stream", "tunnel" -> {
                    val downloadUrl = response.url
                    if (!downloadUrl.isNullOrEmpty()) {
                        val fileType = guessFileTypeFromUrl(downloadUrl)
                        val host = Uri.parse(url).host?.replace("www.", "") ?: "social"
                        val title = "$host Post"
                        enqueueDownload(downloadUrl, url, title, fileType)
                        _uiState.value = DownloadUiState.Success
                        resetToIdleAfterDelay()
                    } else {
                        _uiState.value = DownloadUiState.Error("Could not resolve download link.")
                        resetToIdleAfterDelay()
                    }
                }
                "picker" -> {
                    if (!response.picker.isNullOrEmpty()) {
                        _pickerItems.value = response.picker
                        _uiState.value = DownloadUiState.Idle
                    } else {
                        _uiState.value = DownloadUiState.Error("Could not find media in this post.")
                        resetToIdleAfterDelay()
                    }
                }
                "error" -> {
                    val code = response.error?.code ?: "unknown_error"
                    _uiState.value = DownloadUiState.Error("Service error: $code")
                    resetToIdleAfterDelay()
                }
                else -> {
                    _uiState.value = DownloadUiState.Error("Unsupported link or format.")
                    resetToIdleAfterDelay()
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
            _uiState.value = DownloadUiState.Error("Network error: ${e.localizedMessage ?: "Failed to connect"}")
            resetToIdleAfterDelay()
        }
    }

    fun downloadPickerItem(pickerItem: CobaltPickerItem) {
        viewModelScope.launch {
            val mediaUrl = pickerItem.url
            val type = pickerItem.type ?: "photo"
            val title = "Gallery Media"
            enqueueDownload(mediaUrl, _originalUrl.value, title, type)
            _uiState.value = DownloadUiState.Success
            resetToIdleAfterDelay()
        }
    }

    fun downloadAllPickerItems() {
        viewModelScope.launch {
            val items = _pickerItems.value ?: return@launch
            for ((index, item) in items.withIndex()) {
                val mediaUrl = item.url
                val type = item.type ?: "photo"
                val title = "Gallery Media ${index + 1}"
                enqueueDownload(mediaUrl, _originalUrl.value, title, type)
            }
            _pickerItems.value = null
            _uiState.value = DownloadUiState.Success
            resetToIdleAfterDelay()
        }
    }

    private suspend fun enqueueDownload(
        downloadUrl: String,
        originalUrl: String,
        title: String,
        fileType: String
    ) {
        withContext(Dispatchers.IO) {
            val uri = Uri.parse(downloadUrl)

            val fileExtension = MimeTypeMap.getFileExtensionFromUrl(downloadUrl) ?: when (fileType) {
                "video" -> "mp4"
                "photo", "image" -> "jpg"
                "audio" -> "mp3"
                else -> "bin"
            }

            val extension = if (fileExtension.isEmpty()) {
                when (fileType) {
                    "video" -> "mp4"
                    "photo", "image" -> "jpg"
                    "audio" -> "mp3"
                    else -> "bin"
                }
            } else fileExtension

            // Choose destination directory based on media type for instant gallery appearance
            val destinationDir = when (fileType) {
                "video" -> Environment.DIRECTORY_MOVIES
                "photo", "image" -> Environment.DIRECTORY_PICTURES
                "audio" -> Environment.DIRECTORY_MUSIC
                else -> Environment.DIRECTORY_DOWNLOADS
            }

            val cleanHost = Uri.parse(originalUrl).host?.replace("www.", "")?.replace(".com", "") ?: "media"
            val filename = "Grab_${cleanHost}_${System.currentTimeMillis()}.$extension"

            val downloadManager = context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
            val request = DownloadManager.Request(uri)
                .setTitle(title)
                .setDescription(originalUrl)
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                .setDestinationInExternalPublicDir(destinationDir, filename)
                .setAllowedOverMetered(true)
                .setAllowedOverRoaming(true)

            val downloadId = downloadManager.enqueue(request)

            // Insert into local history Room Database
            repository.insertDownload(
                DownloadItem(
                    title = title,
                    originalUrl = originalUrl,
                    downloadUrl = downloadUrl,
                    localUri = null,
                    fileType = fileType,
                    fileSize = 0L,
                    status = "downloading",
                    downloadId = downloadId
                )
            )
        }
    }

    fun deleteHistoryItem(item: DownloadItem) {
        viewModelScope.launch {
            repository.deleteDownloadById(item.id)
        }
    }

    private fun startProgressPolling() {
        viewModelScope.launch(Dispatchers.IO) {
            while (true) {
                val activeList = activeTrackedDownloads.value
                if (activeList.isNotEmpty()) {
                    val downloadManager = context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
                    for (item in activeList) {
                        val dId = item.downloadId ?: continue
                        val query = DownloadManager.Query().setFilterById(dId)
                        val cursor = downloadManager.query(query)
                        if (cursor != null) {
                            if (cursor.moveToFirst()) {
                                val statusCol = cursor.getColumnIndex(DownloadManager.COLUMN_STATUS)
                                if (statusCol >= 0) {
                                    val status = cursor.getInt(statusCol)
                                    when (status) {
                                        DownloadManager.STATUS_SUCCESSFUL -> {
                                            val uriCol = cursor.getColumnIndex(DownloadManager.COLUMN_LOCAL_URI)
                                            val localUri = if (uriCol >= 0) cursor.getString(uriCol) else null
                                            
                                            val sizeCol = cursor.getColumnIndex(DownloadManager.COLUMN_TOTAL_SIZE_BYTES)
                                            val size = if (sizeCol >= 0) cursor.getLong(sizeCol) else 0L

                                            val updated = item.copy(
                                                status = "success",
                                                localUri = localUri,
                                                fileSize = size
                                            )
                                            repository.updateDownload(updated)
                                        }
                                        DownloadManager.STATUS_FAILED -> {
                                            val updated = item.copy(status = "failed")
                                            repository.updateDownload(updated)
                                        }
                                    }
                                }
                            }
                            cursor.close()
                        }
                    }
                }
                delay(2000)
            }
        }
    }

    private fun resetToIdleAfterDelay() {
        viewModelScope.launch {
            delay(4000)
            if (_uiState.value !is DownloadUiState.Checking && _uiState.value !is DownloadUiState.Fetching) {
                _uiState.value = DownloadUiState.Idle
            }
        }
    }

    private fun isValidUrl(url: String): Boolean {
        return Patterns.WEB_URL.matcher(url).matches()
    }

    private fun isDirectFileUrl(url: String): Boolean {
        val path = Uri.parse(url).path?.lowercase() ?: return false
        return path.endsWith(".mp4") || path.endsWith(".mp3") || path.endsWith(".jpg") ||
                path.endsWith(".jpeg") || path.endsWith(".png") || path.endsWith(".gif") ||
                path.endsWith(".webm") || path.endsWith(".mov")
    }

    private fun guessFileTypeFromUrl(url: String): String {
        val path = Uri.parse(url).path?.lowercase() ?: return "unknown"
        return when {
            path.endsWith(".mp4") || path.endsWith(".webm") || path.endsWith(".mov") -> "video"
            path.endsWith(".jpg") || path.endsWith(".jpeg") || path.endsWith(".png") || path.endsWith(".gif") -> "photo"
            path.endsWith(".mp3") || path.endsWith(".wav") || path.endsWith(".ogg") || path.endsWith(".m4a") -> "audio"
            else -> "unknown"
        }
    }
}
