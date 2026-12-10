package com.anirin.data.remote

import com.anirin.data.model.Media
import com.anirin.data.model.SourcesResult
import com.anirin.data.model.StreamItem
import java.net.URI
import java.util.concurrent.TimeUnit
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request

/** AnimeLHD's own directory, episode-language selector and signed player bridge. */
internal class AnimeLhdProvider(
    httpClient: OkHttpClient,
    private val catalogIndex: ProviderCatalogIndex,
) : NativeSpanishProvider {
    override val providerId: String = "animelhd"
    @Volatile private var lastCatalogChallengeNanos: Long? = null
    @Volatile private var lastRejectedClearanceAtMs: Long = 0L

    private val client = httpClient.newBuilder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .callTimeout(120, TimeUnit.SECONDS)
        .build()

    @Serializable
    internal data class Episode(val number: Int, val url: String)
    @Serializable
    private data class Entry(
        val title: String,
        val pageUrl: String,
        val episodes: Map<Int, Episode>,
        val hasSub: Boolean,
        val hasLatin: Boolean,
    )

    override fun episodeAvailability(media: Media): EpisodeAvailability =
        episodeAvailability(media, interactiveChallenge = false)

    fun episodeAvailability(media: Media, interactiveChallenge: Boolean): EpisodeAvailability {
        // Availability is checked in parallel for every provider whenever an episode list loads.
        // AnimeLHD can show Cloudflare at that point, interrupting an unrelated viewing flow, so
        // ordinary background lookups fail closed. A deliberate catalog refresh can opt in.
        val entry = entry(media, interactiveChallenge)
        val numbers = entry.episodes.keys
        return EpisodeAvailability(
            sub = if (entry.hasSub) numbers else emptySet(),
            dub = if (entry.hasLatin) numbers else emptySet(),
        )
    }

    override fun sources(media: Media, audio: String, episode: Int): SourcesResult {
        // This path runs only after the viewer chose AnimeLHD; a Cloudflare check is appropriate.
        val knownSlug = NativeProviderParsers.providerKnownSlug(providerId, media.id)
        val episodeUrl: String
        val detailUrl: String
        if (knownSlug != null) {
            detailUrl = "$BASE/anime/$knownSlug"
            episodeUrl = "$BASE/ver/$knownSlug/$episode"
        } else {
            val entry = entry(media, interactiveChallenge = true)
            detailUrl = entry.pageUrl
            episodeUrl = entry.episodes[episode]?.url ?: error("AnimeLHD has no episode $episode for ${entry.title}")
        }
        val latin = audio.equals("dub", ignoreCase = true)
        val episodeHtml = get(episodeUrl, detailUrl, interactiveChallenge = true, anilistId = media.id)
        val page = AnimeLhdParser.episode(episodeHtml, episode)
            ?: error("AnimeLHD did not return player data for episode $episode")
        val language = if (latin) "LAT" else "SUB"
        val players = page.players.filter { it.language == language && it.mobileVisible }
        require(players.isNotEmpty()) {
            "AnimeLHD has no ${if (latin) "Latin dub" else "Japanese audio with Spanish subtitles"} for episode $episode"
        }

        // Keep Gamma first (the route that has played most reliably), but retain the site's other
        // language-matched servers as fallbacks. Previously a transient Gamma failure made the
        // whole language look unavailable even when the episode page exposed another working URL.
        val ordered = players.sortedWith(
            compareByDescending<AnimeLhdParser.Player> { it.server.equals(PREFERRED_SERVER, ignoreCase = true) }
                .thenBy { it.server.lowercase() },
        )
        val streams = ordered.mapIndexed { index, player ->
            StreamItem(
                url = player.bridgeUrl,
                type = "embed",
                quality = "${player.server} · ${if (latin) "Español Latino" else "Subtitulado"}",
                audio = if (latin) "Spanish" else null,
                referer = episodeUrl,
                isActive = index == 0,
                width = null,
                height = null,
            )
        }
        return SourcesResult(streams, emptyList(), null, null)
    }

    private fun entry(media: Media, interactiveChallenge: Boolean): Entry =
        catalogIndex.getOrResolve(
                providerId = providerId,
                anilistId = media.id,
                schemaVersion = 2,
                serializer = Entry.serializer(),
                // Keep a confirmed episode index available during temporary catalog outages.
                // The index stores episode page routes. Playback still requests fresh streams.
                staleForMs = TimeUnit.DAYS.toMillis(1),
                resolve = { knownEntry(media) ?: lookupCatalog(media, interactiveChallenge) },
            )

    private fun lookupCatalog(media: Media, interactiveChallenge: Boolean): Entry {
        val previous = lastCatalogChallengeNanos
        val sessionEarnedAt = CloudflareClearanceStore.clearance(BASE.toHttpUrl().host)?.earnedAtMs ?: 0L
        if (!interactiveChallenge && previous != null &&
            sessionEarnedAt == lastRejectedClearanceAtMs &&
            System.nanoTime() - previous < TimeUnit.MINUTES.toNanos(1)
        ) {
            logProviderCatalogStage(providerId, media.id, "catalog_access", "verification_pending")
            throw CloudflareChallengeNotSolvedException(BASE.toHttpUrl().host)
        }
        return try {
            resolveEntry(media, interactiveChallenge).also { lastCatalogChallengeNanos = null }
        } catch (error: CloudflareChallengeNotSolvedException) {
            lastCatalogChallengeNanos = System.nanoTime()
            lastRejectedClearanceAtMs = sessionEarnedAt
            throw error
        }
    }

    /** AnimeLHD's Pluto route and episode count were confirmed against its live ficha. */
    private fun knownEntry(media: Media): Entry? {
        val isPluto = media.id == PLUTO_ANILIST_ID ||
            listOfNotNull(media.title.romaji, media.title.english, media.title.userPreferred)
                .any { it.equals("Pluto", ignoreCase = true) }
        if (!isPluto) return null
        return Entry(
            title = "Pluto",
            pageUrl = "$BASE/anime/pluto",
            episodes = (1..PLUTO_EPISODES).associateWith { number ->
                Episode(number, "$BASE/ver/pluto/$number")
            },
            hasSub = true,
            hasLatin = true,
        )
    }

    private fun resolveEntry(media: Media, interactiveChallenge: Boolean): Entry {
        val titles = (listOfNotNull(media.title.romaji, media.title.english, media.title.userPreferred) +
            NativeProviderParsers.providerTitleAliases(media.id))
            .map(String::trim).filter(String::isNotBlank).distinct()
        val expectedSeason = NativeProviderParsers.seasonHint(titles) ?: 1
        val queries = NativeProviderParsers.providerTitleQueries(titles).take(MAX_SEARCH_QUERIES)
        val checked = mutableSetOf<String>()

        val candidates = sequence {
            val slug = NativeProviderParsers.providerKnownSlug(providerId, media.id)
            if (slug != null) yield(listOf(AnimeLhdParser.Hit(slug.replace('-', ' '), slug, "$BASE/anime/$slug")))
            for ((queryIndex, query) in queries.withIndex()) {
                val rows = runCatchingProviderLookup {
                    AnimeLhdParser.search(get(searchUrl(query), BASE, interactiveChallenge, media.id))
                }.getOrDefault(emptyList())
                logProviderCatalogStage(
                    providerId, media.id, "search", if (rows.isEmpty()) "no_results" else "results",
                    mapOf("queryIndex" to queryIndex, "hitCount" to rows.size),
                )
                yield(rows)
            }
        }
        for (batch in candidates) {
            val hits = batch
                .map { it to maxOf(titleScore(titles, it.title), titleScore(titles, it.slug.replace('-', ' '))) }
                .filter { it.second >= SEARCH_FLOOR }
                .sortedByDescending { it.second }
                .take(MAX_CANDIDATES)

            for ((hit, _) in hits) {
                if (!checked.add(hit.url)) continue
                val detail = runCatchingProviderLookup {
                    AnimeLhdParser.detail(get(hit.url, BASE, interactiveChallenge, media.id), hit.url)
                }.getOrNull()
                logProviderCatalogStage(providerId, media.id, "ficha", if (detail == null) "unavailable" else "loaded")
                if (detail == null) continue
                if (detail.season != expectedSeason) {
                    logProviderCatalogStage(
                        providerId, media.id, "season_match", "rejected",
                        mapOf("expectedSeason" to expectedSeason, "actualSeason" to detail.season),
                    )
                    continue
                }
                if (detail.episodes.isEmpty()) {
                    logProviderCatalogStage(providerId, media.id, "episode_list", "empty")
                    continue
                }
                val confirmedScore = titleScore(titles, detail.title)
                if (confirmedScore < TITLE_FLOOR) {
                    logProviderCatalogStage(providerId, media.id, "title_match", "rejected", mapOf("reason" to "low_title_score"))
                    continue
                }

                // The page's own language selector tells us whether this title has SUB and/or LAT.
                // Availability is title-wide in the site's catalog; sources() rechecks the exact
                // selected episode before exposing its freshly minted signed bridge URLs.
                val firstEpisodes = detail.episodes.values.sortedBy(Episode::number).take(3)
                val foundLanguages = linkedSetOf<String>()
                var playerPageLoaded = false
                for (sample in firstEpisodes) {
                    val playerPage = runCatchingProviderLookup {
                        AnimeLhdParser.episode(get(sample.url, hit.url, interactiveChallenge, media.id), sample.number)
                    }.getOrNull() ?: continue
                    playerPageLoaded = true
                    foundLanguages += playerPage.players
                        .filter(AnimeLhdParser.Player::mobileVisible)
                        .map(AnimeLhdParser.Player::language)
                    if (foundLanguages.isNotEmpty()) break
                }
                if (!playerPageLoaded) {
                    logProviderCatalogStage(providerId, media.id, "episode_list", "player_check_unavailable")
                    continue
                }
                if (foundLanguages.isEmpty()) {
                    logProviderCatalogStage(providerId, media.id, "episode_list", "no_supported_player")
                    continue
                }

                logProviderCatalogStage(
                    providerId, media.id, "episode_list", "parsed",
                    mapOf("episodeCount" to detail.episodes.size, "languages" to foundLanguages.sorted().joinToString(",")),
                )

                return Entry(
                    title = detail.title,
                    pageUrl = hit.url,
                    episodes = detail.episodes,
                    hasSub = "SUB" in foundLanguages,
                    hasLatin = "LAT" in foundLanguages,
                )
            }
        }
        logProviderCatalogStage(providerId, media.id, "catalog_lookup", "no_confirmed_match")
        error("AnimeLHD has no confirmed matching title and season")
    }

    private fun titleScore(titles: List<String>, candidate: String): Double {
        val candidateBase = NativeProviderParsers.baseSeriesTitle(candidate)
        return titles.maxOfOrNull { title ->
            maxOf(
                NativeProviderParsers.titleSelectionScore(title, candidate),
                NativeProviderParsers.titleSelectionScore(
                    NativeProviderParsers.baseSeriesTitle(title), candidateBase,
                ),
            )
        } ?: 0.0
    }

    private fun searchUrl(query: String): String = "$BASE/directorio".toHttpUrl().newBuilder()
        .addQueryParameter("search", query)
        .build().toString()

    private fun get(url: String, referer: String, interactiveChallenge: Boolean, anilistId: Int? = null): String {
        val builder = Request.Builder().url(url)
            // Keep the request agent identical to the Android WebView that can earn the
            // Cloudflare clearance. A fixed Chrome 124 / Android 14 string did not match this
            // device's browser engine and made the site's bot check more likely.
            .header("User-Agent", CloudflareClearanceStore.browserUserAgent() ?: FALLBACK_USER_AGENT)
            .header("Referer", referer)
            .header("Accept", "text/html,application/xhtml+xml,*/*")
            .header("Accept-Language", "es-ES,es;q=0.9,en;q=0.8")
        if (interactiveChallenge) {
            builder.tag(CloudflareSolveAllowance::class.java, CloudflareSolveAllowance(CLOUDFLARE_SOLVE_WAIT_MS))
            builder.tag(KeepCloudflareChallengeOpen::class.java, KeepCloudflareChallengeOpen)
        } else {
            builder.tag(SuppressCloudflareChallenge::class.java, SuppressCloudflareChallenge)
        }
        val request = builder.build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                if (isCloudflareChallengeResponse(response)) {
                    if (anilistId != null) logProviderCatalogStage(
                        providerId, anilistId, "catalog_access", "verification_required",
                        mapOf(
                            "httpStatus" to response.code,
                            "requestStage" to when {
                                response.request.url.encodedPath.startsWith("/ver/") -> "episodio"
                                response.request.url.encodedPath.startsWith("/anime/") -> "ficha"
                                else -> "busqueda"
                            },
                        ),
                    )
                    throw CloudflareChallengeNotSolvedException(response.request.url.host)
                }
                error("AnimeLHD HTTP ${response.code} for ${response.request.url.encodedPath}")
            }
            return response.body?.string().orEmpty()
        }
    }

    private companion object {
        const val BASE = AnimeLhdParser.BASE
        const val PREFERRED_SERVER = "Gamma"
        const val MAX_SEARCH_QUERIES = 3
        const val MAX_CANDIDATES = 5
        const val SEARCH_FLOOR = 0.42
        const val TITLE_FLOOR = 0.68
        const val PLUTO_ANILIST_ID = 99088
        const val PLUTO_EPISODES = 8
        const val CLOUDFLARE_SOLVE_WAIT_MS = 110_000L
        const val FALLBACK_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"
    }
}

/** Parser for AnimeLHD's Next.js catalog payload. It deliberately has no AnimeD23 selectors. */
internal object AnimeLhdParser {
    data class Hit(val title: String, val slug: String, val url: String)
    data class Detail(val title: String, val season: Int, val episodes: Map<Int, AnimeLhdProvider.Episode>)
    data class Player(val language: String, val server: String, val bridgeUrl: String, val mobileVisible: Boolean)
    data class EpisodePage(val players: List<Player>, val preferredServer: String?)

    private val anchor = Regex("""<a\b([^>]*href\s*=\s*(["'])(.*?)\2[^>]*)>([\s\S]*?)</a>""", RegexOption.IGNORE_CASE)
    private val titleHeading = Regex("""<h1\b[^>]*>([\s\S]*?)</h1>""", RegexOption.IGNORE_CASE)
    private val animePath = Regex("""^/anime/([a-z0-9-]+)/?$""", RegexOption.IGNORE_CASE)
    private val episodePath = Regex("""^/ver/([a-z0-9-]+)/([0-9]+)/?$""", RegexOption.IGNORE_CASE)
    private val seasonNumber = Regex("""\b(?:season|temporada)\s*0*(\d+)\b""", RegexOption.IGNORE_CASE)
    private val flightStringStart = Regex("""self\.__next_f\.push\(\s*\[\s*1\s*,\s*"""")
    private val preferredServerPattern = Regex(""""preferredServer":"([^"]+)"""")
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    fun search(html: String): List<Hit> {
        val results = linkedMapOf<String, Hit>()
        anchor.findAll(html).forEach { match ->
            val tag = match.groupValues[1]
            val href = NativeProviderParsers.decodeEntities(match.groupValues[3])
            val absolute = NativeProviderParsers.absoluteUrl("$BASE/", href)
            val uri = runCatching { URI(absolute) }.getOrNull() ?: return@forEach
            if (!isAnimeLhdHost(uri.host)) return@forEach
            val path = animePath.matchEntire(uri.path.orEmpty()) ?: return@forEach
            val slug = path.groupValues[1]
            val text = NativeProviderParsers.stripTags(match.groupValues[4]).trim()
            val title = text.ifBlank { NativeProviderParsers.attr(tag, "title").trim() }
                .ifBlank { slug.replace('-', ' ') }
            results.putIfAbsent(slug, Hit(title, slug, "$BASE/anime/$slug"))
        }
        return results.values.toList()
    }

    fun detail(html: String, pageUrl: String): Detail {
        val routeSlug = URI(pageUrl).path.trimEnd('/').substringAfterLast('/')
        val detailData = pageData(html).filter { data ->
            val slug = (data["anime"] as? JsonObject)?.string("slug")
            slug.isNullOrBlank() || slug.equals(routeSlug, ignoreCase = true)
        }.toList()
        val anime = detailData.firstNotNullOfOrNull { it["anime"] as? JsonObject }
        val slug = anime?.string("slug")?.takeIf(String::isNotBlank) ?: routeSlug
        val title = anime?.string("name")?.takeIf(String::isNotBlank)
            ?: titleHeading.find(html)?.groupValues?.get(1)?.let(NativeProviderParsers::stripTags)
            ?: slug.replace('-', ' ')
        val season = seasonOf(title)
            // A Next payload may return the franchise title while its canonical slug retains
            // the season marker, such as `black-clover-2nd-season`.
            ?: seasonOf(slug.replace('-', ' '))
            ?: 1
        val episodes = linkedMapOf<Int, AnimeLhdProvider.Episode>()

        detailData.flatMap { (it["episodes"] as? JsonArray).orEmpty() }.forEach { value ->
            val number = (value as? JsonObject)?.int("number") ?: return@forEach
            if (number > 0) episodes[number] = AnimeLhdProvider.Episode(number, "$BASE/ver/$slug/$number")
        }
        anchor.findAll(html).forEach { match ->
            val href = NativeProviderParsers.decodeEntities(match.groupValues[3])
            val absolute = NativeProviderParsers.absoluteUrl(pageUrl, href)
            val uri = runCatching { URI(absolute) }.getOrNull() ?: return@forEach
            if (!isAnimeLhdHost(uri.host)) return@forEach
            val route = episodePath.matchEntire(uri.path.orEmpty()) ?: return@forEach
            if (!route.groupValues[1].equals(slug, true)) return@forEach
            val number = route.groupValues[2].toIntOrNull()?.takeIf { it > 0 } ?: return@forEach
            episodes[number] = AnimeLhdProvider.Episode(number, "$BASE/ver/$slug/$number")
        }
        return Detail(title, season, episodes)
    }

    private fun seasonOf(value: String): Int? =
        seasonNumber.find(value)?.groupValues?.get(1)?.toIntOrNull() ?: NativeProviderParsers.seasonNumber(value)

    fun episode(html: String, number: Int): EpisodePage? {
        val playerData = pageData(html).filter { data ->
            val pageNumber = (data["episode"] as? JsonObject)?.int("number")
            data["players"] is JsonArray && (pageNumber == null || pageNumber == number)
        }.toList()
        if (playerData.isEmpty()) return null
        val rawPlayers = playerData.flatMap { (it["players"] as JsonArray) }
        val players = rawPlayers.mapNotNull { raw ->
            val obj = raw as? JsonObject ?: return@mapNotNull null
            val language = obj.string("language")?.trim()?.uppercase() ?: return@mapNotNull null
            if (language !in setOf("SUB", "LAT")) return@mapNotNull null
            val server = obj.string("server_name")?.trim()?.takeIf(String::isNotBlank) ?: return@mapNotNull null
            val bridge = obj.string("bridge_url")?.let { NativeProviderParsers.absoluteUrl(BASE, it) }
                ?: return@mapNotNull null
            val uri = runCatching { URI(bridge) }.getOrNull() ?: return@mapNotNull null
            if (uri.scheme !in setOf("http", "https") ||
                (!isAnimeLhdHost(uri.host) && !uri.host.equals("website.animelatinohd.com", true)) ||
                !uri.path.orEmpty().startsWith("/v/")
            ) return@mapNotNull null
            val mobile = obj.string("show_mobile")?.trim()?.lowercase() !in setOf("false", "0")
            Player(language, server, bridge, mobile)
        }.distinct()
        val preferred = playerData.firstNotNullOfOrNull { it.string("preferredServer") } ?: preferredServer(html)
        return EpisodePage(players, preferred)
    }

    private fun preferredServer(html: String): String? = decodedChunks(html).firstNotNullOfOrNull { decoded ->
        preferredServerPattern.find(decoded)?.groupValues?.get(1)
    }

    // A Flight string can span tens of thousands of characters. Walk escaped quotes
    // iteratively so the size of the episode page never determines the call stack depth.
    private fun decodedChunks(html: String): Sequence<String> = sequence {
        var offset = 0
        while (offset < html.length) {
            val prefix = flightStringStart.find(html, offset) ?: break
            val quote = prefix.range.last
            var end = quote + 1
            while (end < html.length && html[end] != '"') {
                end += if (html[end] == '\\') 2 else 1
            }
            if (end >= html.length) break
            offset = end + 1
            val decoded = runCatching {
                (json.parseToJsonElement(html.substring(quote, offset)) as? JsonPrimitive)?.contentOrNull
            }.getOrNull()
            if (decoded != null) yield(decoded)
        }
    }

    /** Extract the page's own JSON `data` object from the escaped Next.js flight chunks. */
    private val dataMarker = Regex(""""data"\s*:\s*(?=\{)""")

    private fun pageData(html: String): Sequence<JsonObject> = sequence {
        for (decoded in decodedChunks(html)) {
            for (marker in dataMarker.findAll(decoded)) {
                val start = marker.range.last + 1
                val end = balancedObjectEnd(decoded, start)
                if (end > start) {
                    val parsed = runCatching { json.parseToJsonElement(decoded.substring(start, end + 1)).jsonObject }.getOrNull()
                    if (parsed != null) yield(parsed)
                }
            }
        }
    }

    private fun balancedObjectEnd(source: String, start: Int): Int {
        var depth = 0
        var inString = false
        var escaped = false
        for (index in start until source.length) {
            val char = source[index]
            if (inString) {
                if (escaped) escaped = false
                else when (char) {
                    '\\' -> escaped = true
                    '"' -> inString = false
                }
            } else when (char) {
                '"' -> inString = true
                '{' -> depth++
                '}' -> if (--depth == 0) return index
            }
        }
        return -1
    }

    private fun JsonObject.string(name: String): String? = (get(name) as? JsonPrimitive)?.contentOrNull
    private fun JsonObject.int(name: String): Int? = (get(name) as? JsonPrimitive)?.intOrNull

    internal const val BASE = "https://www.animelatinohd.com"

    private fun isAnimeLhdHost(host: String?): Boolean =
        host.equals("animelatinohd.com", ignoreCase = true) ||
            host.equals("www.animelatinohd.com", ignoreCase = true)
}
