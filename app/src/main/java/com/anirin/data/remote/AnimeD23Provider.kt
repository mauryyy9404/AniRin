package com.anirin.data.remote

import com.anirin.data.model.Media
import com.anirin.data.model.SourcesResult
import com.anirin.data.model.StreamItem
import kotlinx.serialization.Serializable
import java.net.URI
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request

/** AnimeD23's Spanish catalog. Episode-level audio badges and player URLs are resolved on demand. */
internal class AnimeD23Provider(
    httpClient: OkHttpClient,
    private val catalogIndex: ProviderCatalogIndex,
) : NativeSpanishProvider {
    override val providerId = "animed23"

    // On some Android networks the configured app resolver reaches an AnimeD23 address that
    // stalls during TCP connect, while Brave can load the same host. Try the system resolver's
    // addresses first as well as the app's configured answers, with a short per-address connect
    // budget so a dead route does not consume the entire catalogue lookup before trying the next.
    private val client = httpClient.newBuilder()
        .dns(object : Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                val configured = runCatching { httpClient.dns.lookup(hostname) }.getOrDefault(emptyList())
                if (!hostname.equals(BASE_HOST, ignoreCase = true) &&
                    !hostname.endsWith(".$BASE_HOST", ignoreCase = true)
                ) {
                    return configured.ifEmpty { Dns.SYSTEM.lookup(hostname) }
                }
                val system = runCatching { Dns.SYSTEM.lookup(hostname) }.getOrDefault(emptyList())
                return (system + configured).distinct().ifEmpty { throw UnknownHostException(hostname) }
            }
        })
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .callTimeout(15, TimeUnit.SECONDS)
        .build()

    @Serializable
    internal data class Episode(val url: String, val sub: Boolean, val latin: Boolean)
    @Serializable
    private data class Entry(val title: String, val url: String, val episodes: Map<Int, Episode>)

    override fun episodeAvailability(media: Media): EpisodeAvailability {
        val episodes = entry(media).episodes
        return EpisodeAvailability(
            sub = episodes.filterValues(Episode::sub).keys,
            dub = episodes.filterValues(Episode::latin).keys,
        )
    }

    override fun sources(media: Media, audio: String, episode: Int): SourcesResult {
        val entry = entry(media)
        val selected = entry.episodes[episode] ?: error("AnimeD23 has no episode $episode for ${entry.title}")
        val isLatin = audio.equals("dub", ignoreCase = true)
        require(if (isLatin) selected.latin else selected.sub) {
            "AnimeD23 has no ${if (isLatin) "Latin dub" else "Spanish subtitles"} for episode $episode"
        }
        val language = if (isLatin) "LAT" else "SUB"
        val episodeHtml = get(selected.url, entry.url)
        val container = AnimeD23Parser.containerUrl(episodeHtml)
            ?: error("AnimeD23 did not provide a player container for episode $episode")
        val playerUrl = container.toHttpUrl().newBuilder()
            .setQueryParameter("open", "1")
            .setQueryParameter("lang", language)
            .build().toString()
        val containerHtml = get(playerUrl, selected.url)
        val players = AnimeD23Parser.players(containerHtml, playerUrl)
        if (players.isEmpty()) error("AnimeD23 returned no supported players for episode $episode ($language)")

        // Prefer the best resolution advertised by a mirror (for example OK 1080p over Byse
        // 720p). Stable ordering preserves AnimeD23's own server order when qualities tie or are
        // not exposed, and the active flag makes automatic playback start with the best-known one.
        val orderedPlayers = players.withIndex()
            .sortedWith(compareByDescending<IndexedValue<AnimeD23Parser.Player>> { it.value.kind == "mp4" }
                .thenByDescending { it.value.height ?: 0 }
                .thenBy { it.index })
            .map { it.value }
        val streams = orderedPlayers.mapIndexed { index, player ->
            StreamItem(
                url = player.url,
                type = player.kind,
                quality = player.quality,
                audio = if (isLatin) "Spanish" else null,
                referer = playerUrl,
                isActive = index == 0,
                width = null,
                // Keep mirror resolutions as ordering metadata, not native rendition heights:
                // every URL is a separate web player, so the watch sheet must still list Byse,
                // Mega, OK and Abyss as distinct server choices.
                height = null,
            )
        }
        return SourcesResult(streams, emptyList(), null, null)
    }

    private fun entry(media: Media): Entry {
        return catalogIndex.getOrResolve(
            providerId = providerId,
            anilistId = media.id,
            // Version 2 reparses episode-card language badges (LAT/SUB/CAST); older cached entries
            // can contain the episode URLs while silently omitting the newly parsed LAT flag.
            schemaVersion = 2,
            serializer = Entry.serializer(),
            resolve = { resolveEntry(media) },
        )
    }

    private fun resolveEntry(media: Media): Entry {
        val titles = (listOfNotNull(media.title.english, media.title.romaji, media.title.userPreferred) +
            NativeProviderParsers.providerTitleAliases(media.id))
            .map(String::trim).filter(String::isNotBlank).distinct()
        val expectedSeason = NativeProviderParsers.seasonHint(titles) ?: 1
        val expectedYear = media.startDate?.year ?: media.seasonYear
        val checked = mutableSetOf<String>()
        var detailChecks = 0
        var chosen: Entry? = null

        val knownSlug = NativeProviderParsers.providerKnownSlug(providerId, media.id)
        for ((queryIndex, query) in NativeProviderParsers.providerTitleQueries(titles)
            .take(MAX_SEARCH_QUERIES).withIndex()
        ) {
            if (detailChecks >= MAX_DETAIL_CHECKS) break
            val knownHit = if (queryIndex == 0 && knownSlug != null) {
                listOf(AnimeD23Parser.Hit(titles.first(), "$BASE/anime/$knownSlug/"))
            } else emptyList()
            val hits = knownHit + runCatchingProviderLookup {
                AnimeD23Parser.search(get(searchUrl(query), "$BASE/"))
            }.getOrDefault(emptyList())
            logProviderCatalogStage(
                providerId, media.id, "search", if (hits.isEmpty()) "no_results" else "results",
                mapOf("queryIndex" to queryIndex, "hitCount" to hits.size, "usedKnownRoute" to knownHit.isNotEmpty()),
            )
            val candidates = hits.map { hit ->
                hit to titleScore(titles, hit.title)
            }.filter { (_, score) -> score >= SEARCH_FLOOR }
                .sortedByDescending { it.second }
                .take(MAX_CANDIDATES)

            for ((hit, score) in candidates) {
                if (detailChecks >= MAX_DETAIL_CHECKS) break
                if (!checked.add(hit.url)) continue
                detailChecks++
                val detail = runCatchingProviderLookup {
                    AnimeD23Parser.detail(get(hit.url, "$BASE/"), hit.url)
                }.getOrNull()
                logProviderCatalogStage(providerId, media.id, "ficha", if (detail == null) "unavailable" else "loaded")
                if (detail == null) continue
                if (detail.episodes.isEmpty()) {
                    logProviderCatalogStage(providerId, media.id, "episode_list", "empty")
                    continue
                }
                if (detail.season != expectedSeason) {
                    logProviderCatalogStage(
                        providerId, media.id, "season_match", "rejected",
                        mapOf("expectedSeason" to expectedSeason, "actualSeason" to detail.season),
                    )
                    continue
                }
                if (expectedYear != null && detail.year != null && kotlin.math.abs(expectedYear - detail.year) > YEAR_TOLERANCE) {
                    logProviderCatalogStage(providerId, media.id, "title_match", "rejected", mapOf("reason" to "year_mismatch"))
                    continue
                }
                val titleScore = titleScore(titles, detail.title)
                val combined = maxOf(
                    score,
                    (titleScore + NativeProviderParsers.descriptionOverlap(media.description, detail.description) * 0.12)
                        .coerceAtMost(1.0),
                )
                if (combined < TITLE_FLOOR) {
                    logProviderCatalogStage(providerId, media.id, "title_match", "rejected", mapOf("reason" to "low_title_score"))
                    continue
                }
                chosen = Entry(detail.title, hit.url, detail.episodes)
                logProviderCatalogStage(
                    providerId, media.id, "episode_list", "parsed",
                    mapOf("episodeCount" to detail.episodes.size, "maxEpisode" to (detail.episodes.keys.maxOrNull() ?: 0)),
                )
                break
            }
            if (chosen != null) break
        }
        val confirmed = chosen ?: error("AnimeD23 has no confirmed matching title and season")
        return confirmed
    }

    /** Match translated season markers while still checking the season number separately. */
    private fun titleScore(titles: List<String>, candidate: String): Double {
        val candidateBase = baseTitle(candidate)
        return titles.maxOfOrNull { title ->
            maxOf(
                NativeProviderParsers.titleSelectionScore(title, candidate),
                NativeProviderParsers.titleSelectionScore(baseTitle(title), candidateBase),
            )
        } ?: 0.0
    }

    private fun baseTitle(title: String): String = NativeProviderParsers.baseSeriesTitle(
        SPANISH_SEASON_SUFFIX.replace(title, " ").trim(),
    )

    private fun searchUrl(query: String): String = BASE.toHttpUrl().newBuilder()
        .addQueryParameter("s", query)
        .build().toString()

    private fun get(url: String, referer: String): String {
        val request = Request.Builder().url(url)
            .header("User-Agent", USER_AGENT)
            .header("Referer", referer)
            .header("Accept", "text/html,application/xhtml+xml,*/*")
            .build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) error("AnimeD23 HTTP ${response.code} for ${response.request.url.encodedPath}")
            return response.body?.string().orEmpty()
        }
    }

    private companion object {
        const val BASE = "https://animed23.com"
        const val BASE_HOST = "animed23.com"
        const val SEARCH_FLOOR = 0.42
        const val TITLE_FLOOR = 0.68
        const val MAX_SEARCH_QUERIES = 3
        const val MAX_CANDIDATES = 5
        const val MAX_DETAIL_CHECKS = 6
        const val YEAR_TOLERANCE = 1
        val SPANISH_SEASON_SUFFIX = Regex("""\s*\btemporada\s*\d+\s*$""", RegexOption.IGNORE_CASE)
        const val USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"
    }
}

internal object AnimeD23Parser {
    data class Hit(val title: String, val url: String)
    data class Detail(
        val title: String,
        val year: Int?,
        val season: Int,
        val description: String?,
        val episodes: Map<Int, AnimeD23Provider.Episode>,
    )
    data class Player(val name: String, val url: String, val kind: String, val quality: String?, val height: Int?)

    private val anchor = Regex("""<a\b([^>]*href\s*=\s*(["'])(.*?)\2[^>]*)>([\s\S]*?)</a>""", RegexOption.IGNORE_CASE)
    private val episodeListItem = Regex("""<li\b[^>]*>[\s\S]*?</li>""", RegexOption.IGNORE_CASE)
    private val anchorTag = Regex("""<a\b[^>]*>""", RegexOption.IGNORE_CASE)
    private val heading = Regex("""<h1\b[^>]*>([\s\S]*?)</h1>""", RegexOption.IGNORE_CASE)
    private val episodePath = Regex("""/capitulo/([^/]+)-ep-(\d+)/?$""", RegexOption.IGNORE_CASE)
    private val emissionYear = Regex(
        """<dt\b[^>]*>\s*(?:Emisi[oó]n|Aired)\s*</dt>\s*<dd\b[^>]*>[\s\S]*?\b((?:19|20)\d{2})\b""",
        RegexOption.IGNORE_CASE,
    )
    private val searchTitle = Regex("""<h[2-4]\b[^>]*>([\s\S]*?)</h[2-4]>""", RegexOption.IGNORE_CASE)
    private val playerButton = Regex(
        """<(?:button|a)\b[^>]*data-player-url=["'][^"']+["'][^>]*>[\s\S]*?</(?:button|a)>""",
        RegexOption.IGNORE_CASE,
    )
    private val resolution = Regex("""\b(\d{3,4}p)\b""", RegexOption.IGNORE_CASE)
    private val episodeLanguages = Regex("""\b(LAT|SUB|CAST)\b""", RegexOption.IGNORE_CASE)
    private val seasonLabel = Regex("""\btemporada\s*(\d+)\b""", RegexOption.IGNORE_CASE)
    private val descriptionMeta = Regex(
        """<meta\b(?=[^>]*property=["']og:description["'])[^>]*content=["']([^"']*)""",
        RegexOption.IGNORE_CASE,
    )
    private val allowedHosts = listOf("bysesukior.com", "archive.org", "mega.nz", "ok.ru", "abyssplayer.com")

    fun search(html: String): List<Hit> = anchor.findAll(html).mapNotNull { match ->
        val href = NativeProviderParsers.decodeEntities(match.groupValues[3])
        val titleBlock = match.groupValues[4]
        val title = searchTitle.find(titleBlock)?.groupValues?.get(1)?.let(NativeProviderParsers::stripTags)
            ?.takeIf(String::isNotBlank) ?: NativeProviderParsers.stripTags(titleBlock)
        hit(title, href)
    }.distinctBy(Hit::url).toList()

    private fun hit(title: String, href: String): Hit? {
        val absolute = NativeProviderParsers.absoluteUrl("https://animed23.com/", href)
        val uri = runCatching { URI(absolute) }.getOrNull() ?: return null
        if (uri.host?.equals("animed23.com", ignoreCase = true) != true) return null
        val path = uri.path.orEmpty()
        if (!path.startsWith("/anime/") || path.trim('/').count { it == '/' } != 1) return null
        val cleanTitle = title.trim().ifBlank { path.removePrefix("/anime/").trim('/').replace('-', ' ') }
        return cleanTitle.takeIf(String::isNotBlank)?.let { Hit(it, absolute) }
    }

    fun detail(html: String, pageUrl: String): Detail {
        val title = heading.find(html)?.groupValues?.get(1)?.let(NativeProviderParsers::stripTags)
            ?.takeIf(String::isNotBlank) ?: error("AnimeD23 page has no title")
        val season = seasonLabel.find(title)?.groupValues?.get(1)?.toIntOrNull() ?: 1
        // The site's SEO title can contain the current year even for old shows, e.g. the 2017
        // Black Clover page is indexed as "Black Clover (2026)". Only trust the actual Emisión
        // field on the detail page when comparing a candidate to AniList metadata.
        val year = emissionYear.find(html)?.groupValues?.get(1)?.toIntOrNull()
        val description = descriptionMeta.find(html)?.groupValues?.get(1)?.let(NativeProviderParsers::decodeEntities)
        val episodes = linkedMapOf<Int, AnimeD23Provider.Episode>()
        val listItems = episodeListItem.findAll(html).toList()
        anchor.findAll(html).forEach { match ->
            val href = NativeProviderParsers.decodeEntities(match.groupValues[3])
            val absolute = NativeProviderParsers.absoluteUrl(pageUrl, href)
            val path = runCatching { URI(absolute).path.orEmpty() }.getOrDefault("")
            val episodeMatch = episodePath.matchEntire(path) ?: return@forEach
            val number = episodeMatch.groupValues[2].toIntOrNull()?.takeIf { it > 0 } ?: return@forEach
            // AnimeD23 can render the language badges as siblings of the episode link inside the
            // same list item. Read the whole card so a visible LAT badge is not lost just because
            // it sits outside the anchor's text.
            val episodeBlock = listItems.firstOrNull {
                it.range.first <= match.range.first && it.range.last >= match.range.last
            }?.value ?: match.groupValues[4]
            val labels = episodeLanguages.findAll(NativeProviderParsers.stripTags(episodeBlock))
                .map { it.groupValues[1].uppercase() }.toSet()
            val previous = episodes[number]
            episodes[number] = AnimeD23Provider.Episode(
                url = absolute,
                sub = "SUB" in labels || previous?.sub == true,
                latin = "LAT" in labels || previous?.latin == true,
            )
        }
        return Detail(title, year, season, description, episodes)
    }

    fun containerUrl(html: String): String? {
        val tags = anchorTag.findAll(html).map { it.value }.toList()
        val href = tags.asSequence().map { NativeProviderParsers.attr(it, "href") }
            .firstOrNull { it.contains("container.php", ignoreCase = true) }
            ?: Regex("""<iframe\b[^>]*src=["']([^"']*container\.php[^"']*)["']""", RegexOption.IGNORE_CASE)
                .find(html)?.groupValues?.get(1)?.let(NativeProviderParsers::decodeEntities)
            ?: return null
        val absolute = NativeProviderParsers.absoluteUrl("https://animed23.online/", href)
        val uri = runCatching { URI(absolute) }.getOrNull() ?: return null
        return absolute.takeIf { uri.scheme in setOf("http", "https") && uri.host?.endsWith("animed23.online", true) == true }
    }

    fun players(html: String, referer: String): List<Player> = playerButton.findAll(html).mapNotNull { match ->
        val tag = match.value
        val label = NativeProviderParsers.attr(tag, "data-player-label").trim()
        val rawUrl = NativeProviderParsers.attr(tag, "data-player-url").trim()
        val rawKind = NativeProviderParsers.attr(tag, "data-player-kind").trim().lowercase()
        if (label.isBlank() || label.equals("Epsilon", ignoreCase = true) || rawUrl.isBlank()) return@mapNotNull null
        val absolute = NativeProviderParsers.absoluteUrl(referer, rawUrl)
        val uri = runCatching { URI(absolute) }.getOrNull() ?: return@mapNotNull null
        if (uri.scheme !in setOf("http", "https") || allowedHosts.none { host ->
                uri.host.equals(host, true) || uri.host.endsWith(".$host", true)
            }) return@mapNotNull null
        val kind = when (rawKind) {
            "video", "mp4" -> "mp4"
            "iframe", "embed" -> "embed"
            else -> return@mapNotNull null
        }
        val text = NativeProviderParsers.stripTags(tag)
        val resolutionLabel = resolution.find("$label $text")?.groupValues?.get(1)?.lowercase()
        val height = resolutionLabel?.removeSuffix("p")?.toIntOrNull()
        Player(label, absolute, kind, resolutionLabel?.let { "$label · $it" } ?: label, height)
    }.distinctBy(Player::url).toList()
}
