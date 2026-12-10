package com.anirin.ui.nav

import com.anirin.parity.ParityCorpus
import com.anirin.parity.ParityCorpus.cases
import com.anirin.parity.ParityCorpus.double
import com.anirin.parity.ParityCorpus.string
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The `anirin://` cases both apps must answer alike: the parity corpus's `links.json`. */
class AniRinLinkTest {

    private val corpus = ParityCorpus.load("links.json")

    @Test
    fun `reads every form the desktop reads`() {
        for (case in corpus.cases("read")) {
            val text = case.string("link")
            assertEquals(text, AniRinLink.Reading.Read(linkOf(case)), AniRinLink.read(text))
        }
    }

    @Test
    fun `refuses what the desktop refuses`() {
        val cases = corpus["refuse"]?.jsonArray.orEmpty().map { it.jsonPrimitive.content }
        assertTrue("the corpus's \"refuse\" section is empty", cases.isNotEmpty())
        for (text in cases) {
            assertTrue(text, AniRinLink.read(text) is AniRinLink.Reading.Refused)
        }
    }

    @Test
    fun `writes the canonical form and reads it back`() {
        for (case in corpus.cases("write")) {
            val link = linkOf(case)
            assertEquals(case.string("link"), link.toUrl())
            // A written `t` is floored, so a fractional start reads back as a different link.
            if (!(link is AniRinLink.Watch && link.startSeconds != null)) {
                assertEquals(link, AniRinLink.parse(link.toUrl()))
            }
        }
    }

    @Test
    fun `query values decode the way a form does`() {
        assertEquals(
            AniRinLink.Search("100% & more"),
            AniRinLink.parse("anirin://search?q=100%+%26+more"),
        )
        assertEquals(AniRinLink.Search("ü"), AniRinLink.parse("anirin://search?q=%C3%BC"))
        assertEquals(AniRinLink.Search("x"), AniRinLink.parse("anirin://search?from=a&q=x&q=y#frag"))
    }

    @Test
    fun `numbers follow the desktop's grammar, not Kotlin's`() {
        // Kotlin's own parsers would take each of these.
        for (text in listOf("anirin://watch/1/1d", "anirin://watch/1/0x10", "anirin://anime/١٢", "anirin://watch/1/NaN")) {
            assertTrue(text, AniRinLink.read(text) is AniRinLink.Reading.Refused)
        }
        assertEquals(AniRinLink.Watch(1, 5.0), AniRinLink.parse("anirin://watch/1/5."))
        assertEquals(AniRinLink.Watch(1, 0.0), AniRinLink.parse("anirin://watch/1/-0"))
        assertEquals(AniRinLink.Anime(4), AniRinLink.parse("anirin://anime/+4"))
        // The one deliberate difference: routes here carry an Int id, the desktop's an i64. No
        // AniList id is anywhere near the boundary.
        assertEquals(null, AniRinLink.parse("anirin://anime/4294967296"))
    }

    @Test
    fun `an episode label is the number as both apps write it`() {
        assertEquals("6.5", AniRinLink.Watch(1, 6.5).episodeLabel)
        assertEquals("3", AniRinLink.Watch(1, 3.0).episodeLabel)
        assertEquals("anirin://watch/1/12.25?t=9", AniRinLink.Watch(1, 12.25, 9.99).toUrl())
    }

    private fun linkOf(case: kotlinx.serialization.json.JsonObject): AniRinLink {
        val id = case["id"]?.jsonPrimitive?.int ?: 0
        return when (val page = case.string("page")) {
            "anime" -> AniRinLink.Anime(id)
            "watch" -> AniRinLink.Watch(
                id = id,
                episode = case.double("episode"),
                startSeconds = if ("start" in case) case.double("start") else null,
            )
            "search" -> AniRinLink.Search(case.string("query"))
            else -> error("unknown page $page")
        }
    }
}
