package com.example.slimvideo.utils

import android.app.RecoverableSecurityException
import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.IntentSender
import android.media.MediaMetadataRetriever
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.util.Log
import com.example.slimvideo.data.VideoItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.OutputStream

sealed class ReplaceResult {
    data class Success(
        val savedPath: String,
        val size: Long,
        val width: Int,
        val height: Int,
        val fps: Double,
        val codec: String
    ) : ReplaceResult()
    data class PermissionRequired(val intentSender: IntentSender) : ReplaceResult()
    data class Failure(val error: String) : ReplaceResult()
}

object FileStorageManager {

    private const val TAG = "FileStorageManager"
    private const val COPY_BUFFER_SIZE = 256 * 1024

    /**
     * Resolves a writable standard MediaStore video item URI for the selected video.
     */
    fun resolveMediaStoreVideoUri(context: Context, video: VideoItem): Uri? {
        val resolver = context.contentResolver

        // Priority 1: Reverse query _ID using resolved physical path
        if (!video.path.isNullOrEmpty()) {
            try {
                resolver.query(
                    MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                    arrayOf(MediaStore.Video.Media._ID),
                    "${MediaStore.Video.Media.DATA} = ?",
                    arrayOf(video.path),
                    null
                )?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val id = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.Video.Media._ID))
                        return ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, id)
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Reverse query MediaStore URI from path failed: ${e.message}")
            }
        }

        // Priority 2: Extract MediaStore ID from DocumentProvider or PhotoPicker URI
        val parsedId = try {
            if (DocumentsContract.isDocumentUri(context, video.uri)) {
                val docId = DocumentsContract.getDocumentId(video.uri)
                if (docId.contains(":")) {
                    val parts = docId.split(":")
                    if (parts[0].equals("video", ignoreCase = true)) {
                        parts.getOrNull(1)?.toLongOrNull()
                    } else null
                } else {
                    docId.toLongOrNull()
                }
            } else {
                try {
                    ContentUris.parseId(video.uri)
                } catch (_: Exception) {
                    video.uri.lastPathSegment?.toLongOrNull()
                }
            }
        } catch (_: Exception) {
            null
        }

        if (parsedId != null) {
            val candidate = ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, parsedId)
            try {
                resolver.query(candidate, arrayOf(MediaStore.Video.Media._ID), null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        return candidate
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed verifying reconstructed MediaStore URI $candidate: ${e.message}")
            }
        }

        // Priority 3: Standard non-picker MediaStore URI directly
        if (video.uri.authority == MediaStore.AUTHORITY && video.uri.path?.contains("picker") != true) {
            try {
                resolver.query(video.uri, arrayOf(MediaStore.Video.Media._ID), null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        return video.uri
                    }
                }
            } catch (_: Exception) {
            }
        }

        return null
    }

    suspend fun replaceOriginalVideo(
        context: Context,
        originalVideo: VideoItem,
        tempPath: String,
        targetMediaStoreUri: Uri? = null,
        log: (String) -> Unit
    ): ReplaceResult = withContext(Dispatchers.IO) {
        val tempFile = File(tempPath)
        if (!tempFile.exists()) {
            return@withContext ReplaceResult.Failure("找不到转码完成的压缩临时文件。")
        }

        var success = false
        var errorMsg = "未知错误"

        val originalPath = originalVideo.path
        val captureMs = originalVideo.captureTimestampMs.takeIf { it > 0L }
        val lastModifiedMs = originalVideo.lastModifiedMs.takeIf { it > 0L } ?: captureMs
        val effectiveMediaUri = targetMediaStoreUri ?: resolveMediaStoreVideoUri(context, originalVideo)

        val finalSize = tempFile.length()
        var finalWidth = 0
        var finalHeight = 0
        var finalFps = 30.0
        var finalCodec = "未知"

        val ret = MediaMetadataRetriever()
        try {
            ret.setDataSource(tempFile.absolutePath)
            finalWidth = ret.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            finalHeight = ret.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val frameCount = ret.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT)?.toIntOrNull() ?: 0
                val durationMs = ret.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
                if (frameCount > 0 && durationMs > 0) {
                    finalFps = frameCount.toDouble() / (durationMs / 1000.0)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Pre-retrieving output details failed", e)
        } finally {
            try { ret.release() } catch (_: Exception) {}
        }

        val ext = android.media.MediaExtractor()
        try {
            ext.setDataSource(tempFile.absolutePath)
            for (i in 0 until ext.trackCount) {
                val format = ext.getTrackFormat(i)
                val mime = format.getString(android.media.MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("video/")) {
                    finalCodec = when {
                        mime.contains("hevc") || mime.contains("h265") -> "H.265"
                        mime.contains("avc") || mime.contains("h264") -> "H.264"
                        mime.contains("vp9") -> "VP9"
                        else -> mime.substringAfter("video/").uppercase()
                    }
                    if (format.containsKey(android.media.MediaFormat.KEY_FRAME_RATE)) {
                        finalFps = try {
                            format.getFloat(android.media.MediaFormat.KEY_FRAME_RATE).toDouble()
                        } catch (_: Exception) {
                            format.getInteger(android.media.MediaFormat.KEY_FRAME_RATE).toDouble()
                        }
                    }
                    break
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Pre-extracting output details failed", e)
        } finally {
            try { ext.release() } catch (_: Exception) {}
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            // Android 11+: In-place truncated stream overwrite on the createWriteRequest-authorized MediaStore URI
            if (effectiveMediaUri != null) {
                try {
                    overwriteViaMediaStoreStream(
                        context = context,
                        targetUri = effectiveMediaUri,
                        tempFile = tempFile,
                        originalPath = originalPath,
                        captureMs = captureMs,
                        lastModifiedMs = lastModifiedMs,
                        log = log
                    )
                    success = true
                } catch (e: Exception) {
                    errorMsg = "MediaStore 原位流写入失败: ${e.localizedMessage ?: e.message}"
                    Log.w(TAG, "MediaStore stream overwrite failed on API 30+", e)
                }
            }
            if (!success && originalPath != null) {
                try {
                    overwriteDirectFile(
                        context = context,
                        originalPath = originalPath,
                        tempFile = tempFile,
                        effectiveMediaUri = effectiveMediaUri,
                        captureMs = captureMs,
                        lastModifiedMs = lastModifiedMs,
                        log = log
                    )
                    success = true
                } catch (e: Exception) {
                    errorMsg = "物理路径原位直写失败: ${e.localizedMessage ?: e.message}"
                    Log.w(TAG, "Direct file overwrite failed on API 30+: ${e.message}")
                }
            }
        } else {
            // Android 8-10: Direct file truncated overwrite first, falling back to MediaStore stream
            if (originalPath != null) {
                try {
                    overwriteDirectFile(
                        context = context,
                        originalPath = originalPath,
                        tempFile = tempFile,
                        effectiveMediaUri = effectiveMediaUri,
                        captureMs = captureMs,
                        lastModifiedMs = lastModifiedMs,
                        log = log
                    )
                    success = true
                } catch (e: Exception) {
                    errorMsg = "物理路径原位直写失败: ${e.localizedMessage ?: e.message}"
                    Log.w(TAG, "Direct file overwrite failed on API <30, trying MediaStore stream: ${e.message}")
                }
            }
            if (!success && effectiveMediaUri != null) {
                try {
                    overwriteViaMediaStoreStream(
                        context = context,
                        targetUri = effectiveMediaUri,
                        tempFile = tempFile,
                        originalPath = originalPath,
                        captureMs = captureMs,
                        lastModifiedMs = lastModifiedMs,
                        log = log
                    )
                    success = true
                } catch (e: RecoverableSecurityException) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        return@withContext ReplaceResult.PermissionRequired(e.userAction.actionIntent.intentSender)
                    }
                    errorMsg = "需要系统修改授权: ${e.message}"
                } catch (e: Exception) {
                    errorMsg = "MediaStore 原位流写入失败: ${e.localizedMessage ?: e.message}"
                    Log.e(TAG, "MediaStore stream write failed on API <30", e)
                }
            }
        }

        if (success) {
            val scanPath = originalPath ?: queryPathFromUri(context.contentResolver, effectiveMediaUri)
            if (!scanPath.isNullOrEmpty()) {
                MediaScannerConnection.scanFile(
                    context,
                    arrayOf(scanPath),
                    arrayOf("video/mp4")
                ) { path, scannedUri ->
                    Log.i(TAG, "MediaScanner refresh completed: $path -> $scannedUri")
                    if (captureMs != null) {
                        updateDateTaken(context.contentResolver, scannedUri ?: effectiveMediaUri, captureMs)
                    }
                    if (lastModifiedMs != null && !path.isNullOrEmpty()) {
                        try {
                            File(path).setLastModified(lastModifiedMs)
                        } catch (_: Exception) {
                        }
                    }
                }
            }
            ReplaceResult.Success(
                savedPath = scanPath ?: originalVideo.displayName,
                size = finalSize,
                width = finalWidth,
                height = finalHeight,
                fps = finalFps,
                codec = finalCodec
            )
        } else {
            // Preserve tempFile only? Keep existing behavior or clean up? Keep cleanup so cache doesn't bloat,
            // Wait: spec says "temp compressed file stays staged" on user cancel; on write failure clean up or keep?
            // Keeping existing failure cleanup behavior here; user cancel does NOT call replaceOriginalVideo.
            if (tempFile.exists()) {
                try { tempFile.delete() } catch (_: Exception) {}
            }
            ReplaceResult.Failure("原位覆盖视频失败 ($errorMsg)")
        }
    }

    private fun overwriteViaMediaStoreStream(
        context: Context,
        targetUri: Uri,
        tempFile: File,
        originalPath: String?,
        captureMs: Long?,
        lastModifiedMs: Long?,
        log: (String) -> Unit
    ) {
        val resolver = context.contentResolver
        val output = openTruncatedOutputStream(resolver, targetUri)
            ?: throw IllegalStateException("无法打开目标视频写入流: $targetUri")

        output.use { outStream ->
            FileInputStream(tempFile).use { input ->
                copyWithBuffer(input, outStream)
            }
            outStream.flush()
        }

        if (captureMs != null) {
            updateDateTaken(resolver, targetUri, captureMs, log)
        }
        if (originalPath != null && lastModifiedMs != null) {
            try {
                val lmUpdated = File(originalPath).setLastModified(lastModifiedMs)
                log("文件修改时间同步尝试: $lmUpdated")
            } catch (_: Exception) {
            }
        }
        tempFile.delete()
        log("已通过 MediaStore 原位截断覆写完成视频替换 ($targetUri)。")
    }

    private fun overwriteDirectFile(
        context: Context,
        originalPath: String,
        tempFile: File,
        effectiveMediaUri: Uri?,
        captureMs: Long?,
        lastModifiedMs: Long?,
        log: (String) -> Unit
    ) {
        val originalFile = File(originalPath)
        FileInputStream(tempFile).use { input ->
            FileOutputStream(originalFile, false).use { output ->
                output.channel.truncate(0L)
                input.channel.transferTo(0, input.channel.size(), output.channel)
                output.flush()
            }
        }
        if (lastModifiedMs != null) {
            try {
                val lmUpdated = originalFile.setLastModified(lastModifiedMs)
                log("文件修改时间恢复尝试 ($lastModifiedMs): $lmUpdated")
            } catch (_: Exception) {
            }
        }
        if (captureMs != null && effectiveMediaUri != null) {
            updateDateTaken(context.contentResolver, effectiveMediaUri, captureMs, log)
        }
        tempFile.delete()
        log("已通过直接文件通道截断覆写完成视频替换。")
    }

    private fun openTruncatedOutputStream(resolver: ContentResolver, uri: Uri): OutputStream? {
        val stream = try {
            resolver.openOutputStream(uri, "wt")
        } catch (_: IllegalArgumentException) {
            resolver.openOutputStream(uri, "w")
        } catch (_: UnsupportedOperationException) {
            resolver.openOutputStream(uri, "w")
        }
        if (stream is FileOutputStream) {
            try {
                stream.channel.truncate(0L)
            } catch (_: Exception) {
            }
        }
        return stream
    }

    private fun copyWithBuffer(input: FileInputStream, output: OutputStream) {
        val buffer = ByteArray(COPY_BUFFER_SIZE)
        while (true) {
            val read = input.read(buffer)
            if (read <= 0) break
            output.write(buffer, 0, read)
        }
    }

    private fun updateDateTaken(
        resolver: ContentResolver,
        targetUri: Uri?,
        captureMs: Long,
        log: ((String) -> Unit)? = null
    ) {
        if (targetUri == null || captureMs <= 0L) return
        try {
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DATE_TAKEN, captureMs)
            }
            val updated = resolver.update(targetUri, values, null, null)
            log?.invoke("MediaStore DATE_TAKEN 写入结果: rows=$updated, captureMs=$captureMs")
        } catch (e: Exception) {
            log?.invoke("MediaStore DATE_TAKEN 更新跳过/异常: ${e.message}")
        }
    }

    private fun queryPathFromUri(resolver: ContentResolver, uri: Uri?): String? {
        if (uri == null) return null
        return try {
            resolver.query(uri, arrayOf(MediaStore.Video.Media.DATA), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(MediaStore.Video.Media.DATA)
                    if (idx != -1) cursor.getString(idx) else null
                } else null
            }
        } catch (_: Exception) {
            null
        }
    }

    fun cleanTempFiles(context: Context) {
        try {
            val cacheDir = context.cacheDir
            val tempFiles = cacheDir.listFiles { _, name ->
                (name.startsWith("temp_compressed_") || name.startsWith("temp_chunk_")) && name.endsWith(".mp4")
            }
            tempFiles?.forEach { file ->
                if (file.exists()) {
                    file.delete()
                }
            }
            Log.i(TAG, "Temp file cleanup completed.")
        } catch (e: Exception) {
            Log.e(TAG, "Error cleaning up cache directory: ${e.message}")
        }
    }
}
