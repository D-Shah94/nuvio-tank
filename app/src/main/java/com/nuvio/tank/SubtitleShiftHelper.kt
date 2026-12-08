package com.nuvio.tank

import android.content.Context
import android.net.Uri
import androidx.media3.common.MimeTypes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.io.File

object SubtitleShiftHelper {
    private const val MAX_SUB_BYTES = 2 * 1024 * 1024 // 2 MB cap for 1 GB RAM safety

    private val CUE_LINE_REGEX = Regex(
        """(\d{1,2}:)?(\d{2}):(\d{2})([.,])(\d{3})(\s*-->\s*)(\d{1,2}:)?(\d{2}):(\d{2})([.,])(\d{3})"""
    )

    @Volatile
    private var cachedUrl: String = ""

    @Volatile
    private var cachedText: String = ""

    suspend fun prepareShiftedSubtitle(
        context: Context,
        subtitleUrl: String,
        offsetMs: Long
    ): Pair<Uri, String>? = withContext(Dispatchers.IO) {
        val rawText = if (subtitleUrl == cachedUrl && cachedText.isNotEmpty()) {
            cachedText
        } else {
            val downloaded = downloadBounded(subtitleUrl) ?: return@withContext null
            cachedUrl = subtitleUrl
            cachedText = downloaded
            downloaded
        }

        val isVtt = rawText.trimStart('\uFEFF', ' ', '\n', '\r').startsWith("WEBVTT", ignoreCase = true) ||
            subtitleUrl.lowercase().contains(".vtt") ||
            subtitleUrl.lowercase().contains("fmt=vtt")

        val shiftedText = if (offsetMs == 0L) rawText else shiftTimestamps(rawText, offsetMs, isVtt)
        val ext = if (isVtt) "vtt" else "srt"
        val mime = if (isVtt) MimeTypes.TEXT_VTT else MimeTypes.APPLICATION_SUBRIP

        // Single reusable file per format so cacheDir never grows
        val outFile = File(context.cacheDir, "nuvio_shifted_sub.$ext")
        runCatching {
            outFile.writeText(shiftedText, Charsets.UTF_8)
            Uri.fromFile(outFile) to mime
        }.getOrNull()
    }

    private fun downloadBounded(url: String): String? = runCatching {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "NuvioTank/0.5")
            .build()
        NetworkClient.httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return@use null
            val stream = resp.body?.byteStream() ?: return@use null
            val baos = ByteArrayOutputStream(32 * 1024)
            val buf = ByteArray(8192)
            var total = 0
            while (total < MAX_SUB_BYTES) {
                val n = stream.read(buf)
                if (n <= 0) break
                val take = n.coerceAtMost(MAX_SUB_BYTES - total)
                baos.write(buf, 0, take)
                total += take
            }
            baos.toString("UTF-8")
        }
    }.getOrNull()

    private fun shiftTimestamps(content: String, offsetMs: Long, isVtt: Boolean): String {
        val sep = if (isVtt) '.' else ','
        return CUE_LINE_REGEX.replace(content) { m ->
            val h1 = m.groupValues[1].removeSuffix(":").toLongOrNull() ?: 0L
            val m1 = m.groupValues[2].toLongOrNull() ?: 0L
            val s1 = m.groupValues[3].toLongOrNull() ?: 0L
            val ms1 = m.groupValues[5].toLongOrNull() ?: 0L
            val arrow = m.groupValues[6]

            val h2 = m.groupValues[7].removeSuffix(":").toLongOrNull() ?: 0L
            val m2 = m.groupValues[8].toLongOrNull() ?: 0L
            val s2 = m.groupValues[9].toLongOrNull() ?: 0L
            val ms2 = m.groupValues[11].toLongOrNull() ?: 0L

            val startTotal = (h1 * 3_600_000L + m1 * 60_000L + s1 * 1_000L + ms1 + offsetMs).coerceAtLeast(0L)
            val endTotal = (h2 * 3_600_000L + m2 * 60_000L + s2 * 1_000L + ms2 + offsetMs)
                .coerceAtLeast(startTotal + 100L)

            "${formatTs(startTotal, sep)}$arrow${formatTs(endTotal, sep)}"
        }
    }

    private fun formatTs(totalMs: Long, sep: Char): String {
        val hrs = totalMs / 3_600_000L
        val mins = (totalMs % 3_600_000L) / 60_000L
        val secs = (totalMs % 60_000L) / 1_000L
        val ms = totalMs % 1_000L
        return String.format("%02d:%02d:%02d%c%03d", hrs, mins, secs, sep, ms)
    }
}
