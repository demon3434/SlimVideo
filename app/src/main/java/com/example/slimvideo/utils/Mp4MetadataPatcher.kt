package com.example.slimvideo.utils

import java.io.File
import java.io.RandomAccessFile
import java.time.Instant
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.abs

/**
 * Pure JVM utilities for parsing video spatial/temporal metadata and patching
 * MP4 container creation/modification timestamps in-place without changing box sizes.
 */
object Mp4MetadataPatcher {

    /** Seconds between 1904-01-01T00:00:00Z (MP4 epoch) and 1970-01-01T00:00:00Z (Unix epoch). */
    const val MP4_EPOCH_OFFSET_SEC = 2082844800L

    data class GeoPoint(
        val latitude: Double,
        val longitude: Double
    )

    private val ISO6709_REGEX =
        Regex("""^([+-]\d+(?:\.\d+)?)([+-]\d+(?:\.\d+)?)(?:[+-]\d+(?:\.\d+)?)?/?$""")

    private val MP4_UTC_FORMATTERS = listOf(
        DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss.SSS'Z'", Locale.US),
        DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'", Locale.US),
        DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss.SSS", Locale.US),
        DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss", Locale.US),
        DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS", Locale.US),
        DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss", Locale.US),
        DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", Locale.US),
        DateTimeFormatter.ofPattern("yyyy MM dd", Locale.US)
    )

    private val MP4_OFFSET_FORMATTERS = listOf(
        DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmssXX", Locale.US),
        DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmssXXX", Locale.US),
        DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssXX", Locale.US),
        DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.US)
    )

    /**
     * Parses an ISO 6709 location string (e.g. "+30.2592+120.1302/" or "-33.8688+151.2093+019.0/").
     */
    fun parseIso6709Location(raw: String?): GeoPoint? {
        val trimmed = raw?.trim() ?: return null
        if (trimmed.isEmpty()) return null
        val match = ISO6709_REGEX.matchEntire(trimmed) ?: return null
        val lat = match.groupValues[1].toDoubleOrNull() ?: return null
        val lon = match.groupValues[2].toDoubleOrNull() ?: return null
        if (lat !in -90.0..90.0 || lon !in -180.0..180.0) return null
        // Reject Null Island (0, 0) often emitted by uninitialized encoders.
        if (abs(lat) < 1e-6 && abs(lon) < 1e-6) return null
        return GeoPoint(latitude = lat, longitude = lon)
    }

    /**
     * Formats coordinates compactly for portrait UI display, e.g. "30.26°N, 120.13°E".
     */
    fun formatCoordinatesForDisplay(latitude: Double, longitude: Double): String {
        val latHem = if (latitude >= 0.0) "N" else "S"
        val lonHem = if (longitude >= 0.0) "E" else "W"
        return String.format(
            Locale.US,
            "%.2f°%s, %.2f°%s",
            abs(latitude),
            latHem,
            abs(longitude),
            lonHem
        )
    }

    /**
     * Parses MediaMetadataRetriever METADATA_KEY_DATE values into Unix epoch milliseconds.
     * Returns null for unset sentinel dates (1904/1970 or <= 0).
     */
    fun parseMp4MetadataDate(raw: String?): Long? {
        val trimmed = raw?.trim() ?: return null
        if (trimmed.isEmpty()) return null

        try {
            val ms = Instant.parse(trimmed).toEpochMilli()
            if (ms > 0L) return ms
        } catch (_: Exception) {
        }

        try {
            val ms = OffsetDateTime.parse(trimmed).toInstant().toEpochMilli()
            if (ms > 0L) return ms
        } catch (_: Exception) {
        }

        for (formatter in MP4_OFFSET_FORMATTERS) {
            try {
                val ms = OffsetDateTime.parse(trimmed, formatter).toInstant().toEpochMilli()
                if (ms > 0L) return ms
            } catch (_: Exception) {
            }
        }

        for (formatter in MP4_UTC_FORMATTERS) {
            try {
                val ldt = LocalDateTime.parse(trimmed, formatter)
                val ms = ldt.toInstant(ZoneOffset.UTC).toEpochMilli()
                if (ms > 0L) return ms
            } catch (_: Exception) {
            }
        }

        return null
    }

    /**
     * Updates creation_time and modification_time inside MP4 mvhd, tkhd, and mdhd boxes in-place.
     * Box sizes and stco/co64 offsets remain untouched.
     */
    fun patchCreationTime(
        file: File,
        captureTimestampMs: Long,
        log: (String) -> Unit = {}
    ): Boolean {
        if (!file.exists() || !file.isFile || captureTimestampMs <= 0L) {
            log("MP4 时间戳修补跳过：文件无效或拍摄时间为空 ($captureTimestampMs)")
            return false
        }

        val mp4Seconds = (captureTimestampMs / 1000L) + MP4_EPOCH_OFFSET_SEC
        if (mp4Seconds <= 0L) {
            log("MP4 时间戳修补跳过：换算后的 1904 纪元秒数无效 ($mp4Seconds)")
            return false
        }

        return try {
            RandomAccessFile(file, "rw").use { raf ->
                val patchedCount = patchContainer(
                    raf = raf,
                    startOffset = 0L,
                    endOffset = raf.length(),
                    mp4Seconds = mp4Seconds
                )
                log("MP4 容器时间戳原地修补完成：更新了 $patchedCount 个时间头 (mp4Sec=$mp4Seconds)")
                patchedCount > 0
            }
        } catch (e: Exception) {
            log("MP4 容器时间戳原地修补失败: ${e.message}")
            false
        }
    }

    private fun patchContainer(
        raf: RandomAccessFile,
        startOffset: Long,
        endOffset: Long,
        mp4Seconds: Long
    ): Int {
        var pos = startOffset
        var patchedCount = 0
        val typeBytes = ByteArray(4)

        while (pos + 8L <= endOffset) {
            raf.seek(pos)
            val size32 = raf.readInt().toLong() and 0xFFFFFFFFL
            raf.readFully(typeBytes)
            val boxType = String(typeBytes, Charsets.US_ASCII)

            val headerSize: Long
            val boxEnd: Long
            when {
                size32 == 1L -> {
                    if (pos + 16L > endOffset) break
                    val largeSize = raf.readLong()
                    if (largeSize < 16L || largeSize > endOffset - pos) break
                    headerSize = 16L
                    boxEnd = pos + largeSize
                }
                size32 == 0L -> {
                    headerSize = 8L
                    boxEnd = endOffset
                }
                size32 >= 8L -> {
                    if (size32 > endOffset - pos) break
                    headerSize = 8L
                    boxEnd = pos + size32
                }
                else -> break
            }

            when (boxType) {
                "moov", "trak", "mdia" -> {
                    patchedCount += patchContainer(
                        raf = raf,
                        startOffset = pos + headerSize,
                        endOffset = boxEnd,
                        mp4Seconds = mp4Seconds
                    )
                }
                "mvhd", "tkhd", "mdhd" -> {
                    if (patchFullBoxTimestamps(raf, pos + headerSize, boxEnd, mp4Seconds)) {
                        patchedCount++
                    }
                }
            }

            if (boxEnd <= pos) break
            pos = boxEnd
        }

        return patchedCount
    }

    private fun patchFullBoxTimestamps(
        raf: RandomAccessFile,
        payloadStart: Long,
        boxEnd: Long,
        mp4Seconds: Long
    ): Boolean {
        if (payloadStart + 4L > boxEnd) return false
        raf.seek(payloadStart)
        val version = raf.readUnsignedByte()

        return when (version) {
            0 -> {
                if (payloadStart + 12L <= boxEnd && mp4Seconds <= 0xFFFFFFFFL) {
                    raf.seek(payloadStart + 4L)
                    val secInt = mp4Seconds.toInt()
                    raf.writeInt(secInt) // creation_time
                    raf.writeInt(secInt) // modification_time
                    true
                } else {
                    false
                }
            }
            1 -> {
                if (payloadStart + 20L <= boxEnd) {
                    raf.seek(payloadStart + 4L)
                    raf.writeLong(mp4Seconds) // creation_time
                    raf.writeLong(mp4Seconds) // modification_time
                    true
                } else {
                    false
                }
            }
            else -> false
        }
    }
}

