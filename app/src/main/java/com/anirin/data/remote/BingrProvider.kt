package com.anirin.data.remote

import com.anirin.data.model.Media
import com.anirin.data.model.SourcesResult
import com.anirin.data.model.StreamItem
import okhttp3.OkHttpClient
import okhttp3.Request

/** Bingr indexes titles by AniList id and embeds Vidly for playback. */
internal class BingrProvider(
    private val client: OkHttpClient,
) : NativeSpanishProvider {
    override val providerId: String = "bingr"

    override fun episodeAvailability(media: Media): EpisodeAvailability {
        val page = "https://bingr.one/anime/${media.id}"
        val html = get(page)
        val title = BingrParser.pageTitle(html)
            ?: error("Bingr returned no title for AniList ${media.id}")
        if (title.contains("not found", ignoreCase = true) || title.equals("Bingr", ignoreCase = true)) {
            error("Bingr has no title for AniList ${media.id}")
        }

        val total = when {
            media.format.equals("MOVIE", ignoreCase = true) -> 1
            else -> media.airedEpisodes ?: media.episodes
        } ?: error("Bingr episode count is unknown for ${media.title.userPreferred}")
        if (total <= 0) error("Bingr has no aired episodes for ${media.title.userPreferred}")

        logProviderCatalogStage(
            providerId,
            media.id,
            "episode_list",
            "parsed",
            mapOf("episodeCount" to total, "source" to "anilist_id"),
        )
        // Bingr exposes one multi-audio file for both presentation modes. AniRin applies the
        // Japanese track for SUB and the Spanish track for DUB in its native player.
        val episodes = (1..total).toSet()
        return EpisodeAvailability(sub = episodes, dub = episodes)
    }

    override fun sources(media: Media, audio: String, episode: Int): SourcesResult {
        require(episode > 0) { "Bingr episode must be positive" }
        // Vidly's AniList route is the same player Bingr embeds. It accepts the global episode
        // number, so Bingr's visible 100-episode page groups need no off-by-one translation.
        // Vidly exposes playback only through its player page. Start its internal media element
        // immediately so EmbedWebView can capture the signed HLS manifest and switch to Media3;
        // keep Vidly's next-episode control off because AniRin owns episode navigation.
        val url = "https://vidly.pro/anime/${media.id}/$episode?audioPicker=1&autoplay=1&nextEpisode=0"
        return SourcesResult(
            streams = listOf(
                StreamItem(
                    url = url,
                    type = "embed",
                    quality = "Bingr · Vidly",
                    audio = null,
                    referer = "https://bingr.one/",
                    isActive = true,
                    width = null,
                    height = null,
                ),
            ),
            subtitles = emptyList(),
            skip = null,
            download = null,
        )
    }

    private fun get(url: String): String {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .header("Accept", "text/html,application/xhtml+xml,*/*")
            .header("Referer", "https://bingr.one/")
            .build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                error("Bingr HTTP ${response.code} for ${response.request.url.encodedPath}")
            }
            return response.body?.string().orEmpty()
        }
    }

    private companion object {
        const val USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"
    }
}

internal object BingrParser {
    private val titleTag = Regex("""<title[^>]*>([\s\S]*?)</title>""", RegexOption.IGNORE_CASE)
    private val ogTitle = Regex(
        """<meta\b(?=[^>]*property=["']og:title["'])[^>]*content=["']([^"']+)""",
        RegexOption.IGNORE_CASE,
    )

    fun pageTitle(html: String): String? {
        val raw = ogTitle.find(html)?.groupValues?.get(1)
            ?: titleTag.find(html)?.groupValues?.get(1)
            ?: return null
        return NativeProviderParsers.decodeEntities(raw)
            .substringBefore(" · Bingr", missingDelimiterValue = raw)
            .replace(Regex("\\s+"), " ")
            .trim()
            .takeIf(String::isNotBlank)
    }
}
