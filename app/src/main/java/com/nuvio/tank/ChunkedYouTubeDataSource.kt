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
import java.io.InterruptedIOException
import java.net.SocketTimeoutException

/**
 * Splits unbounded YouTube (`googlevideo.com`) progressive/adaptive requests into
 * sequential 2 MB HTTP Range chunks to bypass YouTube's single-stream CDN throttling.
 * Non-YouTube URLs and HLS manifests pass through unmodified.
 */
@OptIn(UnstableApi::class)
class ChunkedYouTubeDataSource(
    private val upstream: DataSource,
    private val chunkSizeBytes: Long = DEFAULT_CHUNK_SIZE_BYTES,
    private val onBytesRead: ((Int) -> Unit)? = null
) : DataSource {

    class Factory(
        private val upstreamFactory: DataSource.Factory,
        private val chunkSizeBytes: Long = DEFAULT_CHUNK_SIZE_BYTES,
        private val onBytesRead: ((Int) -> Unit)? = null
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource =
            ChunkedYouTubeDataSource(upstreamFactory.createDataSource(), chunkSizeBytes, onBytesRead)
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
            val n = upstream.read(buffer, offset, length)
            if (n > 0) onBytesRead?.invoke(n)
            return n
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
                        if (readCount > 0) onBytesRead?.invoke(readCount)
                        return readCount
                    }
                    closeUpstreamQuietly()
                } catch (ioe: IOException) {
                    closeUpstreamQuietly()
                    if (isCancelledOrFatal(ioe)) throw ioe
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
                if (isCancelledOrFatal(e)) throw e
                lastError = e
            } catch (ioe: IOException) {
                closeUpstreamQuietly()
                if (isCancelledOrFatal(ioe)) throw ioe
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

    private fun shouldChunkDataSpec(dataSpec: DataSpec): Boolean {
        if (dataSpec.httpMethod != DataSpec.HTTP_METHOD_GET) return false
        val uri = dataSpec.uri
        val host = uri.host.orEmpty().lowercase()
        if (!host.contains("googlevideo.com")) return false
        val raw = uri.toString().lowercase()
        if (raw.contains(".m3u8") || raw.contains("manifest/hls")) return false
        if (uri.getQueryParameter("range") != null) return false
        return true
    }

    companion object {
        const val DEFAULT_CHUNK_SIZE_BYTES = 2L * 1024L * 1024L // 2 MB chunks for YouTube
    }
}

/**
 * Continuous single-stream HTTP/1.1 DataSource for Movies/TV/Anime (Real-Debrid, TorBox, etc.).
 *
 * Unlike fixed-size chunking, this keeps ONE uninterrupted TCP/TLS stream open at full TCP window
 * speed (zero inter-chunk round-trips or Cortex-A7 TLS re-handshakes), and ONLY issues a seamless
 * `Range: bytes=<nextPos>-` reconnect if an actual socket drop, timeout, or premature EOF occurs.
 */
@OptIn(UnstableApi::class)
class ResumableVodDataSource(
    private val upstream: DataSource,
    private val onBytesRead: ((Int) -> Unit)? = null
) : DataSource {

    class Factory(
        private val upstreamFactory: DataSource.Factory,
        private val onBytesRead: ((Int) -> Unit)? = null
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource =
            ResumableVodDataSource(upstreamFactory.createDataSource(), onBytesRead)
    }

    private var baseDataSpec: DataSpec? = null
    private var canResume = false
    private var upstreamOpen = false
    private var nextPosition = 0L
    private var bytesRemaining = C.LENGTH_UNSET.toLong()

    override fun addTransferListener(transferListener: TransferListener) {
        upstream.addTransferListener(transferListener)
    }

    @Throws(IOException::class)
    override fun open(dataSpec: DataSpec): Long {
        closeUpstreamQuietly()
        baseDataSpec = dataSpec
        nextPosition = dataSpec.position
        bytesRemaining = dataSpec.length

        val openedLen = upstream.open(dataSpec)
        upstreamOpen = true

        if (bytesRemaining == C.LENGTH_UNSET.toLong() && openedLen != C.LENGTH_UNSET.toLong()) {
            bytesRemaining = openedLen
        }
        canResume = isResumableVodSpec(dataSpec)
        return openedLen
    }

    @Throws(IOException::class)
    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (!canResume) {
            val n = upstream.read(buffer, offset, length)
            if (n > 0) onBytesRead?.invoke(n)
            return n
        }
        if (bytesRemaining == 0L) return C.RESULT_END_OF_INPUT

        var retries = 0
        var lastError: IOException? = null
        while (retries <= MAX_MIDSTREAM_RETRIES) {
            if (upstreamOpen) {
                try {
                    val count = upstream.read(buffer, offset, length)
                    if (count != C.RESULT_END_OF_INPUT) {
                        nextPosition += count
                        if (bytesRemaining != C.LENGTH_UNSET.toLong()) {
                            bytesRemaining = (bytesRemaining - count).coerceAtLeast(0L)
                        }
                        if (count > 0) onBytesRead?.invoke(count)
                        return count
                    }
                    closeUpstreamQuietly()
                    // Genuine EOF when remaining length is exhausted or unknown
                    if (bytesRemaining <= 0L) {
                        return C.RESULT_END_OF_INPUT
                    }
                    // Premature TCP FIN mid-movie -> fall through and resume from exact byte offset
                    lastError = IOException("Premature EOF with $bytesRemaining bytes remaining")
                } catch (ioe: IOException) {
                    closeUpstreamQuietly()
                    if (isCancelledOrFatal(ioe)) throw ioe
                    lastError = ioe
                }
            }

            if (retries >= MAX_MIDSTREAM_RETRIES) break
            val spec = baseDataSpec ?: break

            val backoffMs = when (retries) {
                0 -> 350L
                1 -> 900L
                else -> 1800L
            }
            retries++
            try {
                Thread.sleep(backoffMs)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                throw lastError ?: InterruptedIOException("Resume interrupted")
            }

            val resumeSpec = spec.buildUpon()
                .setPosition(nextPosition)
                .setLength(bytesRemaining)
                .build()

            try {
                upstream.open(resumeSpec)
                upstreamOpen = true
                if (nextPosition > 0L && !hasContentRangeHeader(upstream.responseHeaders)) {
                    closeUpstreamQuietly()
                    throw lastError ?: IOException("Server ignored Range resume at byte $nextPosition")
                }
                lastError = null
            } catch (e: HttpDataSource.InvalidResponseCodeException) {
                closeUpstreamQuietly()
                if (e.responseCode == 416) {
                    bytesRemaining = 0L
                    return C.RESULT_END_OF_INPUT
                }
                if (isCancelledOrFatal(e)) throw e
                lastError = e
            } catch (ioe: IOException) {
                closeUpstreamQuietly()
                if (isCancelledOrFatal(ioe)) throw ioe
                lastError = ioe
            }
        }
        throw lastError ?: IOException("Stream disconnected at byte $nextPosition")
    }

    override fun getUri(): Uri? = upstream.uri ?: baseDataSpec?.uri

    override fun getResponseHeaders(): Map<String, List<String>> = upstream.responseHeaders

    @Throws(IOException::class)
    override fun close() {
        baseDataSpec = null
        canResume = false
        bytesRemaining = C.LENGTH_UNSET.toLong()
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

    private fun isResumableVodSpec(dataSpec: DataSpec): Boolean {
        if (dataSpec.httpMethod != DataSpec.HTTP_METHOD_GET) return false
        val uri = dataSpec.uri
        val scheme = uri.scheme.orEmpty().lowercase()
        if (scheme != "http" && scheme != "https") return false
        val raw = uri.toString().lowercase()
        if (raw.contains(".m3u8") || raw.contains(".mpd") || raw.contains("manifest/hls")) return false
        val path = uri.path.orEmpty().lowercase()
        if (path.endsWith(".srt") || path.endsWith(".vtt") || path.endsWith(".ass") || path.endsWith(".ts")) {
            return false
        }
        return true
    }

    companion object {
        private const val MAX_MIDSTREAM_RETRIES = 3
    }
}

/**
 * Lightweight pass-through wrapper for Live TV so byte arrival is observed with zero syscalls.
 */
@OptIn(UnstableApi::class)
class ByteCountingDataSource(
    private val upstream: DataSource,
    private val onBytesRead: (Int) -> Unit
) : DataSource {

    class Factory(
        private val upstreamFactory: DataSource.Factory,
        private val onBytesRead: (Int) -> Unit
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource =
            ByteCountingDataSource(upstreamFactory.createDataSource(), onBytesRead)
    }

    override fun addTransferListener(transferListener: TransferListener) = upstream.addTransferListener(transferListener)
    override fun open(dataSpec: DataSpec): Long = upstream.open(dataSpec)
    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val n = upstream.read(buffer, offset, length)
        if (n > 0) onBytesRead(n)
        return n
    }
    override fun getUri(): Uri? = upstream.uri
    override fun getResponseHeaders(): Map<String, List<String>> = upstream.responseHeaders
    override fun close() = upstream.close()
}

private fun isCancelledOrFatal(ioe: IOException): Boolean {
    if (Thread.currentThread().isInterrupted) return true
    if (ioe is InterruptedIOException && ioe !is SocketTimeoutException) return true
    val code = (ioe as? HttpDataSource.InvalidResponseCodeException)?.responseCode ?: return false
    return code == 401 || code == 403 || code == 404 || code == 410
}

private fun hasContentRangeHeader(headers: Map<String, List<String>>): Boolean =
    headers.keys.any { it.equals("Content-Range", ignoreCase = true) }

private fun parseTotalLengthFromHeaders(headers: Map<String, List<String>>): Long {
    val contentRange = headers.entries.firstOrNull { it.key.equals("Content-Range", ignoreCase = true) }
        ?.value?.firstOrNull()
        ?: return C.LENGTH_UNSET.toLong()
    val totalPart = contentRange.substringAfter("/", "").trim()
    return totalPart.toLongOrNull()?.takeIf { it > 0L } ?: C.LENGTH_UNSET.toLong()
}
