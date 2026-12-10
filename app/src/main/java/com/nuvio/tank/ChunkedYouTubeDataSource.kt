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
 * Splits unbounded YouTube (`googlevideo.com`) progressive/adaptive requests into
 * sequential 2 MB HTTP Range chunks to bypass YouTube's single-stream CDN throttling
 * (the same proven approach used by SmartTube and NewPipe).
 * Non-YouTube URLs and HLS manifests pass through unmodified.
 */
@OptIn(UnstableApi::class)
class ChunkedYouTubeDataSource(
    private val upstream: DataSource,
    private val chunkSizeBytes: Long = DEFAULT_CHUNK_SIZE_BYTES
) : DataSource {

    class Factory(
        private val upstreamFactory: DataSource.Factory,
        private val chunkSizeBytes: Long = DEFAULT_CHUNK_SIZE_BYTES
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource =
            ChunkedYouTubeDataSource(upstreamFactory.createDataSource(), chunkSizeBytes)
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
        while (attempts < 2) {
            attempts++
            if (upstreamOpen) {
                val readCount = upstream.read(buffer, offset, length)
                if (readCount != C.RESULT_END_OF_INPUT) {
                    nextPosition += readCount
                    if (logicalBytesRemaining != C.LENGTH_UNSET.toLong()) {
                        logicalBytesRemaining = (logicalBytesRemaining - readCount).coerceAtLeast(0L)
                    }
                    return readCount
                }
                closeUpstreamQuietly()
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
                if (e.responseCode == 416) {
                    logicalBytesRemaining = 0L
                    return C.RESULT_END_OF_INPUT
                }
                throw e
            }
        }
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

    private fun parseTotalLengthFromHeaders(headers: Map<String, List<String>>): Long {
        val contentRange = headers.entries.firstOrNull { it.key.equals("Content-Range", ignoreCase = true) }
            ?.value?.firstOrNull()
            ?: return C.LENGTH_UNSET.toLong()
        val totalPart = contentRange.substringAfter("/", "").trim()
        return totalPart.toLongOrNull()?.takeIf { it > 0L } ?: C.LENGTH_UNSET.toLong()
    }

    companion object {
        const val DEFAULT_CHUNK_SIZE_BYTES = 2L * 1024L * 1024L // 2 MB chunks
    }
}
