package com.nuvio.tank

import android.content.Context
import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

/**
 * Shared focus-debounced YouTube stream prefetcher with an 8-entry 10-minute TTL cache,
 * single-active speculative prefetch cap (protecting Cortex-A7 CPU & avoiding 429s),
 * and in-flight deduplication so pressing Play starts near-instantly.
 */
object YouTubeStreamPrefetcher {
    private const val DEBOUNCE_MS = 650L
    private const val TTL_MS = 10L * 60_000L
    private const val MAX_ENTRIES = 8

    private data class CacheEntry(
        val value: YouTubeResolvedPlayback,
        val storedAtMs: Long
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val cache = ConcurrentHashMap<String, CacheEntry>()
    private val inFlight = ConcurrentHashMap<String, Deferred<YouTubeResolvedPlayback>>()

    @Volatile
    private var focusJob: Job? = null

    @Volatile
    private var activeSpeculativeVid: String? = null

    @Volatile
    private var activeSpeculativeDeferred: Deferred<YouTubeResolvedPlayback>? = null

    fun onVideoFocused(context: Context, videoIdOrUrl: String) {
        val vid = YouTubeEngine.extractVideoId(videoIdOrUrl)
        if (vid.isBlank()) return
        focusJob?.cancel()
        if (peekFresh(vid) != null || inFlight.containsKey(vid)) return
        val appCtx = context.applicationContext
        focusJob = scope.launch {
            delay(DEBOUNCE_MS)
            // Cancel any previous speculative scrape so at most 1 background prefetch runs at a time
            val prevVid = activeSpeculativeVid
            if (prevVid != null && prevVid != vid) {
                activeSpeculativeDeferred?.cancel()
                inFlight.remove(prevVid)
            }
            val def = startOrJoin(appCtx, vid)
            activeSpeculativeVid = vid
            activeSpeculativeDeferred = def
        }
    }

    fun cancelPendingFocus(exceptVideoId: String? = null) {
        focusJob?.cancel()
        focusJob = null
        val keepVid = exceptVideoId?.let { YouTubeEngine.extractVideoId(it) }
        val prevVid = activeSpeculativeVid
        if (prevVid != null && prevVid != keepVid) {
            activeSpeculativeDeferred?.cancel()
            inFlight.remove(prevVid)
            activeSpeculativeVid = null
            activeSpeculativeDeferred = null
        }
    }

    fun peekFresh(videoIdOrUrl: String): YouTubeResolvedPlayback? {
        val vid = YouTubeEngine.extractVideoId(videoIdOrUrl)
        val entry = cache[vid] ?: return null
        if (SystemClock.elapsedRealtime() - entry.storedAtMs > TTL_MS) {
            cache.remove(vid)
            return null
        }
        return entry.value
    }

    suspend fun getOrResolve(context: Context, videoIdOrUrl: String): YouTubeResolvedPlayback {
        val vid = YouTubeEngine.extractVideoId(videoIdOrUrl)
        peekFresh(vid)?.let { return it }
        // Promote active speculative job if it matches the clicked video so cancelPendingFocus won't kill it
        if (activeSpeculativeVid == vid) {
            activeSpeculativeVid = null
            activeSpeculativeDeferred = null
        }
        return startOrJoin(context.applicationContext, vid).await()
    }

    fun clear() {
        cancelPendingFocus()
        cache.clear()
        inFlight.values.forEach { it.cancel() }
        inFlight.clear()
    }

    private fun startOrJoin(appCtx: Context, vid: String): Deferred<YouTubeResolvedPlayback> {
        inFlight[vid]?.let { if (!it.isCancelled) return it }
        val deferred = scope.async {
            try {
                val resolved = YouTubeEngine.resolvePlayback(appCtx, vid)
                if (resolved.streams.isNotEmpty()) {
                    evictIfNeeded()
                    cache[vid] = CacheEntry(resolved, SystemClock.elapsedRealtime())
                }
                resolved
            } finally {
                inFlight.remove(vid)
                if (activeSpeculativeVid == vid) {
                    activeSpeculativeVid = null
                    activeSpeculativeDeferred = null
                }
            }
        }
        inFlight[vid] = deferred
        return deferred
    }

    private fun evictIfNeeded() {
        while (cache.size >= MAX_ENTRIES) {
            val oldestKey = cache.entries.minByOrNull { it.value.storedAtMs }?.key ?: return
            cache.remove(oldestKey)
        }
    }
}
