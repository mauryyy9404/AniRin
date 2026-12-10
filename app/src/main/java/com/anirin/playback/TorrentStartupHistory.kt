package com.anirin.playback

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.util.LruCache
import org.json.JSONObject

internal object TorrentStartupHistory {
    private data class Sample(
        val firstBytesMs: Long? = null,
        val firstFrameMs: Long? = null,
        val playableMs: Long? = null,
        val failed: Boolean = false,
        val stalledAfterStart: Boolean = false,
        val measuredAt: Long = System.currentTimeMillis(),
    )
    private val samples = LruCache<String, Sample>(96)
    private var preferences: SharedPreferences? = null
    private var loaded = false

    @Synchronized
    fun initialize(context: Context) {
        preferences = context.getSharedPreferences("torrent_startup_history", Context.MODE_PRIVATE)
    }

    private fun fresh(sample: Sample, now: Long) =
        now - sample.measuredAt in 0..(if (sample.stalledAfterStart) 120 else 15) * 60_000L

    private fun load() {
        if (loaded) return
        val store = preferences ?: return
        loaded = true
        val json = runCatching { JSONObject(store.getString("samples", "{}").orEmpty()) }.getOrNull() ?: return
        val now = System.currentTimeMillis()
        json.keys().asSequence().mapNotNull { key ->
            val value = json.optJSONObject(key) ?: return@mapNotNull null
            val sample = Sample(
                firstBytesMs = value.optLong("latency", -1).takeIf { it >= 0 },
                firstFrameMs = value.optLong("frame", -1).takeIf { it >= 0 },
                playableMs = value.optLong("playable", -1).takeIf { it >= 0 },
                failed = value.optBoolean("failed"),
                stalledAfterStart = value.optBoolean("stalled"),
                measuredAt = value.optLong("at"),
            )
            if (fresh(sample, now)) key to sample else null
        }.sortedBy { it.second.measuredAt }.forEach { (key, sample) -> samples.put(key, sample) }
    }

    private fun record(key: String, sample: Sample) {
        load()
        samples.put(key, sample)
        val json = JSONObject()
        for ((id, entry) in samples.snapshot()) {
            if (!fresh(entry, sample.measuredAt)) continue
            json.put(id, JSONObject().put("latency", entry.firstBytesMs ?: -1L)
                .put("frame", entry.firstFrameMs ?: -1L).put("playable", entry.playableMs ?: -1L)
                .put("failed", entry.failed).put("stalled", entry.stalledAfterStart).put("at", entry.measuredAt))
        }
        preferences?.edit()?.putString("samples", json.toString())?.apply()
    }

    private fun key(uri: Uri): String? {
        if (uri.scheme != ANIMETOSHO_SCHEME) return null
        val hash = uri.getQueryParameter("magnet")?.substringBefore('&') ?: return null
        return "$hash|${uri.getQueryParameter("file").orEmpty()}"
    }

    @Synchronized
    fun recordFirstBytes(uri: Uri, elapsedMs: Long) {
        val key = key(uri) ?: return
        load()
        val now = System.currentTimeMillis()
        val previous = samples.get(key)?.takeIf { fresh(it, now) } ?: Sample()
        record(key, previous.copy(firstBytesMs = elapsedMs, measuredAt = now))
    }

    @Synchronized
    fun recordFirstFrame(uri: Uri, elapsedMs: Long) {
        val key = key(uri) ?: return
        load()
        val now = System.currentTimeMillis()
        val previous = samples.get(key)?.takeIf { fresh(it, now) } ?: Sample()
        record(key, previous.copy(firstFrameMs = elapsedMs, measuredAt = now))
    }

    @Synchronized
    fun recordPlayable(uri: Uri, elapsedMs: Long) {
        val key = key(uri) ?: return
        load()
        val now = System.currentTimeMillis()
        val previous = samples.get(key)?.takeIf { fresh(it, now) } ?: Sample()
        record(key, previous.copy(playableMs = elapsedMs, failed = false, stalledAfterStart = false, measuredAt = now))
    }

    @Synchronized
    fun recordFailure(uri: Uri, stalledAfterStart: Boolean = false) {
        val key = key(uri) ?: return
        record(key, Sample(failed = true, stalledAfterStart = stalledAfterStart))
    }

    @Synchronized
    fun priority(url: String): Long {
        if (!url.startsWith("$ANIMETOSHO_SCHEME:")) return UNKNOWN_MS
        val uri = Uri.parse(url)
        val key = key(uri) ?: return UNKNOWN_MS
        load()
        val sample = samples.get(key)?.takeIf { fresh(it, System.currentTimeMillis()) }
        val languagePenalty = if (uri.getQueryParameter("latinText") == "false") 60_000L else 0L
        val failurePenalty = if (sample?.failed == true) 120_000L else 0L
        val latency = when {
            sample?.playableMs != null -> sample.playableMs.coerceAtMost(19_999L)
            sample?.firstFrameMs != null -> 20_000L + sample.firstFrameMs.coerceAtMost(9_999L)
            sample?.firstBytesMs != null -> 30_000L + sample.firstBytesMs.coerceAtMost(9_999L)
            else -> UNKNOWN_MS
        }
        return failurePenalty + languagePenalty + latency
    }

    private const val UNKNOWN_MS = 35_000L
}
