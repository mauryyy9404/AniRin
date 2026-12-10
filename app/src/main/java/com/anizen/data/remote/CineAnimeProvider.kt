package com.anizen.data.remote

import com.anizen.data.model.Media
import com.anizen.data.model.SourcesResult
import com.anizen.data.model.StreamItem
import com.anizen.data.model.SubtitleItem
import com.anizen.ui.rethrowIfCancellation
import java.net.URI
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request

/** CineAnime's English-title catalog and HLS resolver. */
internal class CineAnimeProvider(
    httpClient: OkHttpClient,
    private val resolveMegaPlay: (String, String) -> SourcesResult,
    private val catalogIndex: ProviderCatalogIndex,
) : NativeSpanishProvider {
    override val providerId: String = "cineanime"

    private val client = httpClient.newBuilder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .callTimeout(10, TimeUnit.SECONDS)
        .build()

    @Serializable
    internal data class Episode(
        val number: Int,
        val url: String,
        val fallbackUrls: List<String> = emptyList(),
        /** Catalog index used by CineAnime's playback API; movie episode 0 maps to app episode 1. */
        val playbackNumber: Int = number,
        /** Keep each fallback route paired with its own API index (often 0 or 1 for films). */
        val fallbackPlaybackNumbers: List<Int> = emptyList(),
        /** Some movie watch routes use an internal UUID instead of the ficha slug. */
        val playbackSlug: String? = null,
        val fallbackPlaybackSlugs: List<String?> = emptyList(),
    ) {
        fun watchRoutes(defaultSlug: String): List<WatchRoute> = buildList {
            add(WatchRoute(url, playbackNumber, playbackSlug ?: defaultSlug))
            fallbackUrls.forEachIndexed { index, fallback ->
                add(
                    WatchRoute(
                        fallback,
                        fallbackPlaybackNumbers.getOrNull(index) ?: playbackNumber,
                        fallbackPlaybackSlugs.getOrNull(index) ?: defaultSlug,
                    ),
                )
            }
        }.distinctBy(WatchRoute::url)
    }

    internal data class WatchRoute(val url: String, val playbackNumber: Int, val playbackSlug: String)

    @Serializable
    private data class Entry(
        val title: String,
        val slug: String,
        val episodes: Map<Int, Episode>,
        val audioTracks: Set<String> = emptySet(),
        val subtitleLanguages: Set<String> = emptySet(),
    )

    private data class PlaybackSource(
        val streams: List<StreamItem>,
        val audioTracks: Set<String>,
        val subtitles: List<PlaybackSubtitle>,
        val episodeUrl: String,
        /** Audio languages are tied to each HLS variant; a sibling variant may use another dub. */
        val streamAudioTracks: Map<String, Set<String>> = emptyMap(),
        /** Some CineAnime HLS variants include Spanish subtitles in the video itself. */
        val hasSpanishSubtitleTrack: Boolean = false,
    )

    private data class PlaybackSubtitle(
        val url: String,
        val label: String,
        val language: String,
        val referer: String? = null,
    )

    override fun episodeAvailability(media: Media): EpisodeAvailability {
        val entry = entry(media)
        if (entry.episodes.isEmpty()) return EpisodeAvailability(emptySet(), emptySet())
        // resolveEntry already checked the first episode's playback metadata. Reusing it avoids
        // making the same KAA API request a second time just to publish catalog availability.
        val hasJapanese = entry.audioTracks.any { it.isJapaneseLanguage() }
        val hasSpanishAudio = entry.audioTracks.any { it.isSpanishLanguage() }
        val hasSpanishSubtitles = entry.subtitleLanguages.any { it.isSpanishLanguage() }
        val numbers = entry.episodes.keys
        return EpisodeAvailability(
            sub = if (hasJapanese && hasSpanishSubtitles) numbers else emptySet(),
            dub = if (hasSpanishAudio) numbers else emptySet(),
        )
    }

    override fun sources(media: Media, audio: String, episode: Int): SourcesResult {
        val dub = audio.equals("dub", ignoreCase = true)
        val mode = if (dub) "dub" else "sub"
        val entry = catalogIndex.getIfFresh(providerId, media.id, CATALOG_SCHEMA_VERSION, Entry.serializer())
            ?.takeIf { episode in it.episodes }
        val source = if (entry != null) playback(media, entry, episode, audio = mode)
            else checkNotNull(resolveEntry(media, episode, mode).requestedPlayback)
        require(source.audioTracks.any { if (dub) it.isSpanishLanguage() else it.isJapaneseLanguage() }) {
            "CineAnime episode $episode has no ${if (dub) "Spanish" else "Japanese"} audio track"
        }
        if (!dub) {
            require(source.subtitles.any { it.language.isSpanishLanguage() } || source.hasSpanishSubtitleTrack) {
                "CineAnime episode $episode has no Spanish subtitles"
            }
        }

        val episodeUrl = source.episodeUrl
        val wantedAudio = if (dub) "Spanish" else "Japanese"
        val matchingStreams = source.streams.filter { stream ->
            val languages = source.streamAudioTracks[stream.url].orEmpty()
            when {
                languages.isNotEmpty() -> languages.any { if (dub) it.isSpanishLanguage() else it.isJapaneseLanguage() }
                stream.audio != null -> stream.audio!!.let { if (dub) it.isSpanishLanguage() else it.isJapaneseLanguage() }
                else -> false
            }
        }
        require(matchingStreams.isNotEmpty()) {
            "CineAnime episode $episode has no HLS variant for $wantedAudio audio"
        }
        val streams = matchingStreams.mapIndexed { index, stream ->
            stream.copy(
                audio = wantedAudio,
                // MegaPlay's CDN requires its own origin as referrer. KAA streams already carry
                // CineAnime's watch URL here, so only fill a missing value.
                referer = stream.referer ?: episodeUrl,
                isActive = index == 0,
                headers = stream.headers,
            )
        }
        val subtitles = source.subtitles.map { subtitle ->
            SubtitleItem(
                url = subtitle.url,
                label = subtitle.label,
                language = subtitle.language.toMedia3Language(),
                mimeType = "text/vtt",
                referer = subtitle.referer ?: episodeUrl,
            )
        }.distinctBy(SubtitleItem::url)
        return SourcesResult(streams, subtitles, null, null)
    }

    private fun entry(media: Media): Entry = catalogIndex.getOrResolve(
            providerId = providerId,
            anilistId = media.id,
            // Episode route/index pairs changed shape; expire entries cached without those pairs.
            schemaVersion = CATALOG_SCHEMA_VERSION,
            serializer = Entry.serializer(),
            resolve = { resolveEntry(media).entry },
        )

    private data class CatalogMatch(val entry: Entry, val requestedPlayback: PlaybackSource?)

    private fun resolveEntry(media: Media, requestedEpisode: Int? = null, audio: String = "sub"): CatalogMatch {
        // CineAnime indexes its directory by English names (e.g. Attack on Titan), so search that
        // name first even though AniZen displays romaji titles elsewhere.
        val titles = (listOfNotNull(
            media.title.english,
            media.title.userPreferred,
            media.title.romaji,
            media.title.native,
        ) + NativeProviderParsers.providerTitleAliases(media.id))
            .map(String::trim)
            .filter(String::isNotBlank)
            .distinct()
        // Keep season-specific spellings ahead of the broad base-title search. Otherwise a search
        // for a sequel can spend its small query budget on duplicate/base aliases before trying
        // AniList's alternate forms such as "2nd Season" and "Season 2".
        val queries = NativeProviderParsers.providerTitleQueries(titles)
            .sortedByDescending { NativeProviderParsers.seasonNumber(it) != null }
            .take(MAX_SEARCH_QUERIES)
        val expectedYear = media.startDate?.year ?: media.seasonYear
        val isMovie = media.format.equals("MOVIE", ignoreCase = true)
        val expectedSeason = NativeProviderParsers.seasonHint(titles) ?: 1
        val deadline = ProviderDeadline(LOOKUP_BUDGET_MS)
        val checked = mutableSetOf<String>()
        var inspected = 0
        val knownSlug = NativeProviderParsers.providerKnownSlug(providerId, media.id)
        val knownHits = knownSlug?.let { slug ->
            val kinds = if (isMovie) listOf("movie", "anime") else listOf("anime")
            kinds.map { kind ->
                CineAnimeParser.Hit(
                    titles.firstOrNull() ?: slug.replace('-', ' '),
                    slug,
                    "$BASE/$kind/$slug",
                    kind = kind,
                )
            }
        }.orEmpty()

        for ((queryIndex, query) in queries.withIndex()) {
            if (deadline.expired()) break
            // A verified route is more reliable than search indexing and lets this title resolve
            // even if the site's search endpoint omits it or responds with a transient error.
            val hitRows = if (queryIndex == 0 && knownHits.isNotEmpty()) {
                knownHits
            } else {
                runCatchingProviderLookup {
                    CineAnimeParser.search(get(searchUrl(query), BASE, deadline))
                }.getOrDefault(emptyList())
            }
            // Directory search can omit a film, and CineAnime hosts movies under both /movie/
            // and /anime/ slugs. Probe both generic routes; the fetched ficha and title score
            // still have to confirm each candidate.
            val guessedMovieHits = if (isMovie && queryIndex == 0 && knownHits.isEmpty()) {
                titles.flatMap { title ->
                    val slug = title.toCineAnimeSlug().takeIf(String::isNotBlank) ?: return@flatMap emptyList()
                    listOf("movie", "anime").map { kind ->
                        CineAnimeParser.Hit(title, slug, "$BASE/$kind/$slug", kind = kind)
                    }
                }.distinctBy(CineAnimeParser.Hit::url).take(MAX_CANDIDATES)
            } else emptyList()
            logProviderCatalogStage(
                providerId, media.id, "search", if (hitRows.isEmpty()) "no_results" else "results",
                mapOf("queryIndex" to queryIndex, "hitCount" to hitRows.size, "usedKnownRoute" to (queryIndex == 0 && knownHits.isNotEmpty())),
            )
            val hits = (hitRows + guessedMovieHits).distinctBy(CineAnimeParser.Hit::url)
                .map { hit -> hit to titleScore(titles, hit.title) }
                .filter { it.second >= SEARCH_FLOOR }
                .sortedWith(
                    compareBy<Pair<CineAnimeParser.Hit, Double>>(
                        { (hit, _) ->
                            if (!isMovie || expectedYear == null) 0
                            else hit.year?.let { year ->
                                if (year == expectedYear) 0 else 1 + kotlin.math.abs(year - expectedYear)
                            } ?: Int.MAX_VALUE
                        },
                        { (_, score) -> -score },
                    ),
                )
                .take(MAX_CANDIDATES)

            for ((hit, score) in hits) {
                if (deadline.expired() || inspected >= MAX_DETAIL_CHECKS) break
                if (!checked.add(hit.url)) continue
                inspected++
                val detail = runCatchingProviderLookup {
                    CineAnimeParser.detail(get(hit.url, BASE, deadline), hit.slug, isMovie)
                }.getOrNull()
                logProviderCatalogStage(
                    providerId, media.id, "ficha", if (detail == null) "unavailable" else "loaded",
                    mapOf(
                        "routeKind" to hit.kind,
                        "searchYear" to hit.year,
                        "detailYear" to detail?.year,
                        "detailFormat" to detail?.format,
                    ),
                )
                if (detail == null) continue
                if (detail.episodes.isEmpty()) {
                    logProviderCatalogStage(providerId, media.id, "episode_list", "empty")
                    continue
                }
                if (!isMovie && detail.season != expectedSeason) {
                    logProviderCatalogStage(
                        providerId, media.id, "season_match", "rejected",
                        mapOf("expectedSeason" to expectedSeason, "actualSeason" to detail.season),
                    )
                    continue
                }
                if (detail.format != null &&
                    ((isMovie && detail.format != "MOVIE") || (!isMovie && detail.format == "MOVIE"))
                ) {
                    logProviderCatalogStage(
                        providerId, media.id, "format_match", "rejected",
                        mapOf("expectedFormat" to if (isMovie) "MOVIE" else media.format, "actualFormat" to detail.format),
                    )
                    continue
                }
                val slugTitle = hit.slug.replace('-', ' ')
                val confirmedTitleScore = maxOf(
                    score,
                    titleScore(titles, detail.title),
                    titleScore(titles, slugTitle),
                )
                val descriptionScore = NativeProviderParsers.descriptionOverlap(media.description, detail.description)
                val acceptedTitleScore = if (isMovie && descriptionScore >= MOVIE_DESCRIPTION_FLOOR) {
                    maxOf(confirmedTitleScore, TITLE_FLOOR)
                } else {
                    confirmedTitleScore
                }
                val minimumTitleScore = if (isMovie) MOVIE_TITLE_FLOOR else TITLE_FLOOR
                if (acceptedTitleScore < minimumTitleScore) {
                    logProviderCatalogStage(providerId, media.id, "title_match", "rejected", mapOf("reason" to "low_title_score"))
                    continue
                }

                val episodes = if (!isMovie && requestedEpisode != null && requestedEpisode !in detail.episodes) {
                    detail.episodes + (requestedEpisode to Episode(
                        requestedEpisode, "$BASE/watch/series/${hit.slug}/$requestedEpisode",
                    ))
                } else detail.episodes
                val candidate = Entry(detail.title, hit.slug, episodes)
                val orderedEpisodes = candidate.episodes.values.sortedBy(Episode::number)
                if (orderedEpisodes.isEmpty()) continue
                // A single broken or differently-tracked first episode must not hide an entire
                // long series. Probe a few positions across the catalogue, including two-thirds
                // (where late episodes such as Shippuuden 344 sit), and share the bounded calls.
                val sampleIndexes = if (requestedEpisode != null) {
                    val index = orderedEpisodes.indexOfFirst { it.number == requestedEpisode }
                    if (index < 0) continue
                    listOf(index)
                } else listOf(
                    0,
                    orderedEpisodes.lastIndex / 3,
                    (orderedEpisodes.lastIndex * 2) / 3,
                    orderedEpisodes.lastIndex,
                ).distinct()
                val sampleResults = runBlocking(Dispatchers.IO) {
                    coroutineScope {
                        sampleIndexes.map { index ->
                            val episode = orderedEpisodes[index]
                            async(Dispatchers.IO) {
                                episode.number to runCatchingProviderLookup {
                                    playback(media, candidate, episode.number, deadline, audio, allowEitherLanguage = requestedEpisode == null)
                                }
                            }
                        }.awaitAll()
                    }
                }
                val sampleSources = sampleResults.mapNotNull { (_, result) -> result.getOrNull() }
                if (sampleSources.isEmpty()) {
                    logProviderCatalogStage(
                        providerId,
                        media.id,
                        "episode_list",
                        "playback_check_unavailable",
                        mapOf(
                            "failedSamples" to sampleResults.size,
                            "failureReasons" to sampleResults.mapNotNull { (_, result) ->
                                result.exceptionOrNull()?.let { safeCatalogFailureReason(it.message) }
                            }.distinct().take(3),
                        ),
                    )
                    continue
                }
                val spanishAudio = sampleSources.any { source ->
                    source.audioTracks.any { it.isSpanishLanguage() }
                }
                val spanishSubtitles = sampleSources.any { source ->
                    source.audioTracks.any { it.isJapaneseLanguage() } &&
                        (source.subtitles.any { it.language.isSpanishLanguage() } || source.hasSpanishSubtitleTrack)
                }
                val matchesAudio = when {
                    requestedEpisode == null -> spanishAudio || spanishSubtitles
                    audio == "dub" -> spanishAudio
                    else -> spanishSubtitles
                }
                if (!matchesAudio) {
                    logProviderCatalogStage(providerId, media.id, "episode_list", "no_spanish_track")
                    continue
                }
                val sampledAudioTracks = sampleSources.flatMapTo(linkedSetOf(), PlaybackSource::audioTracks)
                val sampledSubtitleLanguages = sampleSources.flatMap(PlaybackSource::subtitles)
                    .mapTo(linkedSetOf()) { it.language.lowercase() }
                if (sampleSources.any(PlaybackSource::hasSpanishSubtitleTrack)) {
                    sampledSubtitleLanguages += "es"
                }
                logProviderCatalogStage(
                    providerId, media.id, "episode_list", "parsed",
                    mapOf(
                        "episodeCount" to detail.episodes.size,
                        "playbackSamples" to sampleSources.size,
                        "routeKind" to hit.kind,
                        "sourceYear" to detail.year,
                        "sourceFormat" to detail.format,
                        "expectedYear" to expectedYear,
                    ),
                )
                return CatalogMatch(
                    candidate.copy(audioTracks = sampledAudioTracks, subtitleLanguages = sampledSubtitleLanguages),
                    sampleSources.singleOrNull().takeIf { requestedEpisode != null },
                )
            }
        }
        error("CineAnime has no confirmed matching title with playable Spanish audio or subtitles")
    }

    private fun titleScore(titles: List<String>, candidate: String): Double =
        titles.maxOfOrNull { title ->
            maxOf(
                NativeProviderParsers.titleSelectionScore(title, candidate),
                NativeProviderParsers.titleSelectionScore(
                    NativeProviderParsers.baseSeriesTitle(title),
                    NativeProviderParsers.baseSeriesTitle(candidate),
                ),
            )
        } ?: 0.0

    private fun String.toCineAnimeSlug(): String = NativeProviderParsers.foldDiacritics(this)
        .lowercase()
        .replace(Regex("[^a-z0-9]+"), "-")
        .trim('-')

    private fun searchUrl(query: String): String = "$BASE/search".toHttpUrl().newBuilder()
        .addQueryParameter("q", query)
        .build()
        .toString()

    private fun playback(
        media: Media,
        entry: Entry,
        episode: Int,
        deadline: ProviderDeadline? = null,
        audio: String = "sub",
        allowEitherLanguage: Boolean = false,
    ): PlaybackSource {
        val watchRoutes = entry.episodes.getValue(episode).watchRoutes(entry.slug)
        val preferredEpisodeUrl = watchRoutes.first().url
        // The MegaPlay media id is CineAnime-specific and is not AniList's media id. Read the
        // actual server embed URLs from this episode's watch page, then resolve its two mirrors.
        // Movie fichas sometimes publish a stale/empty route beside the working route. Probe every
        // canonical route and its listed fallback instead of stopping at the first page that merely
        // contains an embed; that embed can be dead while the alternate route serves the film.
        val megaResults = mutableListOf<SourcesResult>()
        var resolvedMegaEpisodeUrl: String? = null
        for (watchRoute in watchRoutes) {
            val route = watchRoute.url
            val embeds = runCatchingProviderLookup {
                CineAnimeParser.megaPlayEmbeds(get(route, route, deadline), audio = audio)
            }.getOrNull().orEmpty()
            val routeResults = resolveMegaMirrors(embeds, route)
            megaResults += routeResults
            if (routeResults.any { result -> result.streams.any(StreamItem::isHls) }) {
                resolvedMegaEpisodeUrl = route
                break
            }
        }
        megaPlaybackSource(megaResults, resolvedMegaEpisodeUrl ?: preferredEpisodeUrl, audio)?.let { return it }

        // CineAnime exposes direct HLS variants under changing server labels (including
        // "Japonés · Subs ES · AV1"). Do not key playback on a fixed provider name such as KAA:
        // recognize the actual HLS URL/MIME and use the variant's language metadata instead.
        var payload: JsonObject? = null
        var lastRouteFailure: Throwable? = null
        var resolvedEpisodeUrl: String? = null
        for (watchRoute in watchRoutes) {
            val episodeUrl = watchRoute.url
            try {
                val endpoint = "$BASE/api/playback/resolve".toHttpUrl().newBuilder()
                    .addQueryParameter("slug", watchRoute.playbackSlug)
                    .addQueryParameter("episode", watchRoute.playbackNumber.toString())
                    .build()
                    .toString()
                val routePayload = json.parseToJsonElement(get(endpoint, episodeUrl, deadline)).jsonObject
                val routeSources = routePayload["sources"] as? JsonArray
                val hlsSources = routeSources.orEmpty().mapNotNull { it as? JsonObject }
                    .filter(::isHlsSource)
                val hasMatchingHls = hlsSources.mapNotNull { parseDirectHlsSource(it, episodeUrl) }
                    .any { matchesHlsLanguage(it, audio, allowEitherLanguage) }
                if (!hasMatchingHls) {
                    val embedUrls = routeSources.orEmpty().mapNotNull { (it as? JsonObject)?.string("url") }
                        .filter { it.toHttpUrlOrNull()?.pathSegments?.lastOrNull().equals(audio, ignoreCase = true) }
                    val mirrors = CineAnimeParser.megaPlayEmbeds(embedUrls.joinToString("\n"), audio)
                    val results = resolveMegaMirrors(mirrors, episodeUrl)
                    megaPlaybackSource(results, episodeUrl, audio)?.let { return it }
                    val labels = routeSources.orEmpty().mapNotNull { it as? JsonObject }
                        .mapNotNull(::sourceLabel).distinct().take(3)
                    lastRouteFailure = IllegalStateException(
                        if (labels.isEmpty()) "CineAnime route has no HTTP HLS source"
                        else "CineAnime route has no verified $audio HLS; server variants=${labels.joinToString()}",
                    )
                    continue
                }
                payload = routePayload
                resolvedEpisodeUrl = episodeUrl
                break
            } catch (failure: Exception) {
                failure.rethrowIfCancellation()
                lastRouteFailure = failure
            }
        }
        val episodeUrl = resolvedEpisodeUrl
            ?: throw (lastRouteFailure ?: IllegalStateException("CineAnime has no watch route for episode $episode"))
        val playbackPayload = payload ?: error("CineAnime returned no playback payload")
        val sources = playbackPayload["sources"] as? JsonArray ?: error("CineAnime returned no playback sources")
        val variants = sources.mapNotNull { it as? JsonObject }.filter(::isHlsSource)
        require(variants.isNotEmpty()) { "CineAnime episode $episode has no HTTP HLS source" }
        val parsedVariants = variants.mapNotNull { source -> parseDirectHlsSource(source, episodeUrl) }
            .filter { matchesHlsLanguage(it, audio, allowEitherLanguage) }
        require(parsedVariants.isNotEmpty()) { "CineAnime HLS variants have invalid stream URLs" }
        val audioTracks = parsedVariants.flatMapTo(linkedSetOf()) { it.audioTracks }
        val subtitles = parsedVariants.flatMap { it.subtitles }.distinctBy(PlaybackSubtitle::url)
        val hasSpanishSubtitleTrack = parsedVariants.any(ParsedHlsSource::hasSpanishSubtitleTrack)
        return PlaybackSource(
            streams = parsedVariants.mapIndexed { index, variant -> variant.stream.copy(isActive = index == 0) },
            audioTracks = audioTracks,
            subtitles = subtitles,
            episodeUrl = episodeUrl,
            streamAudioTracks = parsedVariants.associate { it.stream.url to it.audioTracks },
            hasSpanishSubtitleTrack = hasSpanishSubtitleTrack,
        )
    }

    private fun resolveMegaMirrors(embeds: List<String>, episodeUrl: String): List<SourcesResult> {
        if (embeds.isEmpty()) return emptyList()
        return runBlocking(Dispatchers.IO) {
            embeds.map { embed ->
                async { runCatchingProviderLookup { resolveMegaPlay(embed, episodeUrl) }.getOrNull() }
            }.awaitAll().filterNotNull()
        }
    }

    private fun megaPlaybackSource(results: List<SourcesResult>, episodeUrl: String, audio: String): PlaybackSource? {
        val streams = results.flatMap(SourcesResult::streams).filter(StreamItem::isHls)
        if (streams.isEmpty()) return null
        val subtitles = results.flatMap(SourcesResult::subtitles).mapNotNull { subtitle ->
            val url = subtitle.url.takeIf(String::isNotBlank) ?: return@mapNotNull null
            val uri = runCatching { URI(url) }.getOrNull() ?: return@mapNotNull null
            if (uri.scheme !in setOf("http", "https")) return@mapNotNull null
            PlaybackSubtitle(url, subtitle.label, subtitle.language, subtitle.referer)
        }
        if (subtitles.none { it.language.isSpanishLanguage() }) return null
        val language = setOf(if (audio.equals("dub", true)) "es" else "ja")
        return PlaybackSource(
            streams, language, subtitles, episodeUrl,
            streamAudioTracks = streams.associate { it.url to language },
            hasSpanishSubtitleTrack = true,
        )
    }

    private data class ParsedHlsSource(
        val stream: StreamItem,
        val audioTracks: Set<String>,
        val subtitles: List<PlaybackSubtitle>,
        val hasSpanishSubtitleTrack: Boolean,
    )

    private fun matchesHlsLanguage(source: ParsedHlsSource, audio: String, allowEitherLanguage: Boolean): Boolean {
        val spanishAudio = source.audioTracks.any { it.isSpanishLanguage() }
        val spanishSubtitles = source.audioTracks.any { it.isJapaneseLanguage() } && source.hasSpanishSubtitleTrack
        return (audio == "dub" || allowEitherLanguage) && spanishAudio ||
            (audio != "dub" || allowEitherLanguage) && spanishSubtitles
    }

    private fun isHlsSource(source: JsonObject): Boolean {
        val url = source.string("url")?.takeIf(String::isNotBlank)
            ?.let { NativeProviderParsers.absoluteUrl(BASE, it) } ?: return false
        val uri = runCatching { URI(url) }.getOrNull() ?: return false
        if (uri.scheme !in setOf("https", "http") || uri.host.isNullOrBlank()) return false
        val mime = source.string("mime_type").orEmpty()
        val kind = source.string("kind").orEmpty()
        return mime.contains("mpegurl", ignoreCase = true) ||
            kind.contains("hls", ignoreCase = true) ||
            uri.path.orEmpty().substringBefore('?').endsWith(".m3u8", ignoreCase = true)
    }

    private fun parseDirectHlsSource(source: JsonObject, episodeUrl: String): ParsedHlsSource? {
        val rawUrl = source.string("url") ?: return null
        val url = runCatching { NativeProviderParsers.absoluteUrl(BASE, rawUrl) }.getOrNull() ?: return null
        val uri = runCatching { URI(url) }.getOrNull() ?: return null
        if (uri.scheme !in setOf("https", "http") || uri.host.isNullOrBlank()) return null
        val label = sourceLabel(source).orEmpty()
        val audioTracks = (source["audio_tracks"] as? JsonArray).orEmpty().mapNotNull { value ->
            val obj = value as? JsonObject
            obj?.string("language") ?: obj?.string("label") ?: (value as? JsonPrimitive)?.contentOrNull
        }.map { it.lowercase() }.toMutableSet()
        val subtitleValues = (source["subtitles"] as? JsonArray).orEmpty()
        val subtitles = subtitleValues.mapNotNull { value ->
            val obj = value as? JsonObject ?: return@mapNotNull null
            val language = (obj.string("language") ?: obj.string("label")).orEmpty().lowercase()
            val subtitleUrl = obj.string("url") ?: return@mapNotNull null
            val absoluteUrl = runCatching { NativeProviderParsers.absoluteUrl(BASE, subtitleUrl) }.getOrNull()
                ?: return@mapNotNull null
            val subtitleUri = runCatching { URI(absoluteUrl) }.getOrNull() ?: return@mapNotNull null
            if (subtitleUri.scheme !in setOf("https", "http") || subtitleUri.host.isNullOrBlank()) return@mapNotNull null
            PlaybackSubtitle(absoluteUrl, obj.string("label") ?: language, language, episodeUrl)
        }
        val metadata = sourceMetadataText(source)
        val provider = source.string("provider")
        val declaredAudio = source.string("audio_language").orEmpty()
        if (declaredAudio.isJapaneseLanguage() || declaredAudio.isSpanishLanguage()) audioTracks += declaredAudio
        // CineAnime labels these Japanese direct streams "Subs ES" because the captions
        // are burned into the picture and do not appear among the selectable tracks.
        val spanishBurnedIn = (provider.equals("jk", true) || provider.equals("av1", true)) &&
            source.string("kind").equals("direct", true) && declaredAudio.equals("ja", true)
        val hasSpanishSubtitles = subtitles.any { it.language.isSpanishLanguage() } ||
            metadata.hasSpanishSubtitleMarker() || spanishBurnedIn
        if (audioTracks.isEmpty() && metadata.containsJapaneseMarker()) audioTracks += "ja"
        if (audioTracks.isEmpty() && metadata.containsSpanishAudioMarker()) audioTracks += "es"
        val serverName = provider?.takeIf(String::isNotBlank)
        val stream = StreamItem(
            url = url,
            type = "hls",
            quality = if (spanishBurnedIn) "Japonés · Subs ES" else label.ifBlank { serverName ?: "HLS" },
            audio = when {
                audioTracks.any { it.isJapaneseLanguage() } -> "Japanese"
                audioTracks.any { it.isSpanishLanguage() } -> "Spanish"
                else -> null
            },
            referer = episodeUrl,
            isActive = false,
            width = null,
            height = null,
            headers = mapOf("Origin" to BASE, "Referer" to episodeUrl),
        )
        return ParsedHlsSource(stream, audioTracks, subtitles, hasSpanishSubtitles)
    }

    private fun sourceLabel(source: JsonObject): String? = listOf(
        "label", "name", "title", "provider", "server", "server_name", "display_name", "source_name",
    )
        .mapNotNull { key -> source.string(key) }
        .firstOrNull { it.isNotBlank() }

    private fun sourceMetadataText(source: JsonObject): String = buildList {
        listOf(
            "label", "name", "title", "provider", "server", "server_name", "display_name", "source_name",
            "audio", "language", "audio_language", "subtitle_language", "subtitle",
        ).forEach { key ->
            source.string(key)?.let(::add)
        }
        listOf("subtitle_languages", "audio_languages", "subtitle_tracks", "tracks")
            .forEach { key -> source[key]?.let { value -> add(value.toString()) } }
        (source["audio_tracks"] as? JsonArray).orEmpty().forEach { value ->
            val obj = value as? JsonObject
            (obj?.string("language") ?: obj?.string("label") ?: (value as? JsonPrimitive)?.contentOrNull)?.let(::add)
        }
        (source["subtitles"] as? JsonArray).orEmpty().forEach { value ->
            val obj = value as? JsonObject
            (obj?.string("language") ?: obj?.string("label") ?: (value as? JsonPrimitive)?.contentOrNull)?.let(::add)
        }
    }.joinToString(" ").lowercase()

    private fun String.hasSpanishSubtitleMarker(): Boolean =
        Regex("(?:subs?|subtitles?|subt[ií]tulos?)\\s*(?:es|espa[nñ]ol|spanish|latino)", RegexOption.IGNORE_CASE).containsMatchIn(this) ||
            Regex("(?:es|espa[nñ]ol|spanish|latino)\\s*(?:subs?|subtitles?|subt[ií]tulos?)", RegexOption.IGNORE_CASE).containsMatchIn(this)

    private fun String.containsJapaneseMarker(): Boolean =
        contains("japanese") || contains("japon") || Regex("\\bja\\b").containsMatchIn(this)

    private fun String.containsSpanishAudioMarker(): Boolean =
        (contains("spanish") || contains("español") || contains("latino") || Regex("\\bes\\b").containsMatchIn(this)) &&
            !hasSpanishSubtitleMarker()

    private fun get(url: String, referer: String, deadline: ProviderDeadline? = null): String {
        if (deadline?.expired() == true) error("CineAnime catalog lookup timed out")
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .header("Referer", referer)
            .header("Origin", BASE)
            .header("Accept", "application/json,text/html,application/xhtml+xml,*/*")
            .header("Accept-Language", "en-US,en;q=0.9,es;q=0.8")
            .build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) error("CineAnime HTTP ${response.code} for ${response.request.url.encodedPath}")
            return response.body?.string().orEmpty()
        }
    }

    private fun String.isSpanishLanguage(): Boolean {
        val value = lowercase().replace('_', '-')
        return value in SPANISH_CODES || value.startsWith("es-") || value.startsWith("spa-") ||
            value.startsWith("spanish") || value.startsWith("español") || value.startsWith("espanol")
    }

    private fun String.isJapaneseLanguage(): Boolean {
        val value = lowercase().replace('_', '-')
        return value in JAPANESE_CODES || value.startsWith("ja-") || value.startsWith("jpn-") ||
            value.startsWith("japanese")
    }

    private fun String.toMedia3Language(): String {
        val value = lowercase().replace('_', '-')
        return when {
            isSpanishLanguage() -> "spa"
            isJapaneseLanguage() -> "jpn"
            else -> when (value) {
                "en", "eng", "english" -> "eng"
                "ar", "ara" -> "ara"
                "de", "ger", "deu" -> "deu"
                "fr", "fre", "fra" -> "fra"
                "it", "ita" -> "ita"
                "ru", "rus" -> "rus"
                else -> value
            }
        }
    }

    private fun JsonObject.string(name: String): String? = (get(name) as? JsonPrimitive)?.contentOrNull
    private companion object {
        const val BASE = "https://cineanime.net"
        const val HOST = "cineanime.net"
        const val SEARCH_FLOOR = 0.45
        const val TITLE_FLOOR = 0.70
        const val MOVIE_TITLE_FLOOR = 0.56
        const val MOVIE_DESCRIPTION_FLOOR = 0.30
        const val MAX_SEARCH_QUERIES = 4
        const val MAX_CANDIDATES = 6
        const val MAX_DETAIL_CHECKS = 6
        const val CATALOG_SCHEMA_VERSION = 4
        const val LOOKUP_BUDGET_MS = 17_500L
        val JAPANESE_CODES = setOf("ja", "jpn", "japanese")
        val SPANISH_CODES = setOf("es", "spa", "spanish", "español", "espanol")
        val USER_AGENT = CloudflareClearanceStore.browserUserAgent()
            ?: "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"
        val json = Json { ignoreUnknownKeys = true; isLenient = true }
    }
}

/** Parsers for CineAnime's server-rendered directory and English-language anime fichas. */
internal object CineAnimeParser {
    data class Hit(
        val title: String,
        val slug: String,
        val url: String,
        val kind: String? = null,
        val year: Int? = null,
    )
    data class Detail(
        val title: String,
        val year: Int?,
        val season: Int,
        val episodes: Map<Int, CineAnimeProvider.Episode>,
        val description: String?,
        val format: String? = null,
    )

    private val anchor = Regex("""<a\b([^>]*href\s*=\s*(["'])(.*?)\2[^>]*)>([\s\S]*?)</a>""", RegexOption.IGNORE_CASE)
    private val titlePath = Regex("""^/(anime|movie)/([a-z0-9-]+)/?$""", RegexOption.IGNORE_CASE)
    private val episodePath = Regex("""^/watch/(series|movie)/([a-z0-9-]+)(?:/([0-9]+))?/?$""", RegexOption.IGNORE_CASE)
    private val episodeLabelNumber = Regex(
        """(?:episode|episodio|cap[ií]tulo)\s*#?\s*0*(\d{1,4})\b""",
        RegexOption.IGNORE_CASE,
    )
    private val titleHeading = Regex("""<h1\b[^>]*>([\s\S]*?)</h1>""", RegexOption.IGNORE_CASE)
    private val metaTag = Regex("""<meta\b[^>]*>""", RegexOption.IGNORE_CASE)
    private val publishedYear = Regex("\\\"(?:datePublished|dateCreated|startDate)\\\"\\s*:\\s*\\\"(\\d{4})")
    private val searchYear = Regex("""\b((?:19|20)\d{2})\b""")
    private val trailingRating = Regex("""[·•|]\s*\d+(?:\.\d+)?\s*$""")
    private val fichaYear = Regex(
        """(?:\bAÑO\b\s*:?\s*|\bYEAR\b\s*:?\s*|\bPEL[IÍ]CULA\b\s*[·•]\s*)((?:19|20)\d{2})""",
        RegexOption.IGNORE_CASE,
    )
    private val movieType = Regex(
        """\b(?:TIPO\s*:?\s*(?:PEL[IÍ]CULA|MOVIE)|THEATRICAL[_ ]ORIGINAL|PEL[IÍ]CULA\s*[·•]\s*(?:19|20)\d{2})\b""",
        RegexOption.IGNORE_CASE,
    )
    private val seriesType = Regex(
        """\bTIPO\s*:?\s*(?:SERIE|SERIES|TV)\b""",
        RegexOption.IGNORE_CASE,
    )

    fun search(html: String): List<Hit> {
        val results = linkedMapOf<String, Hit>()
        anchor.findAll(html).forEach { match ->
            val href = NativeProviderParsers.decodeEntities(match.groupValues[3])
            val absolute = NativeProviderParsers.absoluteUrl(BASE, href)
            val uri = runCatching { URI(absolute) }.getOrNull() ?: return@forEach
            if (uri.host?.equals(HOST, true) != true) return@forEach
            val route = titlePath.matchEntire(uri.path.orEmpty()) ?: return@forEach
            val kind = route.groupValues[1].lowercase()
            val slug = route.groupValues[2]
            val rawTitle = NativeProviderParsers.stripTags(match.groupValues[4])
                .replace(Regex("\\s+"), " ")
                .trim()
            val year = searchYear.find(rawTitle)?.groupValues?.get(1)?.toIntOrNull()
            val title = trailingRating.replace(searchYear.replace(rawTitle, " "), " ")
                .replace(Regex("\\s+"), " ")
                .trim()
                .ifBlank { slug.replace('-', ' ') }
            val key = "$kind/$slug"
            results.putIfAbsent(
                key,
                Hit(title, slug, absolute.substringBefore('?').substringBefore('#'), kind, year),
            )
        }
        return results.values.toList()
    }

    fun detail(html: String, slug: String, isMovie: Boolean = false): Detail {
        val title = titleHeading.find(html)?.groupValues?.get(1)?.let(NativeProviderParsers::stripTags)
            ?.replace(Regex("\\s+"), " ")?.trim()
            ?.takeIf(String::isNotBlank)
            ?: slug.replace('-', ' ')
        val visibleText = NativeProviderParsers.decodeEntities(NativeProviderParsers.stripTags(html))
            .replace(Regex("\\s+"), " ")
        val year = publishedYear.find(html)?.groupValues?.get(1)?.toIntOrNull()
            ?: fichaYear.find(visibleText)?.groupValues?.get(1)?.toIntOrNull()
        val format = when {
            movieType.containsMatchIn(visibleText) -> "MOVIE"
            seriesType.containsMatchIn(visibleText) -> "TV"
            else -> null
        }
        // Some fichas shorten the visible heading while the canonical slug still carries the
        // season marker (e.g. black-clover-2nd-season). Use both before treating it as season 1.
        val season = NativeProviderParsers.seasonNumber(title)
            ?: NativeProviderParsers.seasonNumber(slug.replace('-', ' '))
            ?: 1
        val description = metaTag.findAll(html).firstNotNullOfOrNull { match ->
            val tag = match.value
            val name = NativeProviderParsers.attr(tag, "name")
            val property = NativeProviderParsers.attr(tag, "property")
            if (name.equals("description", true) || property.equals("og:description", true)) {
                NativeProviderParsers.attr(tag, "content").takeIf(String::isNotBlank)
            } else null
        }
        val episodes = linkedMapOf<Int, CineAnimeProvider.Episode>()
        val movieEpisodes = mutableListOf<CineAnimeProvider.Episode>()
        anchor.findAll(html).forEach { match ->
            val absolute = NativeProviderParsers.absoluteUrl(BASE, NativeProviderParsers.decodeEntities(match.groupValues[3]))
            val uri = runCatching { URI(absolute) }.getOrNull() ?: return@forEach
            if (uri.host?.equals(HOST, true) != true) return@forEach
            val route = episodePath.matchEntire(uri.path.orEmpty()) ?: return@forEach
            val routeKind = route.groupValues[1]
            val episodeSlug = route.groupValues[2]
            // Movie pages may use an internal UUID path with no trailing episode number. Treat
            // that single route as the movie's playback item, while retaining the UUID as the API
            // slug; series still require an explicit episode number and the ficha's own slug.
            val routeNumber = route.groupValues[3].toIntOrNull()?.takeIf { it >= 0 }
                ?: if (isMovie && routeKind.equals("movie", true)) 1 else return@forEach
            if (!episodeSlug.equals(slug, true) &&
                !(isMovie && routeKind.equals("movie", true))
            ) return@forEach
            // Some fichas expose an internal watch index that differs from the displayed
            // episode number. Keep both: AniZen matches the visible number, while playback uses
            // the exact route/API index supplied by CineAnime.
            val startTag = match.value.substringBefore('>')
            val anchorText = NativeProviderParsers.stripTags(match.groupValues[4])
                .let(NativeProviderParsers::decodeEntities)
                .replace(Regex("\\s+"), " ")
                .trim()
            val displayedNumber = episodeLabelNumber.find(anchorText)?.groupValues?.get(1)?.toIntOrNull()
                ?: listOf("data-episode", "data-number", "aria-label", "title")
                    .firstNotNullOfOrNull { attribute ->
                        NativeProviderParsers.attr(startTag, attribute)?.let { value ->
                            episodeLabelNumber.find(value)?.groupValues?.get(1)?.toIntOrNull()
                                ?: value.toIntOrNull()
                        }
                    }
            val playable = CineAnimeProvider.Episode(
                number = if (isMovie) 1 else displayedNumber ?: routeNumber,
                url = "$BASE${uri.path}",
                playbackNumber = routeNumber,
                playbackSlug = episodeSlug,
            )
            if (isMovie) {
                movieEpisodes += playable
            } else if (routeNumber > 0) {
                episodes[playable.number] = playable
            }
        }
        if (isMovie) {
            // A film is one playable item in AniZen even when CineAnime labels its sole link
            // "Episodio 0". Prefer episode 1 when the site exposes both its CTA and the list row;
            // otherwise retain route 0 for the playback API and normalize the app key to 1.
            val movieEpisode = movieEpisodes.firstOrNull { it.playbackNumber == 1 }
                ?: movieEpisodes.firstOrNull { it.playbackNumber == 0 }
                ?: movieEpisodes.singleOrNull()
            if (movieEpisode != null) {
                val alternates = movieEpisodes
                    .filterNot { it.url == movieEpisode.url }
                    .distinctBy(CineAnimeProvider.Episode::url)
                episodes[1] = movieEpisode.copy(
                    fallbackUrls = (movieEpisode.fallbackUrls + alternates.map(CineAnimeProvider.Episode::url)).distinct(),
                    fallbackPlaybackNumbers = movieEpisode.fallbackPlaybackNumbers + alternates.map(CineAnimeProvider.Episode::playbackNumber),
                    playbackSlug = movieEpisode.playbackSlug,
                    fallbackPlaybackSlugs = movieEpisode.fallbackPlaybackSlugs + alternates.map(CineAnimeProvider.Episode::playbackSlug),
                )
            }
        }
        // Some movie fichas expose only a client-rendered "Ver ahora" action, so discover a
        // server-rendered route if present before falling back to CineAnime's canonical endpoints.
        if (isMovie && 1 !in episodes) {
            anchor.findAll(html).forEach { match ->
                val href = NativeProviderParsers.decodeEntities(match.groupValues[3])
                val absolute = NativeProviderParsers.absoluteUrl(BASE, href)
                val uri = runCatching { URI(absolute) }.getOrNull() ?: return@forEach
                if (uri.host?.equals(HOST, true) != true) return@forEach
                val route = episodePath.matchEntire(uri.path.orEmpty()) ?: return@forEach
                if (!route.groupValues[2].equals(slug, true)) return@forEach
                val routeNumber = route.groupValues[3].toIntOrNull() ?: 1
                episodes[1] = CineAnimeProvider.Episode(
                    number = 1,
                    url = "$BASE${uri.path}",
                    playbackNumber = routeNumber,
                    playbackSlug = route.groupValues[2],
                )
            }
            // Some movie fichas render their "Ver ahora" action in client-side code, so there is
            // no playable anchor in the server HTML. CineAnime also serves films through the
            // /watch/series route (including Jujutsu Kaisen 0); try that canonical route, then the
            // movie route, and let the playback API confirm which one is real.
            if (1 !in episodes) {
                episodes[1] = CineAnimeProvider.Episode(
                    number = 1,
                    url = "$BASE/watch/series/$slug/1",
                    fallbackUrls = listOf(
                        "$BASE/watch/series/$slug/0",
                        "$BASE/watch/movie/$slug/1",
                        "$BASE/watch/movie/$slug/0",
                    ),
                    fallbackPlaybackNumbers = listOf(0, 1, 0),
                    fallbackPlaybackSlugs = listOf(slug, slug, slug),
                )
            }
        }
        return Detail(title, year, season, episodes, description, format)
    }

    /** Read both Japanese multi-sub MegaPlay mirrors from the selected episode's page. */
    fun megaPlayEmbeds(html: String, audio: String): List<String> {
        val decoded = NativeProviderParsers.decodeEntities(html)
            .replace("\\/", "/")
            .replace("\\u0026", "&", ignoreCase = true)
            .replace("\\u003d", "=", ignoreCase = true)
        val embedPattern = Regex(
            """https?://(?:[a-z0-9-]+\.)*megaplay\.[a-z0-9.-]+/stream/ani/[a-z0-9_-]+/\d+/(?:sub|dub)(?:\?[^"'<>\s]*)?""",
            RegexOption.IGNORE_CASE,
        )
        val mirrors = linkedMapOf<String, String>()
        embedPattern.findAll(decoded).forEach { match ->
            val base = match.value.trimEnd(',', ';', ')', ']')
                .replace(Regex("\\\\[\"']"), "")
                .toHttpUrlOrNull() ?: return@forEach
            if (!base.host.contains("megaplay", ignoreCase = true)) return@forEach
            listOf("tcdn", "bcdn").forEach { server ->
                val url = base.newBuilder()
                    .setPathSegment(4, audio)
                    .setQueryParameter("s", server)
                    .setQueryParameter("k", "1")
                    .build()
                    .toString()
                mirrors.putIfAbsent(server, url)
            }
        }
        return listOfNotNull(mirrors["tcdn"], mirrors["bcdn"])
    }

    private const val BASE = "https://cineanime.net"
    private const val HOST = "cineanime.net"
}
