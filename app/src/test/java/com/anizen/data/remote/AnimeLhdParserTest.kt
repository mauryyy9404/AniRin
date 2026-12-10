package com.anizen.data.remote

import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AnimeLhdParserTest {
    private fun chunk(data: String): String {
        val flight = JsonPrimitive("""1:["page",{"data":$data}]""")
        return "<script>self.__next_f.push([1,$flight])</script>"
    }

    @Test
    fun readsEpisodeListAfterTitleMetadataWithTrailingSlash() {
        val page = chunk("""{"anime":{"name":"Serie Segunda Temporada"}}""") +
            chunk("""{"episodes":[{"number":3}]}""") +
            """<a href="/ver/otra-serie/4">4</a>"""
        val detail = AnimeLhdParser.detail(page, "${AnimeLhdParser.BASE}/anime/serie-segunda-temporada/")
        assertEquals(2, detail.season)
        assertEquals(mapOf(3 to AnimeLhdProvider.Episode(3, "${AnimeLhdParser.BASE}/ver/serie-segunda-temporada/3")), detail.episodes)
    }

    @Test
    fun readsPlayersAfterLongEscapedMetadata() {
        val description = JsonPrimitive("""Texto "citado" y una ruta con \ barra. """.repeat(1200))
        val page = chunk("""{"episode":{"number":3,"description":$description},"players":[{"language":"LAT","server_name":"Delta","bridge_url":"/v/test"}]}""")
        assertEquals("Delta", AnimeLhdParser.episode(page, 3)!!.players.single().server)
    }

    @Test
    fun collectsBothLanguagesAndKeepsMobileMirrorForRequestedEpisode() {
        fun players(number: Int, language: String, mobile: Int): String = chunk(
            """{"episode":{"number":$number},"players":[{"language":"$language","server_name":"Gamma","bridge_url":"/v/$number-$language-$mobile","show_mobile":$mobile}]}""",
        )
        val page = chunk("""{"anime":{"name":"Serie"}}""") + chunk("""{"players":[]}""") +
            players(56, "SUB", 1) + players(57, "SUB", 0) + players(57, "SUB", 1) + players(57, "LAT", 1)
        val mobile = AnimeLhdParser.episode(page, 57)!!.players.filter { it.mobileVisible }
        assertEquals(listOf("SUB", "LAT"), mobile.map { it.language })
        assertEquals(listOf("/v/57-SUB-1", "/v/57-LAT-1"), mobile.map { java.net.URI(it.bridgeUrl).path })
        assertNull(AnimeLhdParser.episode(players(56, "LAT", 1), 57))
    }
}
