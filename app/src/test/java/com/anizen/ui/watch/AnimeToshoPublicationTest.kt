package com.anizen.ui.watch

import com.anizen.data.model.SourcesResult
import com.anizen.data.model.StreamItem
import com.anizen.data.remote.animeToshoPublicationLabels
import com.anizen.data.remote.isH264TenBit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import com.anizen.ui.torrent.AnimeToshoSource
import org.junit.Test

class AnimeToshoPublicationTest {
    @Test fun `recognizes TV and absolute numbering for Attack on Titan seasons`() {
        assertEquals(1.0, AnimeToshoSource.episodeInSeriesTitle(17303, "Attack on Titan S04E29-31v2 [1080p]"))
        assertEquals(2.0, AnimeToshoSource.episodeInSeriesTitle(17303, "Attack on Titan E89 [1080p]"))
        assertEquals(1.0, AnimeToshoSource.episodeInSeriesTitle(16177, "Attack on Titan S04E17 [1080p]"))
        assertEquals(12.0, AnimeToshoSource.episodeInSeriesTitle(16177, "Attack on Titan E87 [1080p]"))
        assertNull(AnimeToshoSource.episodeInSeriesTitle(16177, "Attack on Titan S04E17-28 [1080p]"))
    }

    @Test fun `marks AVC High 10 separately from standard AVC and HEVC`() {
        assertTrue(isH264TenBit("[LX] The Final Season Part 3 - 01 [1080p x264 10bits EAC3]"))
        assertTrue(isH264TenBit("Episode 1 [1080p Hi10]"))
        assertFalse(isH264TenBit("Episode 1 [1080p H.264]"))
        assertFalse(isH264TenBit("Episode 1 [1080p x265 10bit]"))
    }
    @Test fun `looks distinct when one author supplies multiple 1080p and 8K releases`() {
        assertEquals(
            listOf(
                "Feibanyama · 1080p · H.264 · 1",
                "Feibanyama · 8K (4320p) · HEVC",
                "Feibanyama · 1080p · H.264 · 2",
            ),
            animeToshoPublicationLabels(
                listOf(
                    "Feibanyama" to "Episode 9 1080p x264",
                    "Feibanyama" to "Episode 9 8K H.265",
                    "Feibanyama" to "Episode 9 1080p AVC v2",
                ),
            ),
        )
    }

    @Test fun `does not automatically retry a stalled torrent or select a manual-only publication`() {
        val failed = torrent("https://example.invalid/release?author=first")
        val manualOnly = torrent("https://example.invalid/release?manualOnly=1")
        val alternative = torrent("https://example.invalid/release?author=second")
        val sources = SourcesResult(listOf(failed, manualOnly, alternative), emptyList(), null, null)
        assertEquals(
            alternative, nextProviderStream("animetosho", sources, failed.url, setOf(failed.url)),
        )
        assertNull(nextProviderStream("animetosho", sources, failed.url, setOf(failed.url, alternative.url)))
    }

    @Test fun `reads track declarations with Markdown bullets and counts`() {
        val feibanyama = "- **Audio:** Japanese\n- **Subtitles:** Spanish (Latin America), Spanish"
        val varyg = "* `Audios (1):` **Japanese**, AAC 2.0\n* `Subtitles (2):` **English**, **Spanish**"
        assertEquals("Japanese" to "Spanish (Latin America), Spanish", AnimeToshoSource.nyaaLanguageLines(feibanyama))
        assertEquals("**Japanese**, AAC 2.0" to "**English**, **Spanish**", AnimeToshoSource.nyaaLanguageLines(varyg))
    }

    @Test fun `tries a proven backup before an untested publication`() {
        val current = torrent("https://example.invalid/current")
        val untested = torrent("https://example.invalid/untested")
        val stable = torrent("https://example.invalid/stable")
        val sources = SourcesResult(listOf(current, untested, stable), emptyList(), null, null)
        val selected = nextProviderStream("tsukihime", sources, current.url, emptySet()) { url ->
            if (url == stable.url) 10L else 35L
        }
        assertEquals(stable, selected)
        val upscale = untested.copy(quality = "4K (2160p)")
        val hd = stable.copy(quality = "1080p")
        val equalHistory = sources.copy(streams = listOf(current, upscale, hd))
        assertEquals(hd, nextProviderStream("tsukihime", equalHistory, current.url, emptySet()) { 35L })
    }

    @Test fun `a seek waits longer than a stall with an available backup`() {
        assertEquals(12_000L, torrentStallTimeoutMs(starting = false, afterSeek = false, hasAlternative = true))
        assertEquals(18_000L, torrentStallTimeoutMs(starting = false, afterSeek = true, hasAlternative = true))
        assertEquals(20_000L, torrentStallTimeoutMs(starting = false, afterSeek = false, hasAlternative = false))
        assertEquals(35_000L, torrentStallTimeoutMs(starting = true, afterSeek = false, hasAlternative = true))
    }

    private fun torrent(url: String) = StreamItem(url, "torrent", null, null, null, false, null, null)
}
