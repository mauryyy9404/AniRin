package com.anirin.data.remote

import com.anirin.data.model.Media
import com.anirin.data.model.SourcesResult
import com.anirin.data.model.StreamItem
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlinx.serialization.Serializable
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * JKAnime's Spanish catalog. The series page states whether its video is Japanese (Spanish sub)
 * or Latino Spanish audio; each episode page carries the site's ordered player iframes, with
 * Desu first. Desu's iframe contains a freshly signed HLS URL, so it is read per source resolve
 * and never persisted.
 */
internal class JkAnimeProvider(
    private val client: OkHttpClient,
    private val catalogIndex: ProviderCatalogIndex,
) : NativeSpanishProvider {

    override val providerId: String = "jkanime"

    @Serializable
    private data class Entry(
        val slug: String,
        val title: String,
        val episodes: Int,
        val sub: Boolean,
        val dub: Boolean,
    )

    // Resolving Desu is optional; the episode page's player iframe remains a valid recovery
    // choice. Bound the signed-HLS probe so a slow Desu response cannot hide those players.
    private val desuResolverClient = client.newBuilder()
        .callTimeout(DESU_RESOLVER_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .build()

    override fun episodeAvailability(media: Media): EpisodeAvailability {
        val entry = entry(media)
        val numbers = (1..entry.episodes).toSet()
        return EpisodeAvailability(
            sub = if (entry.sub) numbers else emptySet(),
            dub = if (entry.dub) numbers else emptySet(),
        )
    }

    override fun sources(media: Media, audio: String, episode: Int): SourcesResult {
        val entry = entry(media)
        val dub = audio.equals("dub", ignoreCase = true)
        if (dub && !entry.dub) error("JKAnime has no confirmed Latino dub for ${entry.title}")
        if (!dub && !entry.sub) error("JKAnime has no confirmed Spanish subtitles for ${entry.title}")
        if (episode !in 1..entry.episodes) error("JKAnime has no episode $episode for ${entry.title}")

        val episodeUrl = "$BASE/${entry.slug}/$episode/"
        val page = get(episodeUrl, referer = "$BASE/")
        val players = JkAnimeParser.players(page)
        if (players.isEmpty()) error("JKAnime returned no players for episode $episode")

        val ordered = players.sortedBy { player ->
            when (player.name.lowercase()) {
                "desu" -> 0
                "magi" -> 1
                else -> 2
            }
        }
        val streams = mutableListOf<StreamItem>()
        val desu = ordered.firstOrNull { it.name.equals("Desu", ignoreCase = true) }
        val desuHls = desu?.let { player ->
            runCatchingProviderLookup {
                JkAnimeParser.desuHlsUrl(
                    get(player.url, referer = episodeUrl, requestClient = desuResolverClient),
                )
            }.getOrNull()
        }
        if (desuHls != null) {
            streams += StreamItem(
                url = desuHls,
                type = "hls",
                quality = desu?.name ?: "Desu",
                audio = if (dub) "Spanish" else null,
                referer = "$BASE/jkplayer/um",
                isActive = true,
                width = null,
                height = null,
                headers = mapOf("Origin" to BASE),
            )
        }
        // Preserve the site players as recovery choices, without waiting on every host in turn.
        for (player in ordered) {
            streams += StreamItem(
                url = player.url,
                type = "embed",
                quality = player.name,
                audio = if (dub) "Spanish" else null,
                referer = episodeUrl,
                isActive = streams.isEmpty(),
                width = null,
                height = null,
            )
        }
        if (streams.isEmpty()) error("JKAnime has no playable player for episode $episode")
        return SourcesResult(streams, emptyList(), null, null)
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
        val titles = (listOfNotNull(media.title.english, media.title.romaji, media.title.native, media.title.userPreferred) +
            NativeProviderParsers.providerTitleAliases(media.id))
            .map(String::trim).filter(String::isNotEmpty).distinct()
        val queries = NativeProviderParsers.providerTitleQueries(titles)
        val knownSlug = NativeProviderParsers.providerKnownSlug(providerId, media.id)
        val hits = sequenceOf(knownSlug?.let { JkAnimeParser.Hit(it, titles.first()) })
            .filterNotNull()
            .plus(queries.asSequence()
            .flatMap { query ->
                runCatchingProviderLookup { JkAnimeParser.search(get(searchUrl(query), referer = "$BASE/")) }
                    .getOrDefault(emptyList()).asSequence()
            })
            .distinctBy(JkAnimeParser.Hit::slug)
            .map { hit -> hit to (titles.maxOfOrNull { titleMatchScore(it, hit.title) } ?: 0.0) }
            // Search cards often use a regional title while the ficha exposes the AniList title
            // or its season description. The bounded detail pass decides whether it is a match.
            .filter { (_, score) -> score >= SEARCH_FLOOR }
            .sortedByDescending { (_, score) -> score }
            .take(CONFIRM_LIMIT)
            .toList()
        logProviderCatalogStage(
            providerId, media.id, "search", if (hits.isEmpty()) "no_results" else "results",
            mapOf("hitCount" to hits.size, "usedKnownRoute" to (knownSlug != null)),
        )

        val season = NativeProviderParsers.seasonHint(titles)
        val confirmed = hits.firstNotNullOfOrNull { (hit, score) ->
            val detail = runCatchingProviderLookup {
                JkAnimeParser.detail(get("$BASE/${hit.slug}/", referer = "$BASE/"), hit.slug)
            }
                .getOrNull()
            logProviderCatalogStage(providerId, media.id, "ficha", if (detail == null) "unavailable" else "loaded")
            if (detail == null) return@firstNotNullOfOrNull null
            val actualSeason = listOf(hit.title, detail.title, detail.description.orEmpty())
                .firstNotNullOfOrNull(NativeProviderParsers::seasonNumber)
            // Missing season metadata is neutral; only an explicit conflicting season is fatal.
            if (season != null && actualSeason != null && actualSeason != season) {
                logProviderCatalogStage(
                    providerId,
                    media.id,
                    "season_match",
                    "rejected",
                    mapOf("expectedSeason" to season, "actualSeason" to actualSeason),
                )
                return@firstNotNullOfOrNull null
            }
            val titleScore = titles.maxOfOrNull { titleMatchScore(it, detail.title) } ?: 0.0
            val descriptionScore = NativeProviderParsers.descriptionOverlap(media.description, detail.description)
            val detailScore = (titleScore + descriptionScore * 0.12).coerceAtMost(1.0)
            val combinedTitleScore = maxOf(score, detailScore)
            val expectedCount = media.episodes?.takeIf { it > 0 }
            val episodeCountMatches = expectedCount != null &&
                kotlin.math.abs(expectedCount - detail.episodes) <= maxOf(1, expectedCount / 10)
            val seasonMatches = season != null && actualSeason == season
            if (!metadataCompatible(media, detail, combinedTitleScore, episodeCountMatches, seasonMatches)) {
                logProviderCatalogStage(
                    providerId,
                    media.id,
                    "title_match",
                    "rejected",
                    mapOf(
                        "reason" to "metadata_mismatch",
                        "expectedYear" to (media.startDate?.year ?: media.seasonYear),
                        "actualYear" to detail.year,
                        "expectedFormat" to media.format,
                        "actualFormat" to detail.format,
                        "expectedEpisodes" to expectedCount,
                        "actualEpisodes" to detail.episodes,
                        "titleScore" to combinedTitleScore,
                        "seasonMatches" to seasonMatches,
                    ),
                )
                return@firstNotNullOfOrNull null
            }
            if (combinedTitleScore < TITLE_FLOOR) {
                logProviderCatalogStage(providerId, media.id, "title_match", "rejected", mapOf("reason" to "low_title_score"))
                return@firstNotNullOfOrNull null
            }
            if (detail.episodes <= 0 || (!detail.sub && !detail.dub)) {
                logProviderCatalogStage(providerId, media.id, "episode_list", "empty_or_no_language")
                return@firstNotNullOfOrNull null
            }
            logProviderCatalogStage(providerId, media.id, "episode_list", "parsed", mapOf("episodeCount" to detail.episodes))
            Entry(hit.slug, detail.title, detail.episodes, detail.sub, detail.dub)
        } ?: error("JKAnime has no confirmed Spanish title match")

        return confirmed
    }

    private fun metadataCompatible(
        media: Media,
        detail: JkAnimeParser.Detail,
        titleScore: Double,
        episodeCountMatches: Boolean,
        seasonMatches: Boolean,
    ): Boolean {
        val expectedYear = media.startDate?.year ?: media.seasonYear
        val yearMatches = expectedYear != null && detail.year != null &&
            kotlin.math.abs(expectedYear - detail.year) <= 1
        if (expectedYear != null && detail.year != null && !yearMatches &&
            !NativeProviderParsers.titleSupportedByEvidence(
                titleScore,
                TITLE_FLOOR,
                episodeCountMatches,
                seasonMatches,
            )
        ) return false
        val expectedFormat = media.format?.uppercase()
        if (expectedFormat == "MOVIE" && detail.format != "MOVIE") return false
        if (expectedFormat in setOf("TV", "TV_SHORT") && detail.format == "MOVIE") return false
        return true
    }

    /** Avoid fuzzy matches that replace a short, meaningful title token with another word. */
    private fun titleMatchScore(query: String, candidate: String): Double {
        val tokens = Regex("[^\\p{L}\\p{N}]+").split(query.lowercase()).filter(String::isNotBlank)
        val candidateTokens = Regex("[^\\p{L}\\p{N}]+").split(candidate.lowercase()).filter(String::isNotBlank)
        val missing = tokens.filterNot(candidateTokens::contains)
        val extra = candidateTokens.filterNot(tokens::contains)
        // "Dragon Ball Z" and "Dragon Ball Kai" share most character pairs, but are different
        // series. A missing one-letter suffix must not be replaced by a different core word.
        if (missing.size == 1 && missing.single().length <= 2 && extra.any { it.length >= 3 }) return 0.0
        return NativeProviderParsers.titleSelectionScore(query, candidate)
    }

    // JKAnime publishes search results on /buscar/{query}; ?q=... returns an empty search shell.
    private fun searchUrl(query: String): String = BASE.toHttpUrl().newBuilder()
        .addPathSegment("buscar")
        .addPathSegment(query)
        .build().toString()

    private fun get(url: String, referer: String, requestClient: OkHttpClient = client): String {
        val request = Request.Builder().url(url)
            .header("User-Agent", USER_AGENT)
            .header("Referer", referer)
            .header("Accept", "text/html,application/json,application/vnd.apple.mpegurl,*/*")
            .build()
        requestClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) error("JKAnime HTTP ${response.code} for ${response.request.url.encodedPath}")
            return response.body?.string().orEmpty()
        }
    }

    private companion object {
        const val BASE = JkAnimeParser.BASE
        const val TITLE_FLOOR = 0.72
        const val SEARCH_FLOOR = 0.35
        const val CONFIRM_LIMIT = 4
        const val DESU_RESOLVER_TIMEOUT_MS = 2_500L
        const val USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"
    }
}

/** Parsers for JKAnime's search HTML, series metadata, episode players, and Desu page. */
internal object JkAnimeParser {
    const val BASE = "https://jkanime.net"

    data class Hit(val slug: String, val title: String)
    data class Detail(
        val title: String,
        val episodes: Int,
        val sub: Boolean,
        val dub: Boolean,
        val year: Int?,
        val format: String?,
        val description: String?,
    )
    data class Player(val name: String, val url: String)

    private val anchor = Regex("""<a\b([^>]*href\s*=\s*(["'])(.*?)\2[^>]*)>([\s\S]*?)</a>""", RegexOption.IGNORE_CASE)
    private val playerFrame = Regex(
        """video\[(\d+)]\s*=\s*['"]<iframe[^>]*src=["']([^"']+)["'][^>]*></iframe>['"]""",
        RegexOption.IGNORE_CASE,
    )
    private val serverButton = Regex("""<a\b([^>]*id=["']btn-show-(\d+)["'][^>]*)>([\s\S]*?)</a>""", RegexOption.IGNORE_CASE)
    private val atobValue = Regex("""atob\(\s*['"]([A-Za-z0-9_+/=-]+)['"]\s*\)""", RegexOption.IGNORE_CASE)
    private val YEAR = Regex("\\b(?:19|20)\\d{2}\\b")

    fun search(html: String): List<Hit> {
        val hits = LinkedHashMap<String, Hit>()
        anchor.findAll(html).forEach { match ->
            val href = NativeProviderParsers.decodeEntities(match.groupValues[3])
            val uri = runCatching { java.net.URI(href) }.getOrNull() ?: return@forEach
            if (uri.host != null && !uri.host.equals("jkanime.net", ignoreCase = true) &&
                !uri.host.equals("www.jkanime.net", ignoreCase = true)
            ) return@forEach
            val path = uri.path.orEmpty()
            val slug = path.trim('/').substringBefore('/')
            val title = NativeProviderParsers.stripTags(match.groupValues[4]).trim()
            if (slug.isNotBlank() && slug != "buscar" && slug != "ajax_search" && title.isNotBlank()) {
                val previous = hits[slug]
                val titleQuality = NativeProviderParsers.titleSelectionScore(slug.replace('-', ' '), title)
                val previousQuality = previous?.let {
                    NativeProviderParsers.titleSelectionScore(slug.replace('-', ' '), it.title)
                } ?: Double.NEGATIVE_INFINITY
                // Search cards repeat each anime link around both the artwork and its heading.
                // The artwork anchor may contain only rating/count text; keep the duplicate whose
                // text actually resembles the slug so title confirmation can inspect the series.
                if (titleQuality > previousQuality) hits[slug] = Hit(slug, title)
            }
        }
        return hits.values.toList()
    }

    fun detail(html: String, slug: String): Detail {
        val title = Regex("""<h1\b[^>]*>([\s\S]*?)</h1>""", RegexOption.IGNORE_CASE)
            .find(html)?.groupValues?.get(1)?.let(NativeProviderParsers::stripTags)
            ?.takeIf(String::isNotBlank)
            ?: Regex("""<title[^>]*>([\s\S]*?)</title>""", RegexOption.IGNORE_CASE)
                .find(html)?.groupValues?.get(1)?.let(NativeProviderParsers::stripTags)
                ?.replace(Regex("""\s+(?:-\s+anime\b|online\b).*$""", RegexOption.IGNORE_CASE), "")
            ?: error("JKAnime title page has no title")

        val listedCount = Regex("""<li\b[^>]*>\s*<span>\s*Episodios:\s*</span>\s*(\d+)\s*</li>""", RegexOption.IGNORE_CASE)
            .find(html)?.groupValues?.get(1)?.toIntOrNull()
            ?: Regex("""<span[^>]*class=["'][^"']*d-block[^"']*["'][^>]*>\s*(\d+)\s+episodios""", RegexOption.IGNORE_CASE)
                .find(html)?.groupValues?.get(1)?.toIntOrNull()
            ?: 0
        // Ongoing series can show "0 episodios" in their metadata while the current episodes
        // are already linked below (Beerus does this). Recover the latest real episode number
        // from links for this exact slug so the title is usable before the site updates its count.
        val linkedCount = anchor.findAll(html).mapNotNull { match ->
            val href = NativeProviderParsers.decodeEntities(match.groupValues[3])
            val uri = runCatching { java.net.URI(href) }.getOrNull() ?: return@mapNotNull null
            if (uri.host != null && !uri.host.equals("jkanime.net", ignoreCase = true) &&
                !uri.host.equals("www.jkanime.net", ignoreCase = true)
            ) return@mapNotNull null
            val path = uri.path.orEmpty().trim('/').split('/')
            if (path.size != 2 || !path[0].equals(slug, ignoreCase = true)) return@mapNotNull null
            path[1].toIntOrNull()
        }.maxOrNull() ?: 0
        val count = maxOf(listedCount, linkedCount)

        fun metadata(label: String): String? = Regex(
            """<li\b[^>]*>\s*<span>\s*$label:\s*</span>([\s\S]*?)</li>""",
            RegexOption.IGNORE_CASE,
        ).find(html)?.groupValues?.get(1)?.let(NativeProviderParsers::stripTags)?.trim()
        val type = metadata("Tipo")?.lowercase().orEmpty()
        val format = when {
            type.contains("pelicula") || type.contains("película") -> "MOVIE"
            type.contains("serie") -> "TV"
            else -> null
        }
        val year = metadata("Temporada")?.let { YEAR.find(it)?.value?.toIntOrNull() }
            ?: Regex("""Emitido:\s*[^<]*(\d{4})""", RegexOption.IGNORE_CASE)
                .find(html)?.groupValues?.get(1)?.toIntOrNull()
        val description = Regex(
            """<meta\b(?=[^>]*(?:name|property)=["'](?:description|og:description)["'])[^>]*content=["']([^"']*)["']""",
            RegexOption.IGNORE_CASE,
        ).find(html)?.groupValues?.get(1)?.let(NativeProviderParsers::decodeEntities)
            ?: Regex("""</h1>\s*<p\b[^>]*>([\s\S]*?)</p>""", RegexOption.IGNORE_CASE)
                .find(html)?.groupValues?.get(1)?.let(NativeProviderParsers::stripTags)

        val languages = Regex("""<li\b[^>]*>\s*<span>\s*Idiomas:\s*</span>([\s\S]*?)</li>""", RegexOption.IGNORE_CASE)
            .find(html)?.groupValues?.get(1).orEmpty()
            .let(NativeProviderParsers::stripTags)
            .lowercase()
        val spanish = languages.contains("español") || languages.contains("espanol") || languages.contains("spanish")
        val latino = languages.contains("latino") || languages.contains("latina")
        val castilian = languages.contains("castellano") || languages.contains("españa")
        val japanese = languages.contains("japon") || languages.contains("japanese")
        val dub = !castilian && (latino || (spanish && !japanese))
        val sub = japanese
        return Detail(title, count, sub, dub, year, format, description)
    }

    fun players(html: String): List<Player> {
        val frames = playerFrame.findAll(html).associate { match ->
            match.groupValues[1].toInt() to NativeProviderParsers.absoluteUrl(BASE, NativeProviderParsers.decodeEntities(match.groupValues[2]))
        }
        return serverButton.findAll(html).mapNotNull { match ->
            val index = match.groupValues[2].toIntOrNull() ?: return@mapNotNull null
            val name = NativeProviderParsers.stripTags(match.groupValues[3]).trim()
            val url = frames[index] ?: return@mapNotNull null
            if (name.isBlank()) null else Player(name, url)
        }.toList()
    }

    fun desuHlsUrl(html: String): String? {
        NativeProviderParsers.hlsUrls(html).firstOrNull()?.let { return it }
        for (match in atobValue.findAll(html)) {
            val encoded = match.groupValues[1]
            val decoded = sequenceOf(Base64.getDecoder(), Base64.getUrlDecoder())
                .mapNotNull { decoder -> runCatching { String(decoder.decode(encoded), StandardCharsets.UTF_8) }.getOrNull() }
                .firstOrNull { it.contains(".m3u8", ignoreCase = true) }
                ?: continue
            NativeProviderParsers.hlsUrls(decoded).firstOrNull()?.let { return it }
        }
        return null
    }
}
