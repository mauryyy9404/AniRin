package com.anirin.data.remote

import com.anirin.data.model.Media
import com.anirin.data.model.SourcesResult
import com.anirin.data.model.StreamItem
import java.net.URI
import kotlinx.serialization.Serializable
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request

/** AnimeYT's Spanish-subbed catalog. Player URLs are read from inert source templates, never clicked. */
internal class AnimeYtProvider(
    private val client: OkHttpClient,
    private val catalogIndex: ProviderCatalogIndex,
) : NativeSpanishProvider {
    override val providerId = "animeyt"
    private val external = AllAnimeExternalExtractor(
        client.newBuilder().callTimeout(3, java.util.concurrent.TimeUnit.SECONDS).build(),
        kotlinx.serialization.json.Json,
    )

    @Serializable
    private data class Entry(val url: String, val title: String, val episodes: Map<Int, String>, val description: String?)

    override fun episodeAvailability(media: Media): EpisodeAvailability {
        val entry = entry(media)
        return EpisodeAvailability(sub = entry.episodes.keys, dub = emptySet())
    }

    override fun sources(media: Media, audio: String, episode: Int): SourcesResult {
        require(!audio.equals("dub", true)) { "AnimeYT has no confirmed Latino dub for ${media.title.userPreferred}" }
        val entry = entry(media)
        val url = entry.episodes[episode] ?: error("AnimeYT has no subbed episode $episode for ${entry.title}")
        val players = AnimeYtParser.players(get(url, entry.url)).flatMap { player ->
            if (player.name != "Mytsumi") listOf(player) else {
                runCatchingProviderLookup {
                    AnimeYtParser.mirrors(get(player.url, url), player.url)
                }.getOrDefault(emptyList()).ifEmpty { listOf(player) }
            }
        }
        if (players.isEmpty()) error("AnimeYT returned no player sources for episode $episode")
        val preferred = players.sortedWith(compareBy<AnimeYtParser.Player> { it.type == "embed" }
            .thenBy { it.name.lowercase() !in setOf("alpha", "ok") })
        val streams = preferred.mapIndexed { index, player ->
            StreamItem(
                url = player.url,
                type = player.type,
                quality = player.name,
                audio = null,
                referer = player.referer ?: url,
                isActive = index == 0,
                width = null,
                height = null,
            )
        }
        val nativeMirrors = streams.filter { it.isOkEmbed() }.flatMap { mirror ->
            external.resolve(mirror.url, "OK", audio).map { it.copy(quality = "OK", audio = null) }
        }
        val ordered = (streams.filter { it.type != "embed" } + nativeMirrors + streams.filter { it.type == "embed" })
            .distinctBy { it.url }
            .mapIndexed { index, stream -> stream.copy(isActive = index == 0) }
        return SourcesResult(ordered, emptyList(), null, null)
    }

    private fun StreamItem.isOkEmbed(): Boolean {
        val link = url.toHttpUrlOrNull() ?: return false
        return type == "embed" && link.host == "ok.ru" && link.encodedPath.startsWith("/videoembed/")
    }

    private fun entry(media: Media): Entry {
        return catalogIndex.getOrResolve(
            providerId = providerId,
            anilistId = media.id,
            schemaVersion = 1,
            serializer = Entry.serializer(),
            resolve = { resolveEntry(media) },
        )
    }

    private fun resolveEntry(media: Media): Entry {
        val titles = (listOfNotNull(media.title.english, media.title.romaji, media.title.userPreferred) +
            NativeProviderParsers.providerTitleAliases(media.id)).map(String::trim).filter(String::isNotEmpty).distinct()
        val searchHits = animeYtQueries(titles).flatMap { query ->
            runCatchingProviderLookup { AnimeYtParser.search(get(searchUrl(query), "$BASE/")) }.getOrDefault(emptyList())
        }.distinctBy { it.url }
        logProviderCatalogStage(
            providerId, media.id, "search", if (searchHits.isEmpty()) "no_results" else "results",
            mapOf("hitCount" to searchHits.size),
        )
        val hits = searchHits.map { it to (titles.maxOfOrNull { title -> NativeProviderParsers.titleSelectionScore(title, it.title) } ?: 0.0) }
            // AnimeYT often files a title under its Japanese romanization while AniList prefers
            // the English display name (e.g. “Kaiju No. 8” vs “Kaijuu 8-gou”). Keep plausible
            // candidates here; the detail page's year, format, title and synopsis below make the
            // final decision before anything is shown to the viewer.
            .filter { it.second >= SEARCH_FLOOR }.sortedByDescending { it.second }.take(4)

        val expectedYear = media.startDate?.year ?: media.seasonYear
        val selected = hits.firstNotNullOfOrNull { (hit, score) ->
            val detail = runCatchingProviderLookup { AnimeYtParser.detail(get(hit.url, "$BASE/"), hit.url) }.getOrNull()
            logProviderCatalogStage(providerId, media.id, "ficha", if (detail == null) "unavailable" else "loaded")
            if (detail == null) return@firstNotNullOfOrNull null
            if (expectedYear != null && detail.year != null && kotlin.math.abs(expectedYear - detail.year) > 1) {
                logProviderCatalogStage(providerId, media.id, "title_match", "rejected", mapOf("reason" to "year_mismatch"))
                return@firstNotNullOfOrNull null
            }
            if (media.format?.uppercase() == "MOVIE" && detail.format != "MOVIE") {
                logProviderCatalogStage(providerId, media.id, "title_match", "rejected", mapOf("reason" to "format_mismatch"))
                return@firstNotNullOfOrNull null
            }
            if (media.format?.uppercase() in setOf("TV", "TV_SHORT") && detail.format == "MOVIE") {
                logProviderCatalogStage(providerId, media.id, "title_match", "rejected", mapOf("reason" to "format_mismatch"))
                return@firstNotNullOfOrNull null
            }
            // AnimeYT's SEO title often includes both its romanized catalog title and the English
            // alias, while the visible H1 contains only the former. Compare both names.
            val titleScore = titles.maxOfOrNull {
                maxOf(
                    NativeProviderParsers.titleSelectionScore(it, detail.title),
                    NativeProviderParsers.titleSelectionScore(it, detail.matchTitle),
                )
            } ?: 0.0
            val combined = maxOf(score, (titleScore + NativeProviderParsers.descriptionOverlap(media.description, detail.description) * 0.12).coerceAtMost(1.0))
            if (combined < TITLE_FLOOR) {
                logProviderCatalogStage(providerId, media.id, "title_match", "rejected", mapOf("reason" to "low_title_score"))
                null
            } else if (detail.episodes.isEmpty()) {
                logProviderCatalogStage(providerId, media.id, "episode_list", "empty")
                null
            } else {
                logProviderCatalogStage(
                    providerId, media.id, "episode_list", "parsed",
                    mapOf("episodeCount" to detail.episodes.size, "maxEpisode" to (detail.episodes.keys.maxOrNull() ?: 0)),
                )
                Entry(hit.url, detail.title, detail.episodes, detail.description)
            }
        } ?: error("AnimeYT has no confirmed Spanish-subbed title match")
        return selected
    }

    // AnimeYT rewrites its WordPress search form to /search/{query}/ (the canonical URL visible
    // on the supplied result page). Request that route directly to get the same result cards.
    private fun searchUrl(query: String): String = BASE.toHttpUrl().newBuilder()
        .addPathSegment("search")
        .addPathSegment(query)
        .addPathSegment("")
        .build()
        .toString()

    /** Add common Japanese romanization aliases without replacing the canonical AniList title. */
    private fun animeYtQueries(titles: List<String>): List<String> = buildList {
        addAll(NativeProviderParsers.providerTitleQueries(titles))
        titles.forEach { title ->
            // Sites commonly file “Kaiju No. 8” as “Kaijuu 8-gou”. These are search aliases only;
            // the page metadata below still has to confirm the same work before it is accepted.
            val numberAlias = title.replace(Regex("\\bNo\\.?\\s*(\\d+)\\b", RegexOption.IGNORE_CASE), "\$1-gou")
            add(numberAlias)
            add(numberAlias.replace(Regex("\\bKaiju\\b", RegexOption.IGNORE_CASE), "Kaijuu"))
        }
    }.map(String::trim).filter(String::isNotBlank).distinctBy(NativeProviderParsers::normalize)

    private fun get(url: String, referer: String): String {
        val request = Request.Builder().url(url).header("User-Agent", USER_AGENT).header("Referer", referer)
            .header("Accept", "text/html,application/xhtml+xml,*/*").build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) error("AnimeYT HTTP ${response.code} for ${response.request.url.encodedPath}")
            return response.body?.string().orEmpty()
        }
    }

    private companion object {
        const val BASE = "https://animeyt.cc"
        const val SEARCH_FLOOR = 0.35
        const val TITLE_FLOOR = 0.72
        const val USER_AGENT = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"
    }
}

internal object AnimeYtParser {
    data class Hit(val title: String, val url: String)
    data class Player(val name: String, val url: String, val type: String = "embed", val referer: String? = null)

    fun mirrors(html: String, container: String): List<Player> =
        Regex("""<button\b[^>]*>""", RegexOption.IGNORE_CASE).findAll(html).mapNotNull { match ->
            val tag = match.value
            val name = NativeProviderParsers.attr(tag, "data-player-label").takeIf(String::isNotBlank)
                ?: return@mapNotNull null
            val target = NativeProviderParsers.decodeEntities(NativeProviderParsers.attr(tag, "data-player-url"))
                .toHttpUrlOrNull()?.takeIf { it.isHttps } ?: return@mapNotNull null
            val type = when (NativeProviderParsers.attr(tag, "data-player-kind")) {
                "video" -> if (target.encodedPath.endsWith(".m3u8", true)) "hls" else "mp4"
                "iframe" -> "embed"
                else -> return@mapNotNull null
            }
            Player(name, target.toString(), type, container)
        }.distinctBy { it.url }.toList()
    data class Detail(val title: String, val matchTitle: String, val year: Int?, val format: String?, val description: String?, val episodes: Map<Int, String>)

    private val anchor = Regex("""<a\b([^>]*href\s*=\s*(["'])(.*?)\2[^>]*)>([\s\S]*?)</a>""", RegexOption.IGNORE_CASE)
    private val card = Regex("""<article\b(?=[^>]*class=["'][^"']*aniyt-anime-card)[^>]*>([\s\S]*?)</article>""", RegexOption.IGNORE_CASE)
    private val anchorTag = Regex("""<a\b[^>]*>""", RegexOption.IGNORE_CASE)
    private val episodeId = Regex("""/(\d+)/anime/([^/]+)""", RegexOption.IGNORE_CASE)
    private val episodeNumber = Regex("""(?:capitulo|episodio)[-\s]*(\d+)""", RegexOption.IGNORE_CASE)
    private val yearPattern = Regex("""\b(?:19|20)\d{2}\b""")

    fun search(html: String): List<Hit> {
        val cards = card.findAll(html).mapNotNull { match ->
            val block = match.groupValues[1]
            val title = Regex("""<h3\b[^>]*>([\s\S]*?)</h3>""", RegexOption.IGNORE_CASE)
                .find(block)?.groupValues?.get(1)?.let(NativeProviderParsers::stripTags).orEmpty()
                .ifBlank {
                    Regex("""<img\b[^>]*alt=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
                        .find(block)?.groupValues?.get(1)?.let(NativeProviderParsers::decodeEntities).orEmpty()
                }
            val href = anchorTag.findAll(block).mapNotNull { tag ->
                NativeProviderParsers.attr(tag.value, "href").takeIf(String::isNotBlank)
            }.firstOrNull { candidate ->
                val resolved = NativeProviderParsers.absoluteUrl("https://animeyt.cc/", candidate)
                runCatching { URI(resolved).path.orEmpty().startsWith("/tv/") }.getOrDefault(false)
            } ?: return@mapNotNull null
            hit(title, href)
        }.toList()
        if (cards.isNotEmpty()) return cards.distinctBy(Hit::url)
        // Older site themes do not wrap results in anime cards; retain a conservative link fallback.
        return anchor.findAll(html).mapNotNull { match ->
            val href = NativeProviderParsers.decodeEntities(match.groupValues[3])
            val title = NativeProviderParsers.stripTags(match.groupValues[4]).trim()
            hit(title, href)
        }.distinctBy(Hit::url).toList()
    }

    private fun hit(title: String, href: String): Hit? {
        val resolved = NativeProviderParsers.absoluteUrl("https://animeyt.cc/", href)
        val uri = runCatching { URI(resolved) }.getOrNull() ?: return null
        if (uri.host?.endsWith("animeyt.cc", true) != true || !uri.path.orEmpty().startsWith("/tv/")) return null
        val cleanTitle = title.trim().ifBlank { uri.path.orEmpty().removePrefix("/tv/").trim('/').replace('-', ' ') }
        return cleanTitle.takeIf(String::isNotBlank)?.let { Hit(it, uri.toString()) }
    }

    fun detail(html: String, url: String): Detail {
        val title = Regex("""<h1\b[^>]*>([\s\S]*?)</h1>""", RegexOption.IGNORE_CASE).find(html)?.groupValues?.get(1)
            ?.let(NativeProviderParsers::stripTags)?.takeIf(String::isNotBlank) ?: error("AnimeYT page has no title")
        val description = Regex("""<meta\b(?=[^>]*property=["']og:description["'])[^>]*content=["']([^"']*)""", RegexOption.IGNORE_CASE)
            .find(html)?.groupValues?.get(1)?.let(NativeProviderParsers::decodeEntities)
        // Read year from the page's own title metadata; the shared header/menu contains the
        // current season year, which would otherwise make older shows appear to be that year.
        val pageTitle = Regex("""<meta\b(?=[^>]*property=["']og:title["'])[^>]*content=["']([^"']*)""", RegexOption.IGNORE_CASE)
            .find(html)?.groupValues?.get(1)?.let(NativeProviderParsers::decodeEntities).orEmpty()
        val year = yearPattern.find(pageTitle)?.value?.toIntOrNull()
        val format = if (url.contains("/movie/")) "MOVIE" else "TV"
        val episodes = linkedMapOf<Int, String>()
        anchor.findAll(html).forEach { m ->
            val href = NativeProviderParsers.absoluteUrl("https://animeyt.cc", NativeProviderParsers.decodeEntities(m.groupValues[3]))
            val path = runCatching { URI(href).path.orEmpty() }.getOrDefault("")
            val ep = episodeNumber.find(path)?.groupValues?.get(1)?.toIntOrNull() ?: return@forEach
            if (episodeId.containsMatchIn(path)) episodes[ep] = href
        }
        return Detail(title, pageTitle.ifBlank { title }, year, format, description, episodes)
    }

    fun players(html: String): List<Player> {
        // The current AnimeYT episode pages place Mytsumi's unified player in an iframe and
        // expose its real play URL through #mytsumi-intro-play. Keep that container as one source:
        // it owns the Byse/Mega/Fire/Gofile mirror selector and Spanish captions are burned in.
        // Opening it with `open=1` skips the extra intro screen and avoids treating its nested
        // mirror links as separate providers (which caused duplicate popup-ad navigation).
        mytsumiContainerUrl(html)?.let { return listOf(Player("Mytsumi", it)) }

        val buttons = Regex("""<button\b([^>]*data-source-index=["'](\d+)["'][^>]*)>([\s\S]*?)</button>""", RegexOption.IGNORE_CASE)
        val templates = Regex("""<template\b([^>]*data-source-template=["'](\d+)["'][^>]*)>([\s\S]*?)</template>""", RegexOption.IGNORE_CASE)
        val urls = templates.findAll(html).mapNotNull { m ->
            val iframe = Regex("""<iframe\b[^>]*>""", RegexOption.IGNORE_CASE).find(m.groupValues[3])?.value ?: return@mapNotNull null
            val src = NativeProviderParsers.attr(iframe, "data-src").ifBlank { NativeProviderParsers.attr(iframe, "src") }
            val resolved = NativeProviderParsers.absoluteUrl("https://animeyt.cc", src)
            if (src.isBlank() || resolved.endsWith("about:blank")) null else m.groupValues[2].toInt() to resolved
        }.toMap()
        return buttons.findAll(html).mapNotNull { m ->
            val index = m.groupValues[2].toIntOrNull() ?: return@mapNotNull null
            val name = NativeProviderParsers.stripTags(m.groupValues[3]).trim()
                .replace(Regex("^SUB\\s*", RegexOption.IGNORE_CASE), "").trim()
            val url = urls[index] ?: return@mapNotNull null
            if (name.isBlank()) null else Player(name, url)
        }.toList()
    }

    private fun mytsumiContainerUrl(html: String): String? {
        val decoded = NativeProviderParsers.decodeEntities(html).replace("\\/", "/")
        val iframe = Regex("""<iframe\b[^>]*>""", RegexOption.IGNORE_CASE)
            .findAll(decoded)
            .mapNotNull { tag ->
                NativeProviderParsers.attr(tag.value, "data-src")
                    .ifBlank { NativeProviderParsers.attr(tag.value, "src") }
                    .takeIf(String::isNotBlank)
            }
        val introLinks = anchor.findAll(decoded).mapNotNull { match ->
            val tag = match.value.substringBefore('>') + ">"
            NativeProviderParsers.attr(tag, "href").takeIf(String::isNotBlank)
        }
        return (iframe + introLinks).firstNotNullOfOrNull { raw ->
            val absolute = NativeProviderParsers.absoluteUrl("https://animeyt.cc/", raw)
            val url = absolute.toHttpUrlOrNull() ?: return@firstNotNullOfOrNull null
            if (!url.host.equals("mytsumi.com", ignoreCase = true) ||
                !url.encodedPath.equals("/container.php", ignoreCase = true) ||
                url.queryParameter("id").isNullOrBlank()
            ) return@firstNotNullOfOrNull null
            url.newBuilder()
                .setQueryParameter("open", "1")
                .setQueryParameter("lang", url.queryParameter("lang") ?: "SUB")
                .setQueryParameter("only", url.queryParameter("only") ?: "SUB")
                .build()
                .toString()
        }
    }
}
