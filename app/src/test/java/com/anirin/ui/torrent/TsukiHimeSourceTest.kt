package com.anirin.ui.torrent

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TsukiHimeSourceTest {
    @Test
    fun `resolves the AniList ID and returns the precise file with public trackers`() = runBlocking {
        val hash = "a".repeat(40)
        val source = TsukiHimeSource { url ->
            when (url.substringAfter("api.tsukihime.org")) {
                "/v1/animes/anilist/146984" -> """{"id":7434,"anilist":146984}"""
                "/v1/animes/7434/episodes/1?limit=100" -> """
                    {"results":[{"id":82,"episode_no":1,"btih":"$hash","name":"Final Chapters S04E29",
                    "audiolangs":["ja"],"sublangs":["es-419"]}]}
                """.trimIndent()
                "/feed/rss2?anime_id=7434&limit=100&magnet_only=1" ->
                    """<item><link>magnet:?xt=urn:btih:$hash&amp;tr=udp%3A%2F%2Ftracker.example</link></item>"""
                "/v1/torrents/82" -> """
                    {"btih":"$hash","episode_no":1,"files":[{"filename":"folder/Special.mkv",
                    "audiolangs":["ja"],"sublangs":["es-419"]}]}
                """.trimIndent()
                else -> error("Unexpected fixture URL: $url")
            }
        }

        val release = source.find(146984, 1, dubbed = false).single()
        assertEquals("Special.mkv", release.fileName)
        assertTrue(release.subsLatinos)
        assertEquals("magnet:?xt=urn:btih:$hash&tr=udp%3A%2F%2Ftracker.example", release.magnet)
        assertTrue(source.find(146984, 1, dubbed = true).isEmpty())
    }

    @Test
    fun `older dub uses trackers from its own entry without looking in the feed`() = runBlocking {
        val hash = "b".repeat(40)
        val languages = """"audiolangs":["ja","es-419"],"sublangs":["es-419"]"""
        val source = TsukiHimeSource { url ->
            when (url.substringAfter("api.tsukihime.org")) {
                "/v1/animes/anilist/178083" -> """{"id":8785,"anilist":178083}"""
                "/v1/animes/8785/episodes/1?limit=100" ->
                    """{"results":[{"id":82,"episode_no":1,"btih":"$hash",$languages}]}"""
                "/v1/torrents/82" -> """
                    {"btih":"$hash","episode_no":1,"files":[{"filename":"Episode 1.mkv",$languages}],
                    "trackers":[{"url":"udp://tracker.example:80/announce"},{"url":"file:///ignored"}]}
                """.trimIndent()
                else -> error("Unexpected fixture URL: $url")
            }
        }
        val release = source.find(178083, 1, dubbed = true).single()
        assertTrue(release.audioLatino)
        assertEquals("magnet:?xt=urn:btih:$hash&tr=udp%3A%2F%2Ftracker.example%3A80%2Fannounce", release.magnet)
    }

    @Test
    fun `rejects a catalogue redirect to another AniList entry`() = runBlocking {
        val source = TsukiHimeSource { """{"id":7434,"anilist":162314}""" }
        assertNull(source.animeId(146984))
    }
}
