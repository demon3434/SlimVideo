package com.example.slimvideo.data

import android.net.Uri

data class VideoItem(
    val uri: Uri,
    val displayName: String,
    val size: Long,                    // in bytes
    val durationMs: Long,              // in milliseconds
    val width: Int,
    val height: Int,
    val bitrate: Long,                 // in bps
    val path: String?,
    val fps: Double,                   // frame rate, e.g. 60.0
    val codec: String,                 // e.g. "H.264" or "H.265"
    val bitDepth: Int,                 // bit depth, e.g. 8 or 10
    val fileDate: String,              // formatted local capture/file date, e.g. "2026-06-01"
    val captureTimestampMs: Long = 0L, // exact capture timestamp in UTC epoch millis
    val lastModifiedMs: Long = 0L,     // original filesystem lastModified in epoch millis
    val locationIso6709: String? = null,
    val latitude: Double? = null,
    val longitude: Double? = null,
    val rotationDegrees: Int = 0
)
