package com.anizen.data

import com.anizen.data.model.SourcesResult
import com.anizen.data.model.StreamItem
import java.io.IOException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class AutomaticFallbackTest {
    private fun candidate(name: String) = ProviderSourceCandidate(name, "$name/1")
    private fun playable(name: String) = SourcesResult(
        listOf(StreamItem("https://$name/video.mkv", "mkv", null, null, null, true, null, null)),
        emptyList(), null, null,
    )

    private suspend fun race(
        names: List<String>,
        load: suspend (ProviderSourceCandidate) -> SourcesResult,
    ) = resolveWithAutomaticFallbacks(names.map(::candidate), ProviderCatalog.automaticFallbackProviders) { phase ->
        resolveProviderCandidatesHedged(
            candidates = phase,
            excludedProviders = emptySet(),
            maxAttempts = 5,
            hedgeDelayMs = 10,
            attemptTimeoutMsFor = { 1_000L },
            load = load,
        )
    }

    @Test fun `fast quota host cannot hedge ahead of a working regular provider`() = runBlocking {
        val started = mutableListOf<String>()
        val result = race(listOf("japanpaw", "animeav1")) {
            started += it.provider
            delay(70)
            playable(it.provider)
        }
        assertEquals("animeav1", result.resolved?.provider)
        assertEquals(listOf("animeav1"), started)
    }

    @Test fun `backup starts after regular providers fail and retains their diagnostics`() = runBlocking {
        val events = mutableListOf<String>()
        val result = race(listOf("japanpaw", "animeav1", "jkanime")) {
            if (it.provider == "japanpaw") {
                assertTrue(events.containsAll(listOf("animeav1 failed", "jkanime failed")))
                playable(it.provider)
            } else {
                delay(40)
                events += "${it.provider} failed"
                throw IOException("unavailable")
            }
        }
        assertEquals("japanpaw", result.resolved?.provider)
        assertEquals(setOf("animeav1", "jkanime"), result.unavailableProviders)
    }

    @Test fun `a title only present on the backup can still play`() = runBlocking {
        val result = race(listOf("japanpaw")) { playable(it.provider) }
        assertEquals("japanpaw", result.resolved?.provider)
    }
}
