package com.example.data.api

import com.squareup.moshi.JsonClass

@JsonClass(generateAdapter = true)
data class CobaltResponse(
    val status: String, // "redirect", "stream", "tunnel", "picker", "error"
    val url: String?,
    val text: String?,
    val picker: List<CobaltPickerItem>?,
    val error: CobaltErrorDetails?
)

@JsonClass(generateAdapter = true)
data class CobaltPickerItem(
    val url: String,
    val type: String?, // "video", "photo", "audio"
    val thumb: String?
)

@JsonClass(generateAdapter = true)
data class CobaltErrorDetails(
    val code: String?
)
