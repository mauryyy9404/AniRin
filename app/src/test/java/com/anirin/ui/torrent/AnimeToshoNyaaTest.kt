package com.anirin.ui.torrent

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AnimeToshoNyaaTest {
    @Test fun `requires the exact title season and episode for direct Nyaa fallback`() {
        val aliases = listOf("Black Clover 2nd Season", "Black Clover Season 2")
        fun matches(title: String) = AnimeToshoSource.nyaaMatches(title, aliases, 9.0, false, 2)

        assertTrue(matches("[Judas] Black Clover - S02E09 [1080p][Multi-Subs]"))
        assertTrue(matches("[Judas] Black Clover - S02E09"))
        assertFalse(matches("[Judas] Black Clover - S01E09 [1080p]"))
        assertFalse(matches("[Judas] Black Clover - S02E08 [1080p]"))
        assertFalse(matches("[Judas] Black Clover - S02E09-10 [1080p]"))
        assertFalse(matches("[Judas] Black Clover Special - S02E09 [1080p]"))
    }

    @Test fun `accepts an exact movie title in a movie-labelled release`() {
        val aliases = listOf("Jujutsu Kaisen 0", "Jujutsu Kaisen 0 Movie")
        assertTrue(AnimeToshoSource.nyaaMatches(
            "[Judas] Jujutsu Kaisen - Movie 01 - Jujutsu Kaisen 0 [BD 1080p]", aliases, 1.0, true, null,
        ))
        assertFalse(AnimeToshoSource.nyaaMatches(
            "[Judas] Jujutsu Kaisen - S01E01 [1080p]", aliases, 1.0, true, null,
        ))
        assertFalse(AnimeToshoSource.nyaaMatches(
            "[Judas] Jujutsu Kaisen 0 Special [1080p]", aliases, 1.0, true, null,
        ))
    }

    @Test fun `recognizes explicit Latin subtitle labels`() {
        assertTrue(AnimeToshoSource.isLatinSpanish("Spanish[LAT]"))
        assertFalse(AnimeToshoSource.isLatinSpanish("Spanish[ESP]"))
        assertFalse(AnimeToshoSource.isLatinSpanish("Multi-Subs"))
    }
}
