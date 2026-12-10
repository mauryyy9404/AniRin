package com.anizen.ui.nav

import com.anizen.parity.ParityCorpus
import com.anizen.parity.ParityCorpus.cases
import com.anizen.parity.ParityCorpus.double
import com.anizen.parity.ParityCorpus.string
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The `anizen://` cases both apps must answer alike: the parity corpus's `links.json`. */
class AniZenLinkTest {

    private val corpus = ParityCorpus.load("links.json")

    @Test
    fun `reads every form the desktop reads`() {
        for (case in corpus.cases("read")) {
            val text = case.string("link")
            assertEquals(text, AniZenLink.Reading.Read(linkOf(case)), AniZenLink.read(text))
        }
    }

    @Test
    fun `refuses what the desktop refuses`() {
        val cases = corpus["refuse"]?.jsonArray.orEmpty().map { it.jsonPrimitive.content }
        assertTrue("the corpus's \"refuse\" section is empty", cases.isNotEmpty())
        for (text in cases) {
            assertTrue(text, AniZenLink.read(text) is AniZenLink.Reading.Refused)
        }
    }

    @Test
    fun `writes the canonical form and reads it back`() {
        for (case in corpus.cases("write")) {
            val link = linkOf(case)
            assertEquals(case.string("link"), link.toUrl())
            // A written `t` is floored, so a fractional start reads back as a different link.
            if (!(link is AniZenLink.Watch && link.startSeconds != null)) {
                assertEquals(link, AniZenLink.parse(link.toUrl()))
            }
        }
    }

    @Test
    fun `query values decode the way a form does`() {
        assertEquals(
            AniZenLink.Search("100% & more"),
            AniZenLink.parse("anizen://search?q=100%+%26+more"),
        )
        assertEquals(AniZenLink.Search("ü"), AniZenLink.parse("anizen://search?q=%C3%BC"))
        assertEquals(AniZenLink.Search("x"), AniZenLink.parse("anizen://search?from=a&q=x&q=y#frag"))
    }

    @Test
    fun `numbers follow the desktop's grammar, not Kotlin's`() {
        // Kotlin's own parsers would take each of these.
        for (text in listOf("anizen://watch/1/1d", "anizen://watch/1/0x10", "anizen://anime/١٢", "anizen://watch/1/NaN")) {
            assertTrue(text, AniZenLink.read(text) is AniZenLink.Reading.Refused)
        }
        assertEquals(AniZenLink.Watch(1, 5.0), AniZenLink.parse("anizen://watch/1/5."))
        assertEquals(AniZenLink.Watch(1, 0.0), AniZenLink.parse("anizen://watch/1/-0"))
        assertEquals(AniZenLink.Anime(4), AniZenLink.parse("anizen://anime/+4"))
        // The one deliberate difference: routes here carry an Int id, the desktop's an i64. No
        // AniList id is anywhere near the boundary.
        assertEquals(null, AniZenLink.parse("anizen://anime/4294967296"))
    }

    @Test
    fun `an episode label is the number as both apps write it`() {
        assertEquals("6.5", AniZenLink.Watch(1, 6.5).episodeLabel)
        assertEquals("3", AniZenLink.Watch(1, 3.0).episodeLabel)
        assertEquals("anizen://watch/1/12.25?t=9", AniZenLink.Watch(1, 12.25, 9.99).toUrl())
    }

    private fun linkOf(case: kotlinx.serialization.json.JsonObject): AniZenLink {
        val id = case["id"]?.jsonPrimitive?.int ?: 0
        return when (val page = case.string("page")) {
            "anime" -> AniZenLink.Anime(id)
            "watch" -> AniZenLink.Watch(
                id = id,
                episode = case.double("episode"),
                startSeconds = if ("start" in case) case.double("start") else null,
            )
            "search" -> AniZenLink.Search(case.string("query"))
            else -> error("unknown page $page")
        }
    }
}
