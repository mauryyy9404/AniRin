package com.anizen.ui.watch

import com.anizen.data.ProviderCatalog
import com.anizen.data.model.Category
import com.anizen.data.model.EpisodesResult
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.selects.select

/**
 * A single episode index remains available for jumping and Next. Other providers' full catalogs
 * are optional until playback needs a fallback or the viewer opens the source picker.
 * Use the same boundary as the episode browser's first full range.
 */
internal fun deferWatchSupplementalCatalog(isTv: Boolean, episodeCount: Int): Boolean =
    isTv && episodeCount > com.anizen.ui.components.EPISODE_BLOCK_SIZE

internal fun nativeCatalogCanStartWatch(
    catalog: EpisodesResult,
    preferred: String,
    category: Category,
    number: Double?,
    preferDub: Boolean,
): Boolean {
    val wanted = if (preferDub) Category.DUB else category
    val episodes = catalog.provider(preferred)
        ?.episodes(ProviderCatalog.dubCapableCategory(preferred, wanted)).orEmpty()
    // If dub is missing, keep waiting: another provider may have it. The normal category
    // fallback can decide on sub once the initial catalogues have both had their chance.
    return episodes.isNotEmpty() && (number == null || episodes.any { it.number == number })
}

/** Whether any server in [catalog] lists [number] in the category this launch wants. */
internal fun catalogCarriesEpisode(
    catalog: EpisodesResult,
    category: Category,
    number: Double?,
    preferDub: Boolean,
): Boolean {
    val wanted = if (preferDub) Category.DUB else category
    return catalog.providers.any { provider ->
        val episodes = provider.episodes(ProviderCatalog.dubCapableCategory(provider.name, wanted))
        episodes.isNotEmpty() && (number == null || episodes.any { it.number == number })
    }
}

/** Start once a partial response carries the requested episode and audio. */
internal suspend fun awaitInitialProviderCatalog(
    partials: StateFlow<EpisodesResult>,
    completed: Deferred<EpisodesResult>,
    canStart: (EpisodesResult) -> Boolean,
): EpisodesResult = coroutineScope {
    val firstMatch = async { partials.first(canStart) }
    try {
        select {
            firstMatch.onAwait { it }
            completed.onAwait { it }
        }
    } finally {
        firstMatch.cancel()
    }
}