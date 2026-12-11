package com.nuvio.tank

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import java.io.IOException

/**
 * Splits unbounded YouTube (`googlevideo.com`, 2 MB chunks) and progressive Debrid/VOD
 * HTTP streams (`chunkAllVodHttp = true`, 8 MB chunks) into sequential HTTP Range chunks.
 *
 * Benefits:
 * - Bypasses single-stream CDN throttling and silent idle-socket drops
 * - Silently reconnects mid-chunk on transient Wi-Fi/TCP timeouts without interrupting ExoPlayer
 * - Automatically falls back to pass-through if a server ignores Range (returns 200 OK)
 * - Never touches HLS (.m3u8), DASH (.mpd), or Live TV streams
 */
@OptIn(UnstableApi::class)
class ChunkedYouTubeDataSource(
    private val upstream: DataSource,
    private val chunkSizeBytes: Long = DEFAULT_CHUNK_SIZE_BYTES,
    private val chunkAllVodHttp: Boolean = false
) : DataSource {

    class Factory(
        private val upstreamFactory: DataSource.Factory,
        private val chunkSizeBytes: Long = DEFAULT_CHUNK_SIZE_BYTES,
        private val chunkAllVodHttp: Boolean = false
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource =
            ChunkedYouTubeDataSource(upstreamFactory.createDataSource(), chunkSizeBytes, chunkAllVodHttp)
    }

    private var baseDataSpec: DataSpec? = null
    private var isChunked = false
    private var upstreamOpen = false
    private var nextPosition = 0L
    private var logicalBytesRemaining = C.LENGTH_UNSET.toLong()
    private var totalResourceLength = C.LENGTH_UNSET.toLong()

    override fun addTransferListener(transferListener: TransferListener) {
        upstream.addTransferListener(transferListener)
    }

    @Throws(IOException::class)
    override fun open(dataSpec: DataSpec): Long {
        closeUpstreamQuietly()
        baseDataSpec = dataSpec
        nextPosition = dataSpec.position
        totalResourceLength = C.LENGTH_UNSET.toLong()
        logicalBytesRemaining = C.LENGTH_UNSET.toLong()

        val shouldChunk = shouldChunkDataSpec(dataSpec)
        isChunked = shouldChunk

        if (!shouldChunk) {
            val len = upstream.open(dataSpec)
            upstreamOpen = true
            return len
        }

        val requestedLen = dataSpec.length
        val firstChunkLen = if (requestedLen != C.LENGTH_UNSET.toLong()) {
            minOf(chunkSizeBytes, requestedLen)
        } else {
            chunkSizeBytes
        }

        val chunkSpec = dataSpec.buildUpon()
            .setPosition(nextPosition)
            .setLength(firstChunkLen)
            .build()

        val openedLen = upstream.open(chunkSpec)
        upstreamOpen = true

        totalResourceLength = parseTotalLengthFromHeaders(upstream.responseHeaders)

        // If the server ignored Range and returned 200 OK (no Content-Range), switch cleanly to pass-through
        if (totalResourceLength <= 0L && (openedLen == C.LENGTH_UNSET.toLong() || openedLen > firstChunkLen)) {
            isChunked = false
            return openedLen
        }

        logicalBytesRemaining = when {
            requestedLen != C.LENGTH_UNSET.toLong() -> requestedLen
            totalResourceLength > 0L -> (totalResourceLength - nextPosition).coerceAtLeast(0L)
            openedLen != C.LENGTH_UNSET.toLong() && openedLen < firstChunkLen -> openedLen
            else -> C.LENGTH_UNSET.toLong()
        }

        return logicalBytesRemaining
    }

    @Throws(IOException::class)
    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (!isChunked) {
            return upstream.read(buffer, offset, length)
        }
        if (logicalBytesRemaining == 0L) return C.RESULT_END_OF_INPUT

        var attempts = 0
        var lastError: IOException? = null
        while (attempts < 3) {
            attempts++
            if (upstreamOpen) {
                try {
                    val readCount = upstream.read(buffer, offset, length)
                    if (readCount != C.RESULT_END_OF_INPUT) {
                        nextPosition += readCount
                        if (logicalBytesRemaining != C.LENGTH_UNSET.toLong()) {
                            logicalBytesRemaining = (logicalBytesRemaining - readCount).coerceAtLeast(0L)
                        }
                        return readCount
                    }
                    closeUpstreamQuietly()
                } catch (ioe: IOException) {
                    closeUpstreamQuietly()
                    if (isFatalHttpError(ioe)) throw ioe
                    lastError = ioe
                }
            }

            if (logicalBytesRemaining == 0L) return C.RESULT_END_OF_INPUT
            if (totalResourceLength > 0L && nextPosition >= totalResourceLength) {
                logicalBytesRemaining = 0L
                return C.RESULT_END_OF_INPUT
            }

            val spec = baseDataSpec ?: return C.RESULT_END_OF_INPUT
            val nextChunkLen = if (logicalBytesRemaining != C.LENGTH_UNSET.toLong()) {
                minOf(chunkSizeBytes, logicalBytesRemaining)
            } else {
                chunkSizeBytes
            }
            if (nextChunkLen <= 0L) return C.RESULT_END_OF_INPUT

            val nextSpec = spec.buildUpon()
                .setPosition(nextPosition)
                .setLength(nextChunkLen)
                .build()

            try {
                upstream.open(nextSpec)
                upstreamOpen = true
                lastError = null
                if (totalResourceLength <= 0L) {
                    val parsed = parseTotalLengthFromHeaders(upstream.responseHeaders)
                    if (parsed > 0L) {
                        totalResourceLength = parsed
                        if (logicalBytesRemaining == C.LENGTH_UNSET.toLong()) {
                            logicalBytesRemaining = (parsed - nextPosition).coerceAtLeast(0L)
                        }
                    }
                }
            } catch (e: HttpDataSource.InvalidResponseCodeException) {
                closeUpstreamQuietly()
                if (e.responseCode == 416) {
                    logicalBytesRemaining = 0L
                    return C.RESULT_END_OF_INPUT
                }
                if (isFatalHttpError(e)) throw e
                lastError = e
            } catch (ioe: IOException) {
                closeUpstreamQuietly()
                lastError = ioe
            }
        }
        if (lastError != null) throw lastError
        return C.RESULT_END_OF_INPUT
    }

    override fun getUri(): Uri? = upstream.uri ?: baseDataSpec?.uri

    override fun getResponseHeaders(): Map<String, List<String>> = upstream.responseHeaders

    @Throws(IOException::class)
    override fun close() {
        baseDataSpec = null
        isChunked = false
        logicalBytesRemaining = C.LENGTH_UNSET.toLong()
        totalResourceLength = C.LENGTH_UNSET.toLong()
        if (upstreamOpen) {
            upstreamOpen = false
            upstream.close()
        }
    }

    private fun closeUpstreamQuietly() {
        if (upstreamOpen) {
            upstreamOpen = false
            runCatching { upstream.close() }
        }
    }

    private fun isFatalHttpError(ioe: IOException): Boolean {
        val code = (ioe as? HttpDataSource.InvalidResponseCodeException)?.responseCode ?: return false
        return code == 401 || code == 403 || code == 404 || code == 410
    }

    private fun shouldChunkDataSpec(dataSpec: DataSpec): Boolean {
        if (dataSpec.httpMethod != DataSpec.HTTP_METHOD_GET) return false
        val uri = dataSpec.uri
        val scheme = uri.scheme.orEmpty().lowercase()
        if (scheme != "http" && scheme != "https") return false
        val raw = uri.toString().lowercase()
        if (raw.contains(".m3u8") || raw.contains(".mpd") || raw.contains("manifest/hls")) return false
        if (uri.getQueryParameter("range") != null) return false

        val host = uri.host.orEmpty().lowercase()
        if (host.contains("googlevideo.com")) return true
        if (!chunkAllVodHttp) return false

        // Skip caption/subtitle files and raw TS streams
        val path = uri.path.orEmpty().lowercase()
        if (path.endsWith(".srt") || path.endsWith(".vtt") || path.endsWith(".ass") || path.endsWith(".ts")) {
            return false
        }
        return true
    }

    private fun parseTotalLengthFromHeaders(headers: Map<String, List<String>>): Long {
        val contentRange = headers.entries.firstOrNull { it.key.equals("Content-Range", ignoreCase = true) }
            ?.value?.firstOrNull()
            ?: return C.LENGTH_UNSET.toLong()
        val totalPart = contentRange.substringAfter("/", "").trim()
        return totalPart.toLongOrNull()?.takeIf { it > 0L } ?: C.LENGTH_UNSET.toLong()
    }

    companion object {
        const val DEFAULT_CHUNK_SIZE_BYTES = 2L * 1024L * 1024L // 2 MB chunks for YouTube
        const val VOD_CHUNK_SIZE_BYTES = 8L * 1024L * 1024L     // 8 MB chunks for Movies/TV/Debrid
    }
}
