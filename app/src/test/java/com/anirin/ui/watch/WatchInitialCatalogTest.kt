package com.anirin.ui.watch

import com.anirin.data.model.Category
import com.anirin.data.model.EpisodeItem
import com.anirin.data.model.EpisodesResult
import com.anirin.data.model.ProviderData
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test

class WatchInitialCatalogTest {
    private fun catalog(name: String, sub: Int = 25, dub: Int = 0) = EpisodesResult(listOf(
        ProviderData(name, rows(sub), rows(dub)),
    ))
    private fun rows(count: Int) = (1..count).map { EpisodeItem("id-$it", it.toDouble(), null, null, false) }

    @Test fun `ready preferred partial starts before slower providers`() = runBlocking {
        val waiting = CompletableDeferred<EpisodesResult>()
        val partial = catalog("animeav1")
        val selected = awaitInitialProviderCatalog(MutableStateFlow(partial), waiting) {
            nativeCatalogCanStartWatch(it, "animeav1", Category.SUB, 2.0, false)
        }
        assertEquals(partial, selected)
        assertFalse(waiting.isCompleted)
    }

    @Test fun `missing dub waits for the final catalog`() = runBlocking {
        val partial = catalog("animeav1")
        val complete = catalog("animeav1", dub = 25)
        val selected = awaitInitialProviderCatalog(MutableStateFlow(partial), CompletableDeferred(complete)) {
            nativeCatalogCanStartWatch(it, "animeav1", Category.DUB, 2.0, false)
        }
        assertEquals(complete, selected)
    }
}