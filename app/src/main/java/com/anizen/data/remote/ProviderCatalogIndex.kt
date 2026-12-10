package com.anizen.data.remote

import com.anizen.data.cache.AppCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.KSerializer

/**
 * Persistent cache for stable provider catalog routes, keyed by AniList identity.
 *
 * The cached values are provider ficha/episode metadata, never resolved media streams. This lets
 * availability checks and playback reuse the same confirmed title and episode mapping after an
 * app restart, while playback still resolves expiring CDN URLs on demand.
 */
internal class ProviderCatalogIndex(private val cache: AppCache) {
    fun <T> getIfFresh(
        providerId: String,
        anilistId: Int,
        schemaVersion: Int,
        serializer: KSerializer<T>,
    ): T? = runBlocking(Dispatchers.IO) {
        cache.getIfFresh(cacheKey(providerId, anilistId, schemaVersion), serializer)
    }

    fun <T> getOrResolve(
        providerId: String,
        anilistId: Int,
        schemaVersion: Int,
        serializer: KSerializer<T>,
        staleForMs: Long = CATALOG_STALE_MS,
        resolve: () -> T,
    ): T = runBlocking(Dispatchers.IO) {
        cache.getOrFetch(
            key = cacheKey(providerId, anilistId, schemaVersion),
            serializer = serializer,
            ttlMs = CATALOG_TTL_MS,
            staleForMs = staleForMs,
        ) { resolve() }
    }

    private fun cacheKey(providerId: String, anilistId: Int, schemaVersion: Int): String =
        "provider-catalog:v1:$providerId:$schemaVersion:$anilistId"

    private companion object {
        // Catalog pages change much less often than their signed media URLs. Keep a useful offline
        // index for a day, then refresh it in the background while stale data remains usable.
        const val CATALOG_TTL_MS = 6L * 60 * 60 * 1000
        const val CATALOG_STALE_MS = 24L * 60 * 60 * 1000
    }
}
