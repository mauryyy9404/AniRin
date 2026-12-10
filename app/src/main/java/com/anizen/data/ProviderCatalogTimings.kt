package com.anizen.data

import android.content.Context
import kotlin.math.roundToLong

/**
 * Device-local history of successful, uncached provider catalog requests. The watch screen uses
 * this to choose a small early-query set; it never changes playback ordering or hides providers
 * from the full catalog pass.
 */
internal class ProviderCatalogTimings(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences(
        "provider_catalog_timings_v1",
        Context.MODE_PRIVATE,
    )

    @Synchronized
    fun record(provider: String, elapsedMs: Long) {
        if (elapsedMs <= 0L || elapsedMs > MAX_SAMPLE_MS) return
        val key = key(provider)
        val values = preferences.getString(key, null)
            ?.split(',')
            ?.mapNotNull(String::toLongOrNull)
            .orEmpty()
        val updated = (values + elapsedMs).takeLast(MAX_SAMPLES)
        preferences.edit().putString(key, updated.joinToString(",")).apply()
    }

    /**
     * Return up to [limit] providers ordered by their measured median response time. Until a
     * provider has [MIN_SAMPLES] fresh observations, its position comes from [fallbackOrder],
     * followed by its stable catalog order. This avoids treating one lucky request as truth.
     */
    @Synchronized
    fun select(
        candidates: List<String>,
        fallbackOrder: List<String>,
        limit: Int = ProviderCatalog.EARLY_CATALOG_PROVIDER_LIMIT,
    ): List<String> {
        if (candidates.size <= limit) return candidates.distinct()
        val fallbackRank = fallbackOrder.withIndex().associate { it.value to it.index }
        return candidates.distinct()
            .withIndex()
            .sortedWith(
                compareBy<IndexedValue<String>> { measuredMedian(it.value) == null }
                    .thenBy { measuredMedian(it.value) ?: Long.MAX_VALUE }
                    .thenBy { fallbackRank[it.value] ?: Int.MAX_VALUE }
                    .thenBy { it.index },
            )
            .take(limit)
            .map { it.value }
    }

    private fun measuredMedian(provider: String): Long? {
        val samples = preferences.getString(key(provider), null)
            ?.split(',')
            ?.mapNotNull(String::toLongOrNull)
            ?.filter { it in 1L..MAX_SAMPLE_MS }
            .orEmpty()
        if (samples.size < MIN_SAMPLES) return null
        val sorted = samples.sorted()
        val middle = sorted.size / 2
        return if (sorted.size % 2 == 1) sorted[middle]
        else ((sorted[middle - 1].toDouble() + sorted[middle]) / 2.0).roundToLong()
    }

    private fun key(provider: String) = "provider.${provider.trim().lowercase()}"

    private companion object {
        const val MIN_SAMPLES = 3
        const val MAX_SAMPLES = 9
        const val MAX_SAMPLE_MS = 60_000L
    }
}
