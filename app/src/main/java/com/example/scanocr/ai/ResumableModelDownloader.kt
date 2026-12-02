package com.example.scanocr.ai // AI model download and lifecycle package

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * Pure-Kotlin HTTP/HTTPS byte-range resumable downloader designed for large on-device AI model
 * bundles (`.litertlm` / `.onnx`, 70 MB – 1.8 GB).
 *
 * Key guarantees:
 * 1. **True HTTP `Range: bytes=<offset>-` resume** across network drops, timeouts, and app restarts:
 *    stores partial payload stably in `<targetDir>/<modelId>.part` alongside `<modelId>.meta`.
 * 2. **Manual redirect following** (up to 6 hops on 301/302/303/307/308) preserving the `Range`
 *    header across HuggingFace -> CDN cross-host redirects (`huggingface.co` -> `us.aws.cdn.hf.co`),
 *    while enforcing `https://` on every hop (unless [allowHttpForLocalTests] is enabled for JVM unit tests).
 * 3. **Automatic exponential-backoff retry** on transient network errors (up to [maxRetries] retries),
 *    resuming cleanly from the last flushed byte on disk instead of restarting from 0%.
 * 4. **Safe atomic promotion & validation**: verifies expected byte length (when server provides it)
 *    plus caller-supplied binary magic validation before renaming `.part` to the final model file.
 */
object ResumableModelDownloader {

    private const val IO_BUFFER_BYTES = 131_072 // 128 KB streaming buffer for high throughput
    private const val MAX_REDIRECTS = 6
    private const val PROGRESS_EMIT_INTERVAL_MS = 180L
    private const val DEFAULT_MAX_RETRIES = 5
    private val RETRY_BACKOFF_MS = longArrayOf(2_000L, 4_000L, 8_000L, 12_000L, 15_000L)

    data class PartialDownloadInfo(
        val bytesDownloaded: Long,
        val expectedTotalBytes: Long,
        val url: String?
    ) {
        val progressFraction: Float
            get() = if (expectedTotalBytes > 0L) {
                (bytesDownloaded.toFloat() / expectedTotalBytes.toFloat()).coerceIn(0f, 0.999f)
            } else {
                0f
            }
    }

    data class ProgressEvent(
        val bytesDownloaded: Long,
        val totalBytes: Long,
        val speedBytesPerSec: Long,
        val statusText: String,
        val isRetrying: Boolean = false
    ) {
        val progressFraction: Float
            get() = if (totalBytes > 0L) {
                (bytesDownloaded.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
            } else {
                0f
            }
    }

    sealed class Outcome {
        data class Success(val file: File, val totalBytes: Long) : Outcome()
        data class Paused(val bytesDownloaded: Long, val totalBytes: Long, val reason: String) : Outcome()
        data class Failed(val message: String, val bytesSaved: Long, val totalBytes: Long) : Outcome()
    }

    fun partFileFor(targetDir: File, modelId: String): File = File(targetDir, "${modelId}_download.part")
    fun metaFileFor(targetDir: File, modelId: String): File = File(targetDir, "${modelId}_download.meta")

    /**
     * Inspects whether a resumable partial download exists on disk for [modelId] (surviving
     * network drops, pauses, and full app restarts).
     */
    fun getPartialInfo(targetDir: File, modelId: String): PartialDownloadInfo? {
        val part = partFileFor(targetDir, modelId)
        if (!part.exists() || part.length() <= 0L) return null
        val meta = metaFileFor(targetDir, modelId)
        var expectedTotal = -1L
        var savedUrl: String? = null
        if (meta.exists()) {
            try {
                meta.readLines().forEach { line ->
                    when {
                        line.startsWith("total=") -> expectedTotal = line.removePrefix("total=").trim().toLongOrNull() ?: -1L
                        line.startsWith("url=") -> savedUrl = line.removePrefix("url=").trim().takeIf { it.isNotEmpty() }
                    }
                }
            } catch (_: Exception) {}
        }
        return PartialDownloadInfo(
            bytesDownloaded = part.length(),
            expectedTotalBytes = expectedTotal,
            url = savedUrl
        )
    }

    fun clearPartialFiles(targetDir: File, modelId: String) {
        try { partFileFor(targetDir, modelId).delete() } catch (_: Exception) {}
        try { metaFileFor(targetDir, modelId).delete() } catch (_: Exception) {}
    }

    private fun saveMeta(metaFile: File, url: String, expectedTotalBytes: Long) {
        try {
            metaFile.writeText("url=$url\ntotal=$expectedTotalBytes\n")
        } catch (_: Exception) {}
    }

    /**
     * Parses `Content-Range: bytes <start>-<end>/<total>` or unsatisfi UI element Thank you. theed-range headers.
     * Returns `Pair(rangeStartOrNull, totalLengthOrNull)`.
     */
    internal fun parseContentRange(header: String?): Pair<Long?, Long?> {
        if (header.isNullOrBlank()) return null to null
        val cleaned = header.trim().removePrefix("bytes").trim()
        val slashIdx = cleaned.indexOf('/')
        if (slashIdx < 0) return null to null
        val rangePart = cleaned.substring(0, slashIdx).trim()
        val totalPart = cleaned.substring(slashIdx + 1).trim()
        val total = if (totalPart == "*") null else totalPart.toLongOrNull()
        val start = if (rangePart == "*") {
            null
        } else {
            rangePart.substringBefore('-').trim().toLongOrNull()
        }
        return start to total
    }

    /**
     * Opens a connection following up to [MAX_REDIRECTS] HTTP redirects manually so the `Range`
     * header is preserved cleanly across cross-host HTTPS redirects (e.g., `huggingface.co` -> CDN).
     */
    private fun openWithRedirects(
        initialUrl: String,
        rangeStartBytes: Long,
        allowHttpForLocalTests: Boolean,
        connectTimeoutMs: Int = 20_000,
        readTimeoutMs: Int = 35_000
    ): HttpURLConnection {
        var currentUrl = initialUrl
        for (hop in 0..MAX_REDIRECTS) {
            if (!allowHttpForLocalTests && !currentUrl.startsWith("https://", ignoreCase = true)) {
                throw SecurityException("Only secure HTTPS URLs are permitted (blocked: $currentUrl)")
            }
            val parsed = URL(currentUrl)
            if (!allowHttpForLocalTests && !parsed.protocol.equals("https", ignoreCase = true)) {
                throw SecurityException("Only HTTPS protocol is permitted for model downloads.")
            }

            val conn = (parsed.openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false // Follow manually to preserve Range header across hosts
                connectTimeout = connectTimeoutMs
                readTimeout = readTimeoutMs
                requestMethod = "GET"
                setRequestProperty("User-Agent", "ScanOCR-Android/1.0")
                setRequestProperty("Accept-Encoding", "identity") // Prevent gzip from breaking Content-Range byte offsets
                if (rangeStartBytes > 0L) {
                    setRequestProperty("Range", "bytes=$rangeStartBytes-")
                }
            }

            val code = conn.responseCode
            if (code in listOf(301, 302, 303, 307, 308)) {
                val location = conn.getHeaderField("Location")
                conn.disconnect()
                if (location.isNullOrBlank()) {
                    throw IOException("Redirect HTTP $code missing Location header")
                }
                currentUrl = URL(parsed, location).toString()
                continue
            }
            return conn
        }
        throw IOException("Too many redirects (>$MAX_REDIRECTS) downloading model")
    }

    /**
     * Executes a resumable download of [downloadUrl] into [finalFile], validating with [validator].
     * Preserves `.part` on pause/cancellation or network failure so the next invocation resumes at
     * the exact saved byte offset.
     */
    suspend fun downloadResumable(
        downloadUrl: String,
        targetDir: File,
        modelId: String,
        displayName: String,
        finalFile: File,
        validator: (File) -> Boolean,
        forceRestart: Boolean = false,
        maxRetries: Int = DEFAULT_MAX_RETRIES,
        retryDelayScaleMs: Long = 1L,
        allowHttpForLocalTests: Boolean = false,
        onProgress: (ProgressEvent) -> Unit
    ): Outcome {
        targetDir.mkdirs()
        val partFile = partFileFor(targetDir, modelId)
        val metaFile = metaFileFor(targetDir, modelId)

        if (forceRestart) {
            clearPartialFiles(targetDir, modelId)
        } else {
            // If user changed to a completely different URL for the same modelId, discard old .part
            val existingMeta = getPartialInfo(targetDir, modelId)
            if (existingMeta?.url != null && existingMeta.url != downloadUrl) {
                clearPartialFiles(targetDir, modelId)
            }
        }

        var attempt = 0
        var knownTotalBytes = getPartialInfo(targetDir, modelId)?.expectedTotalBytes ?: -1L

        while (true) {
            if (!currentCoroutineContext().isActive) {
                val saved = if (partFile.exists()) partFile.length() else 0L
                return Outcome.Paused(saved, knownTotalBytes, "Paused (saved ${formatBytes(saved)})")
            }

            val existingBytes = if (partFile.exists()) partFile.length() else 0L
            var connection: HttpURLConnection? = null
            try {
                onProgress(
                    ProgressEvent(
                        bytesDownloaded = existingBytes,
                        totalBytes = knownTotalBytes,
                        speedBytesPerSec = 0L,
                        statusText = if (existingBytes > 0L) {
                            "Resuming $displayName from ${formatBytes(existingBytes)}..."
                        } else {
                            "Connecting to $displayName repository..."
                        },
                        isRetrying = attempt > 0
                    )
                )

                connection = openWithRedirects(
                    initialUrl = downloadUrl,
                    rangeStartBytes = existingBytes,
                    allowHttpForLocalTests = allowHttpForLocalTests
                )

                val code = connection.responseCode
                var appendMode = false
                var currentBytes = existingBytes

                when (code) {
                    HttpURLConnection.HTTP_PARTIAL -> { // 206 Partial Content: verified byte-range resume!
                        val (rangeStart, rangeTotal) = parseContentRange(connection.getHeaderField("Content-Range"))
                        val contentLen = connection.contentLengthLong
                        if (rangeStart != null && rangeStart != existingBytes) {
                            // Server responded with unexpected range start; restart cleanly from 0
                            connection.disconnect()
                            clearPartialFiles(targetDir, modelId)
                            continue
                        }
                        knownTotalBytes = rangeTotal
                            ?: if (contentLen > 0L) existingBytes + contentLen else knownTotalBytes
                        appendMode = true
                        currentBytes = existingBytes
                    }
                    HttpURLConnection.HTTP_OK -> { // 200 OK: full stream from byte 0
                        val contentLen = connection.contentLengthLong
                        knownTotalBytes = if (contentLen > 0L) contentLen else -1L
                        appendMode = false
                        currentBytes = 0L
                    }
                    416 -> { // Range Not Satisfiable: check if .part is ALREADY 100% downloaded!
                        val (_, rangeTotal) = parseContentRange(connection.getHeaderField("Content-Range"))
                        connection.disconnect()
                        connection = null
                        if (rangeTotal != null && existingBytes == rangeTotal && rangeTotal > 0L) {
                            knownTotalBytes = rangeTotal
                            return promoteAndValidate(partFile, metaFile, finalFile, knownTotalBytes, validator)
                        } else {
                            // Local .part exceeds or mismatches server size; discard and retry from 0
                            clearPartialFiles(targetDir, modelId)
                            knownTotalBytes = -1L
                            continue
                        }
                    }
                    in 400..499 -> {
                        val msg = "Download link returned HTTP $code for $displayName"
                        return Outcome.Failed(msg, existingBytes, knownTotalBytes)
                    }
                    else -> {
                        throw IOException("Server returned HTTP $code")
                    }
                }

                saveMeta(metaFile, downloadUrl, knownTotalBytes)

                // Stream directly into .part file (appending when 206, fresh when 200)
                val speedWindowStartMs = System.currentTimeMillis()
                var speedWindowBytes = 0L
                var lastEmitMs = speedWindowStartMs
                var lastSpeedBps = 0L

                BufferedInputStream(connection.inputStream, IO_BUFFER_BYTES).use { input ->
                    BufferedOutputStream(FileOutputStream(partFile, appendMode), IO_BUFFER_BYTES).use { output ->
                        val buf = ByteArray(IO_BUFFER_BYTES)
                        while (currentCoroutineContext().isActive) {
                            val read = input.read(buf)
                            if (read == -1) break
                            output.write(buf, 0, read)
                            currentBytes += read
                            speedWindowBytes += read

                            val now = System.currentTimeMillis()
                            if (now - lastEmitMs >= PROGRESS_EMIT_INTERVAL_MS) {
                                output.flush() // Flush periodically so OS/app kill loses at most ~180 ms of data
                                val elapsedSec = ((now - speedWindowStartMs).coerceAtLeast(250L)) / 1000.0
                                lastSpeedBps = (speedWindowBytes / elapsedSec).toLong()
                                val pct = if (knownTotalBytes > 0L) {
                                    ((currentBytes * 100L) / knownTotalBytes).coerceIn(0L, 100L)
                                } else {
                                    0L
                                }
                                val speedStr = if (lastSpeedBps > 0L) " • ${formatBytes(lastSpeedBps)}/s" else ""
                                val sizeStr = if (knownTotalBytes > 0L) {
                                    "${formatBytes(currentBytes)} / ${formatBytes(knownTotalBytes)} ($pct%$speedStr)"
                                } else {
                                    "${formatBytes(currentBytes)}$speedStr"
                                }
                                onProgress(
                                    ProgressEvent(
                                        bytesDownloaded = currentBytes,
                                        totalBytes = knownTotalBytes,
                                        speedBytesPerSec = lastSpeedBps,
                                        statusText = "Downloading $displayName: $sizeStr"
                                    )
                                )
                                lastEmitMs = now
                            }
                        }
                        output.flush()
                    }
                }

                // If coroutine was cancelled/paused mid-stream, KEEP .part intact for instant resume!
                if (!currentCoroutineContext().isActive) {
                    val saved = if (partFile.exists()) partFile.length() else currentBytes
                    return Outcome.Paused(saved, knownTotalBytes, "Paused at ${formatBytes(saved)} (resumable)")
                }

                // Verify stream wasn't truncated prematurely before EOF
                val finalPartLen = partFile.length()
                if (knownTotalBytes > 0L && finalPartLen < knownTotalBytes) {
                    throw IOException("Connection closed early at ${formatBytes(finalPartLen)} / ${formatBytes(knownTotalBytes)}")
                }

                return promoteAndValidate(partFile, metaFile, finalFile, finalPartLen, validator)
            } catch (ce: CancellationException) {
                val saved = if (partFile.exists()) partFile.length() else existingBytes
                return Outcome.Paused(saved, knownTotalBytes, "Download paused at ${formatBytes(saved)} (resumable)")
            } catch (se: SecurityException) {
                return Outcome.Failed(se.message ?: "Blocked insecure URL", existingBytes, knownTotalBytes)
            } catch (e: IOException) {
                val saved = if (partFile.exists()) partFile.length() else existingBytes
                // Reset retry budget whenever we made real forward progress (> 256 KB) on this connection!
                if (saved - existingBytes >= 262_144L) {
                    attempt = 0
                }
                if (attempt < maxRetries && currentCoroutineContext().isActive) {
                    val delayMs = (RETRY_BACKOFF_MS[attempt.coerceAtMost(RETRY_BACKOFF_MS.lastIndex)] * retryDelayScaleMs)
                        .coerceAtLeast(10L)
                    attempt++
                    onProgress(
                        ProgressEvent(
                            bytesDownloaded = saved,
                            totalBytes = knownTotalBytes,
                            speedBytesPerSec = 0L,
                            statusText = "Network interrupted at ${formatBytes(saved)} — auto-resuming (retry $attempt/$maxRetries)...",
                            isRetrying = true
                        )
                    )
                    delay(delayMs)
                    continue
                }
                val errMsg = e.localizedMessage ?: e.javaClass.simpleName
                return Outcome.Failed(
                    message = "Network error ($errMsg). Saved ${formatBytes(saved)} — tap Resume to continue.",
                    bytesSaved = saved,
                    totalBytes = knownTotalBytes
                )
            } catch (e: Exception) {
                val saved = if (partFile.exists()) partFile.length() else existingBytes
                return Outcome.Failed(
                    message = e.localizedMessage ?: "Download error",
                    bytesSaved = saved,
                    totalBytes = knownTotalBytes
                )
            } finally {
                try { connection?.disconnect() } catch (_: Throwable) {}
            }
        }
    }

    private fun promoteAndValidate(
        partFile: File,
        metaFile: File,
        finalFile: File,
        totalBytes: Long,
        validator: (File) -> Boolean
    ): Outcome {
        if (!partFile.exists()) {
            return Outcome.Failed("Temporary download file missing before validation.", 0L, totalBytes)
        }
        if (!validator(partFile)) {
            // Corrupt/invalid payload (e.g. HTML error page) — discard so next retry downloads cleanly
            partFile.delete()
            metaFile.delete()
            return Outcome.Failed("Downloaded file failed integrity/format verification.", 0L, totalBytes)
        }
        if (finalFile.exists()) finalFile.delete()
        if (!partFile.renameTo(finalFile)) {
            partFile.copyTo(finalFile, overwrite = true)
            partFile.delete()
        }
        metaFile.delete()
        return Outcome.Success(finalFile, finalFile.length())
    }

    fun formatBytes(bytes: Long): String {
        if (bytes < 0L) return "0 B"
        val kb = bytes / 1024.0
        val mb = kb / 1024.0
        val gb = mb / 1024.0
        return when {
            gb >= 1.0 -> String.format(java.util.Locale.US, "%.2f GB", gb)
            mb >= 1.0 -> String.format(java.util.Locale.US, "%.1f MB", mb)
            kb >= 1.0 -> String.format(java.util.Locale.US, "%.0f KB", kb)
            else -> "$bytes B"
        }
    }
}
