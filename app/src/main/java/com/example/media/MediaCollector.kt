package com.example.media

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log
import com.example.model.VideoSourceType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.URI
import java.nio.ByteBuffer
import java.util.Locale
import java.util.concurrent.TimeUnit

private const val TAG = "MediaCollector"
private const val MAX_DIRECT_INLINE_VIDEO_BYTES = 15 * 1024 * 1024 // 15 MB safety ceiling
private const val MAX_AUDIO_INLINE_BYTES = 16 * 1024 * 1024 // 16 MB safety ceiling
private const val MAX_DOWNLOAD_BYTES = 65 * 1024 * 1024L // 65 MB download cap

class MediaCollectionException(message: String, cause: Throwable? = null) : Exception(message, cause)

data class PreparedMediaPayload(
    val sourceType: VideoSourceType,
    val sourceLabel: String,
    val sourceUrl: String?,
    val durationLabel: String,
    val primaryMediaBytes: ByteArray?,
    val primaryMediaMimeType: String?,
    val keyframes: List<Bitmap>,
    val extractionNote: String
)

class MediaCollector(private val context: Context) {

    private val httpClient = OkHttpClient.Builder()
        .followRedirects(true)
        .followSslRedirects(true)
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .build()

    suspend fun collectFromUri(
        uri: Uri,
        onStatus: (String) -> Unit
    ): PreparedMediaPayload = withContext(Dispatchers.IO) {
        onStatus("Reading file from device...")
        val contentResolver = context.contentResolver
        val displayName = queryDisplayName(uri) ?: "device_recording.mp4"
        val mimeType = contentResolver.getType(uri) ?: guessMimeFromName(displayName)

        val tempFile = File.createTempFile("clipsense_src_", ".tmp", context.cacheDir)
        try {
            contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(tempFile).use { output ->
                    val buffer = ByteArray(16 * 1024)
                    var total = 0L
                    while (true) {
                        val read = input.read(buffer)
                        if (read == -1) break
                        total += read
                        if (total > MAX_DOWNLOAD_BYTES * 2) {
                            throw MediaCollectionException(
                                "This video file is larger than 130 MB. Please trim it or select a shorter clip."
                            )
                        }
                        output.write(buffer, 0, read)
                    }
                }
            } ?: throw MediaCollectionException("Unable to open the selected file.")

            preparePayloadFromFile(
                file = tempFile,
                mimeType = mimeType,
                sourceType = VideoSourceType.DEVICE,
                sourceLabel = displayName,
                sourceUrl = null,
                onStatus = onStatus
            )
        } finally {
            tempFile.delete()
        }
    }

    suspend fun collectFromLink(
        rawUrl: String,
        onStatus: (String) -> Unit
    ): PreparedMediaPayload = withContext(Dispatchers.IO) {
        val trimmed = rawUrl.trim()
        if (!trimmed.startsWith("http://", ignoreCase = true) &&
            !trimmed.startsWith("https://", ignoreCase = true)
        ) {
            throw MediaCollectionException("Please enter a valid link starting with https:// or http://.")
        }

        val driveId = extractGoogleDriveFileId(trimmed)
        val sourceType = if (driveId != null) VideoSourceType.DRIVE else VideoSourceType.URL

        onStatus(
            if (driveId != null) "Connecting to Google Drive link..."
            else "Inspecting link for video & audio..."
        )

        val tempFile = File.createTempFile("clipsense_dl_", ".tmp", context.cacheDir)
        try {
            val (downloadedMime, resolvedName) = if (driveId != null) {
                downloadGoogleDriveFile(driveId, tempFile, onStatus)
            } else {
                downloadFromWebLink(trimmed, tempFile, onStatus)
            }

            preparePayloadFromFile(
                file = tempFile,
                mimeType = downloadedMime,
                sourceType = sourceType,
                sourceLabel = resolvedName,
                sourceUrl = trimmed,
                onStatus = onStatus
            )
        } finally {
            tempFile.delete()
        }
    }

    private fun downloadGoogleDriveFile(
        fileId: String,
        destFile: File,
        onStatus: (String) -> Unit
    ): Pair<String, String> {
        val directUrl = "https://drive.google.com/uc?export=download&id=$fileId"
        val firstResult = fetchToFileOrHtml(directUrl, destFile)

        if (!firstResult.isHtml) {
            return firstResult.mimeType to (firstResult.fileName ?: "Drive_Recording_$fileId.mp4")
        }

        val html = firstResult.htmlBody.orEmpty()
        // Check for Google Drive virus scan confirmation link/form for larger files
        val confirmToken = Regex("name=\"confirm\"\\s+value=\"([^\"]+)\"").find(html)?.groupValues?.getOrNull(1)
            ?: Regex("[?&]confirm=([a-zA-Z0-9_\\-]+)").find(html)?.groupValues?.getOrNull(1)
        val uuidToken = Regex("name=\"uuid\"\\s+value=\"([^\"]+)\"").find(html)?.groupValues?.getOrNull(1)

        if (confirmToken != null) {
            onStatus("Downloading video from Google Drive...")
            val confirmedUrl = buildString {
                append("https://drive.usercontent.google.com/download?id=").append(fileId)
                append("&export=download&confirm=").append(confirmToken)
                if (!uuidToken.isNullOrBlank()) {
                    append("&uuid=").append(uuidToken)
                }
            }
            val secondResult = fetchToFileOrHtml(confirmedUrl, destFile)
            if (!secondResult.isHtml) {
                return secondResult.mimeType to (secondResult.fileName ?: "Drive_Recording_$fileId.mp4")
            }
        }

        // Check if Drive returned a sign-in or permission page
        if (html.contains("accounts.google.com", ignoreCase = true) ||
            html.contains("Request access", ignoreCase = true) ||
            html.contains("Sign in", ignoreCase = true)
        ) {
            throw MediaCollectionException(
                "This Google Drive file is private. Set sharing to 'Anyone with the link' or pick the file directly via 'Device / Drive Picker'."
            )
        }

        throw MediaCollectionException(
            "Could not extract a downloadable video stream from that Google Drive link. Try choosing it via 'Device / Drive Picker'."
        )
    }

    private fun downloadFromWebLink(
        url: String,
        destFile: File,
        onStatus: (String) -> Unit
    ): Pair<String, String> {
        val result = fetchToFileOrHtml(url, destFile)
        if (!result.isHtml) {
            val hostLabel = runCatching { URI(url).host }.getOrNull() ?: "web"
            return result.mimeType to (result.fileName ?: "$hostLabel recording")
        }

        onStatus("Scanning webpage for embedded video...")
        val html = result.htmlBody.orEmpty()
        val candidateUrls = extractVideoUrlsFromHtml(html, url)

        for (candidate in candidateUrls) {
            try {
                onStatus("Downloading media from page...")
                val mediaResult = fetchToFileOrHtml(candidate, destFile)
                if (!mediaResult.isHtml && destFile.length() > 1024) {
                    val hostLabel = runCatching { URI(url).host }.getOrNull() ?: "web"
                    return mediaResult.mimeType to (mediaResult.fileName ?: "$hostLabel clip")
                }
            } catch (e: Exception) {
                Log.w(TAG, "Candidate media URL failed: $candidate", e)
            }
        }

        throw MediaCollectionException(
            "No direct downloadable video or audio stream was exposed on this webpage (the site may protect or stream via encrypted chunks). Download the recording to your device or Google Drive and select it directly."
        )
    }

    private data class FetchResult(
        val isHtml: Boolean,
        val mimeType: String,
        val fileName: String?,
        val htmlBody: String?
    )

    private fun fetchToFileOrHtml(url: String, destFile: File): FetchResult {
        val request = Request.Builder()
            .url(url)
            .header(
                "User-Agent",
                "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"
            )
            .build()

        httpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw MediaCollectionException("Link returned HTTP ${response.code}. Verify the URL is accessible.")
            }

            val body = response.body ?: throw MediaCollectionException("Empty response from link.")
            val contentType = response.header("Content-Type").orEmpty().substringBefore(';').trim().lowercase(Locale.US)
            val disposition = response.header("Content-Disposition").orEmpty()
            val headerFileName = Regex("filename\\*?=(?:UTF-8'')?\"?([^\";]+)\"?")
                .find(disposition)?.groupValues?.getOrNull(1)

            val isHtml = contentType.contains("text/html") || contentType.contains("application/xhtml")
            if (isHtml) {
                val htmlText = body.string()
                return FetchResult(
                    isHtml = true,
                    mimeType = contentType,
                    fileName = headerFileName,
                    htmlBody = htmlText.take(400_000)
                )
            }

            val isMediaOrBinary = contentType.startsWith("video/") ||
                contentType.startsWith("audio/") ||
                contentType == "application/octet-stream" ||
                contentType == "binary/octet-stream" ||
                url.looksLikeMediaUrl()

            if (!isMediaOrBinary) {
                throw MediaCollectionException(
                    "Link returned unsupported content type ($contentType). Please paste a video/audio file link, webpage with embedded video, or Google Drive link."
                )
            }

            val contentLength = body.contentLength()
            if (contentLength > MAX_DOWNLOAD_BYTES) {
                throw MediaCollectionException(
                    "Remote recording exceeds 65 MB limit. Please use a shorter clip or select from your device."
                )
            }

            body.byteStream().use { input ->
                FileOutputStream(destFile).use { output ->
                    val buffer = ByteArray(16 * 1024)
                    var total = 0L
                    while (true) {
                        val read = input.read(buffer)
                        if (read == -1) break
                        total += read
                        if (total > MAX_DOWNLOAD_BYTES) {
                            throw MediaCollectionException("Remote recording exceeded 65 MB download cap.")
                        }
                        output.write(buffer, 0, read)
                    }
                }
            }

            val resolvedMime = when {
                contentType.startsWith("video/") || contentType.startsWith("audio/") -> contentType
                else -> guessMimeFromName(headerFileName ?: url)
            }
            val fallbackName = headerFileName ?: url.substringAfterLast('/').substringBefore('?').takeIf { it.isNotBlank() }

            return FetchResult(
                isHtml = false,
                mimeType = resolvedMime,
                fileName = fallbackName,
                htmlBody = null
            )
        }
    }

    private fun preparePayloadFromFile(
        file: File,
        mimeType: String,
        sourceType: VideoSourceType,
        sourceLabel: String,
        sourceUrl: String?,
        onStatus: (String) -> Unit
    ): PreparedMediaPayload {
        if (!file.exists() || file.length() == 0L) {
            throw MediaCollectionException("The collected media file is empty.")
        }

        val normalizedMime = mimeType.ifBlank { "video/mp4" }
        val isAudioOnly = normalizedMime.startsWith("audio/")
        val durationMs = readDurationMs(file)
        val durationLabel = formatDuration(durationMs)

        // If audio-only and small enough, send directly
        if (isAudioOnly) {
            if (file.length() <= MAX_AUDIO_INLINE_BYTES) {
                onStatus("Preparing audio for Gemini transcription...")
                return PreparedMediaPayload(
                    sourceType = sourceType,
                    sourceLabel = sourceLabel,
                    sourceUrl = sourceUrl,
                    durationLabel = durationLabel,
                    primaryMediaBytes = file.readBytes(),
                    primaryMediaMimeType = normalizedMime,
                    keyframes = emptyList(),
                    extractionNote = "Audio recording ($durationLabel)"
                )
            } else {
                throw MediaCollectionException("Audio recording exceeds 16 MB inline limit.")
            }
        }

        // Video file <= 15 MB: send full video directly so Gemini sees AND hears everything!
        if (file.length() <= MAX_DIRECT_INLINE_VIDEO_BYTES) {
            onStatus("Preparing full video & audio stream...")
            return PreparedMediaPayload(
                sourceType = sourceType,
                sourceLabel = sourceLabel,
                sourceUrl = sourceUrl,
                durationLabel = durationLabel,
                primaryMediaBytes = file.readBytes(),
                primaryMediaMimeType = normalizedMime,
                keyframes = emptyList(),
                extractionNote = "Full video + audio analyzed directly ($durationLabel)"
            )
        }

        // Larger video (> 15 MB): extract full audio track + representative visual keyframes!
        onStatus("Extracting audio track & visual keyframes...")
        val extractedAudioFile = File.createTempFile("clipsense_audio_", ".m4a", context.cacheDir)
        return try {
            val hasAudio = extractAudioTrack(file, extractedAudioFile)
            val audioBytes = if (hasAudio && extractedAudioFile.length() in 1..MAX_AUDIO_INLINE_BYTES) {
                extractedAudioFile.readBytes()
            } else {
                null
            }
            val keyframes = extractKeyframes(file, durationMs, count = 6)

            if (audioBytes == null && keyframes.isEmpty()) {
                throw MediaCollectionException(
                    "Unable to extract audio or video frames from this file. Try converting to standard MP4."
                )
            }

            PreparedMediaPayload(
                sourceType = sourceType,
                sourceLabel = sourceLabel,
                sourceUrl = sourceUrl,
                durationLabel = durationLabel,
                primaryMediaBytes = audioBytes,
                primaryMediaMimeType = if (audioBytes != null) "audio/mp4" else null,
                keyframes = keyframes,
                extractionNote = if (audioBytes != null) {
                    "Extracted audio track + ${keyframes.size} visual keyframes ($durationLabel)"
                } else {
                    "Analyzed ${keyframes.size} visual keyframes (no audio track detected)"
                }
            )
        } finally {
            extractedAudioFile.delete()
        }
    }

    private fun extractAudioTrack(sourceFile: File, outputAudioFile: File): Boolean {
        val extractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        return try {
            extractor.setDataSource(sourceFile.absolutePath)
            var audioTrackIndex = -1
            var audioFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("audio/")) {
                    audioTrackIndex = i
                    audioFormat = format
                    break
                }
            }
            if (audioTrackIndex == -1 || audioFormat == null) return false

            extractor.selectTrack(audioTrackIndex)
            muxer = MediaMuxer(outputAudioFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val muxerTrackIndex = muxer.addTrack(audioFormat)
            muxer.start()

            val buffer = ByteBuffer.allocate(512 * 1024)
            val bufferInfo = android.media.MediaCodec.BufferInfo()
            while (true) {
                val sampleSize = extractor.readSampleData(buffer, 0)
                if (sampleSize < 0) break
                bufferInfo.offset = 0
                bufferInfo.size = sampleSize
                bufferInfo.presentationTimeUs = extractor.sampleTime
                bufferInfo.flags = extractor.sampleFlags
                muxer.writeSampleData(muxerTrackIndex, buffer, bufferInfo)
                extractor.advance()
            }
            true
        } catch (e: Exception) {
            Log.w(TAG, "Audio track extraction failed", e)
            false
        } finally {
            runCatching { muxer?.stop() }
            runCatching { muxer?.release() }
            runCatching { extractor.release() }
        }
    }

    private fun extractKeyframes(sourceFile: File, durationMs: Long, count: Int): List<Bitmap> {
        val retriever = MediaMetadataRetriever()
        val bitmaps = mutableListOf<Bitmap>()
        try {
            retriever.setDataSource(sourceFile.absolutePath)
            val safeDurationUs = (if (durationMs > 0) durationMs else 5_000L) * 1000L
            for (i in 0 until count) {
                val timeUs = (safeDurationUs * (i + 0.5) / count).toLong()
                val frame = retriever.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                if (frame != null) {
                    bitmaps.add(compressBitmap(frame))
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Keyframe extraction failed", e)
        } finally {
            runCatching { retriever.release() }
        }
        return bitmaps
    }

    private fun compressBitmap(bitmap: Bitmap): Bitmap {
        val maxDim = 640
        val ratio = minOf(maxDim.toFloat() / bitmap.width, maxDim.toFloat() / bitmap.height, 1f)
        val scaled = if (ratio < 1f) {
            Bitmap.createScaledBitmap(
                bitmap,
                (bitmap.width * ratio).toInt().coerceAtLeast(1),
                (bitmap.height * ratio).toInt().coerceAtLeast(1),
                true
            )
        } else {
            bitmap
        }
        val stream = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.JPEG, 78, stream)
        val bytes = stream.toByteArray()
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: scaled
    }

    private fun readDurationMs(file: File): Long {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.absolutePath)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
        } catch (e: Exception) {
            0L
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun queryDisplayName(uri: Uri): String? {
        return runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        }.getOrNull()
    }

    private fun extractGoogleDriveFileId(url: String): String? {
        if (!url.contains("drive.google.com", ignoreCase = true)) return null
        val patterns = listOf(
            Regex("/file/d/([a-zA-Z0-9_\\-]+)"),
            Regex("[?&]id=([a-zA-Z0-9_\\-]+)")
        )
        for (pattern in patterns) {
            val match = pattern.find(url)?.groupValues?.getOrNull(1)
            if (!match.isNullOrBlank()) return match
        }
        return null
    }

    private fun extractVideoUrlsFromHtml(html: String, baseUrl: String): List<String> {
        val found = linkedSetOf<String>()
        val patterns = listOf(
            Regex("<meta[^>]+property=[\"']og:video(?::secure_url)?[\"'][^>]+content=[\"']([^\"']+)[\"']", RegexOption.IGNORE_CASE),
            Regex("<meta[^>]+content=[\"']([^\"']+)[\"'][^>]+property=[\"']og:video(?::secure_url)?[\"']", RegexOption.IGNORE_CASE),
            Regex("<meta[^>]+name=[\"']twitter:player:stream[\"'][^>]+content=[\"']([^\"']+)[\"']", RegexOption.IGNORE_CASE),
            Regex("<(?:video|source)[^>]+src=[\"']([^\"']+)[\"']", RegexOption.IGNORE_CASE),
            Regex("https?://[^\"'\\s<>]+\\.(?:mp4|mov|webm|m4v|m4a|mp3)(?:\\?[^\"'\\s<>]*)?", RegexOption.IGNORE_CASE)
        )
        val baseUri = runCatching { URI(baseUrl) }.getOrNull()
        for (regex in patterns) {
            regex.findAll(html).forEach { match ->
                val raw = match.groupValues.getOrNull(1)?.takeIf { it.isNotBlank() } ?: match.value
                val unescaped = raw.replace("&amp;", "&").trim()
                val resolved = runCatching {
                    baseUri?.resolve(unescaped)?.toString() ?: unescaped
                }.getOrNull() ?: unescaped
                if (resolved.startsWith("http://") || resolved.startsWith("https://")) {
                    found.add(resolved)
                }
            }
        }
        return found.toList()
    }

    private fun String.looksLikeMediaUrl(): Boolean {
        val lower = this.substringBefore('?').lowercase(Locale.US)
        return lower.endsWith(".mp4") || lower.endsWith(".mov") || lower.endsWith(".webm") ||
            lower.endsWith(".m4v") || lower.endsWith(".3gp") || lower.endsWith(".mp3") ||
            lower.endsWith(".m4a") || lower.endsWith(".wav") || lower.endsWith(".aac") ||
            lower.endsWith(".ogg")
    }

    private fun guessMimeFromName(name: String): String {
        val lower = name.substringBefore('?').lowercase(Locale.US)
        return when {
            lower.endsWith(".mp3") -> "audio/mpeg"
            lower.endsWith(".m4a") -> "audio/mp4"
            lower.endsWith(".wav") -> "audio/wav"
            lower.endsWith(".aac") -> "audio/aac"
            lower.endsWith(".ogg") -> "audio/ogg"
            lower.endsWith(".webm") -> "video/webm"
            lower.endsWith(".mov") -> "video/quicktime"
            lower.endsWith(".3gp") -> "video/3gpp"
            else -> "video/mp4"
        }
    }

    private fun formatDuration(durationMs: Long): String {
        if (durationMs <= 0L) return "Unknown"
        val totalSeconds = durationMs / 1000
        val hours = totalSeconds / 3600
        val minutes = (totalSeconds % 3600) / 60
        val seconds = totalSeconds % 60
        return if (hours > 0) {
            String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
        } else {
            String.format(Locale.US, "%02d:%02d", minutes, seconds)
        }
    }
}
