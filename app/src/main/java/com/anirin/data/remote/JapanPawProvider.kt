package com.anirin.data.remote

import android.net.Uri
import android.os.SystemClock
import com.anirin.data.cache.AppCache
import com.anirin.data.model.Media
import com.anirin.data.model.SourcesResult
import com.anirin.data.model.StreamItem
import com.anirin.diagnostics.DiagnosticsLog
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.encodeToString
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.FormBody
import org.json.JSONObject

/** JapanPaw's direct Matroska downloads, exposed as progressive streams with embedded tracks. */
internal class JapanPawProvider(
    httpClient: OkHttpClient,
    private val cache: AppCache,
    private val json: Json,
    private val catalogIndex: ProviderCatalogIndex,
) : NativeSpanishProvider {
    override val providerId: String = "japanpaw"

    @Serializable
    private data class Entry(
        val title: String,
        val latinAudio: Boolean,
        val latinSubtitles: Boolean,
        val episodes: Map<Int, List<JapanPawParser.Release>>,
    )

    private val client = httpClient.newBuilder()
        // This is a catalog participant. A slow JapanPaw response must not occupy a lookup lane
        // long enough to make unrelated providers miss Anivexa's shared catalog deadline.
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .callTimeout(9, TimeUnit.SECONDS)
        .build()
    private val indexScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val activeIndexScans = ConcurrentHashMap.newKeySet<String>()

    override fun episodeAvailability(media: Media): EpisodeAvailability {
        val entry = entry(media)
        val releases = entry.episodes
        return EpisodeAvailability(
            sub = if (entry.latinSubtitles) releases.filterValues { list -> list.any(JapanPawParser.Release::sub) }.keys else emptySet(),
            dub = if (entry.latinAudio) releases.filterValues { list -> list.any(JapanPawParser.Release::dub) }.keys else emptySet(),
        )
    }

    override fun sources(media: Media, audio: String, episode: Int): SourcesResult {
        val entry = entry(media)
        val dub = audio.equals("dub", ignoreCase = true)
        require(if (dub) entry.latinAudio else entry.latinSubtitles) {
            "JapanPaw has no confirmed ${if (dub) "Latin Spanish audio" else "Latin Spanish subtitles"} for ${entry.title}"
        }
        val releases = entry.episodes[episode].orEmpty().filter { if (dub) it.dub else it.sub }
        require(releases.isNotEmpty()) {
            "JapanPaw has no ${if (dub) "Latin dub" else "Spanish-subtitled"} file for episode $episode"
        }
        val ordered = releases.sortedWith(
            compareByDescending<JapanPawParser.Release> { it.height ?: 0 }
                .thenByDescending { it.qualityRank }
                // Prefer the current Paste-provided host when quality is otherwise equal; keep
                // VIP URLs in the candidate list as fallback sources.
                .thenBy { if (it.url.contains("craftervault.com", true)) 0 else 1 }
                .thenByDescending { it.dub }
                .thenBy { it.groupRank },
        )
        val streams = ordered.mapIndexed { index, release ->
            val referer = JapanPawParser.directoryReferer(release.url)
            StreamItem(
                url = release.url,
                type = "mkv",
                quality = release.quality,
                audio = if (dub) "Spanish" else "Japanese",
                referer = referer,
                isActive = index == 0,
                width = null,
                height = release.height,
                headers = JapanPawParser.playbackHeaders(referer),
                // Use the same OkHttp transport that honors this file host's browser request profile.
                avoidCronet = true,
            )
        }
        return SourcesResult(streams, emptyList(), null, null)
    }

    private fun entry(media: Media): Entry {
        return catalogIndex.getOrResolve(
            providerId = providerId,
            anilistId = media.id,
            // Paste local numbering and the filename-confirmed absolute episode mapping changed;
            // invalidate maps cached with the previous range conversion.
            schemaVersion = 36,
            serializer = Entry.serializer(),
            resolve = { resolveEntry(media) },
        )
    }

    private fun resolveEntry(media: Media): Entry {
        // JapanPaw's own catalog is indexed by the Japanese/Romaji title. Keep that form first
        // so the small search-query budget is spent on the spelling the site actually files.
        val titles = (listOfNotNull(media.title.romaji, media.title.native, media.title.userPreferred, media.title.english) +
            japanPawTitleAliases(media.id))
            .map(String::trim).filter(String::isNotBlank).distinct()
        // Start from JapanPaw's own catalog. Its ficha confirms the season and tracks, and its
        // Paste page exposes the episode links directly. The public VIP tree remains a fallback
        // for older fichas whose Paste page omits episodes.
        val lookupDeadline = ProviderDeadline(LOOKUP_BUDGET_MS)
        val deadline = lookupDeadline
        val expectedYear = media.startDate?.year ?: media.seasonYear
        val expectedSeason = NativeProviderParsers.seasonHint(titles)
        val visited = mutableSetOf<String>()
        var inspected = 0
        var selected: Entry? = null
        val knownSlug = NativeProviderParsers.providerKnownSlug(providerId, media.id)

        for ((queryIndex, query) in NativeProviderParsers.providerTitleQueries(titles)
            .take(MAX_SEARCH_QUERIES).withIndex()
        ) {
            if (deadline.expired()) break
            val knownHit = if (queryIndex == 0 && knownSlug != null) {
                listOf(JapanPawParser.Hit(titles.firstOrNull() ?: knownSlug, "$BASE/$knownSlug/"))
            } else emptyList()
            val hits = knownHit.ifEmpty {
                runCatchingProviderLookup {
                    JapanPawParser.search(get(searchUrl(query), "$BASE/", deadline))
                }.getOrDefault(emptyList())
            }
            logProviderCatalogStage(
                providerId, media.id, "search", if (hits.isEmpty()) "no_results" else "results",
                mapOf("queryIndex" to queryIndex, "hitCount" to hits.size, "usedKnownRoute" to knownHit.isNotEmpty()),
            )
            val candidates = hits.map { hit ->
                hit to (titles.maxOfOrNull { NativeProviderParsers.titleSelectionScore(it, hit.title) } ?: 0.0)
            }.filter { (_, score) -> score >= SEARCH_FLOOR }
                .sortedByDescending { it.second }
                .take(MAX_CANDIDATES)

            for ((hit, searchScore) in candidates) {
                if (deadline.expired() || inspected >= MAX_DETAIL_CHECKS) break
                if (!visited.add(hit.url)) continue
                inspected++
                val detail = runCatchingProviderLookup {
                    JapanPawParser.detail(get(hit.url, "$BASE/", deadline), hit.url)
                }.getOrNull()
                logProviderCatalogStage(
                    providerId, media.id, "ficha", if (detail == null) "unavailable" else "loaded",
                    mapOf("candidateIndex" to inspected),
                )
                if (detail == null) continue
                val titleScore = (listOf(detail.title) + detail.alternateTitles).maxOfOrNull {
                    titles.maxOfOrNull { requested -> NativeProviderParsers.titleSelectionScore(requested, it) } ?: 0.0
                } ?: 0.0
                val actualSeason = detail.season
                    ?: detail.alternateTitles.firstNotNullOfOrNull(NativeProviderParsers::seasonNumber)
                    ?: NativeProviderParsers.seasonNumber(detail.title)
                val explicitSeasonConflict = expectedSeason != null && actualSeason != null && actualSeason != expectedSeason
                if (explicitSeasonConflict) {
                    logProviderCatalogStage(
                        providerId, media.id, "season_match", "rejected",
                        mapOf(
                            "expectedSeason" to expectedSeason,
                            "detailSeason" to actualSeason,
                        ),
                    )
                    continue
                }
                val exactTitleMatch = (listOf(detail.title) + detail.alternateTitles).any { providerTitle ->
                    titles.any { NativeProviderParsers.normalize(it) == NativeProviderParsers.normalize(providerTitle) }
                }
                if (expectedSeason != null && expectedSeason > 1 && actualSeason == null && !exactTitleMatch) {
                    logProviderCatalogStage(
                        providerId, media.id, "season_match", "rejected",
                        mapOf("reason" to "season_unconfirmed", "expectedSeason" to expectedSeason, "titleScore" to titleScore),
                    )
                    continue
                }
                val yearMatches = expectedYear != null && detail.year != null &&
                    kotlin.math.abs(expectedYear - detail.year) <= YEAR_TOLERANCE
                val seasonMatches = expectedSeason != null && actualSeason == expectedSeason
                if (expectedYear != null && detail.year != null && !yearMatches &&
                    !NativeProviderParsers.titleSupportedByEvidence(titleScore, TITLE_FLOOR, seasonMatches)
                ) {
                    logProviderCatalogStage(
                        providerId, media.id, "title_match", "rejected",
                        mapOf(
                            "reason" to "year_mismatch_without_other_match",
                            "expectedYear" to expectedYear,
                            "actualYear" to detail.year,
                            "titleScore" to titleScore,
                            "seasonMatches" to seasonMatches,
                        ),
                    )
                    continue
                }
                if (media.format?.uppercase() == "MOVIE" && detail.format == "TV") {
                    logProviderCatalogStage(providerId, media.id, "title_match", "rejected", mapOf("reason" to "format_mismatch"))
                    continue
                }
                if (media.format?.uppercase() in setOf("TV", "TV_SHORT") && detail.format == "MOVIE") {
                    logProviderCatalogStage(providerId, media.id, "title_match", "rejected", mapOf("reason" to "format_mismatch"))
                    continue
                }

                val combined = maxOf(
                    searchScore,
                    (titleScore + NativeProviderParsers.descriptionOverlap(media.description, detail.description) * 0.12)
                        .coerceAtMost(1.0),
                )
                if (combined < TITLE_FLOOR) {
                    logProviderCatalogStage(providerId, media.id, "title_match", "rejected", mapOf("reason" to "low_title_score"))
                    continue
                }
                val expectedEpisodeCount = media.nextAiringEpisode?.episode?.minus(1)
                    ?.takeIf { it > 0 } ?: media.episodes?.takeIf { it > 0 }
                val episodes = linkedMapOf<Int, List<JapanPawParser.Release>>()
                // JapanPaw splits long releases in Paste itself: a ficha links to a release page,
                // which links to range pages such as 001–100, 101–200, and so on. Walk those
                // nested range links in bounded parallel batches; reading only the first page
                // makes later episodes look absent even though the catalog hit was correct.
                data class PastePage(
                    val url: String,
                    val depth: Int,
                    val rangeStart: Int,
                    val rangeEnd: Int?,
                )
                val pendingPastePages = ArrayDeque<PastePage>()
                detail.pasteUrls.take(MAX_PASTE_LINKS).forEach {
                    pendingPastePages.addLast(PastePage(it, 0, 0, null))
                }
                val visitedPastePages = mutableSetOf<String>()
                val pastePages = mutableListOf<Pair<PastePage, String>>()
                var discoveredPasteRanges = 0
                while (pendingPastePages.isNotEmpty() && pastePages.size < MAX_PASTE_PAGES && !deadline.expired()) {
                    val capacity = minOf(MAX_PASTE_CONCURRENCY, MAX_PASTE_PAGES - pastePages.size)
                    val batch = buildList {
                        while (size < capacity && pendingPastePages.isNotEmpty()) {
                            val candidate = pendingPastePages.removeFirst()
                            if (visitedPastePages.add(candidate.url)) add(candidate)
                        }
                    }
                    if (batch.isEmpty()) break
                    val fetchedPages = runBlocking(Dispatchers.IO) {
                        coroutineScope {
                            batch.map { page ->
                                async(Dispatchers.IO) {
                                    val html = if (deadline.expired()) null else
                                        runCatchingProviderLookup { get(page.url, hit.url, deadline) }.getOrNull()
                                    page to html
                                }
                            }.awaitAll()
                        }
                    }
                    for ((page, pasteHtml) in fetchedPages) {
                        if (pasteHtml == null) continue
                        pastePages += page to pasteHtml
                        if (page.depth < MAX_PASTE_DEPTH) {
                            val childRanges = JapanPawParser.pasteRangeLinks(pasteHtml, page.url)
                            discoveredPasteRanges += childRanges.size
                            childRanges.forEach { child ->
                                if (child.url !in visitedPastePages && pendingPastePages.size < MAX_PASTE_PAGES) {
                                    pendingPastePages.addLast(
                                        PastePage(
                                            child.url,
                                            page.depth + 1,
                                            child.rangeStart.takeIf { it > 0 } ?: page.rangeStart,
                                            child.rangeEnd ?: page.rangeEnd,
                                        ),
                                    )
                                }
                            }
                        }
                    }
                }
                pastePages.forEach { (page, pasteHtml) ->
                    val pasteTabs = JapanPawParser.pasteTabSegments(pasteHtml)
                    val pagesToParse = pasteTabs.ifEmpty {
                        listOf(
                            JapanPawParser.PasteTabSegment(
                                id = null,
                                rangeStart = page.rangeStart.takeIf { it > 0 },
                                rangeEnd = page.rangeEnd,
                                html = pasteHtml,
                            ),
                        )
                    }
                    pagesToParse.forEach { segment ->
                        JapanPawParser.episodes(
                            segment.html,
                            latinAudio = detail.latinAudio,
                            latinSubtitles = detail.latinSubtitles,
                            episodeOffset = segment.rangeStart ?: page.rangeStart,
                            episodeRangeEnd = segment.rangeEnd ?: page.rangeEnd,
                        ).forEach { (number, releases) ->
                            episodes[number] = (episodes[number].orEmpty() + releases)
                                .distinctBy(JapanPawParser.Release::url)
                        }
                    }
                }
                if (pastePages.isNotEmpty()) {
                    val parsedPasteTabs = pastePages.flatMap { (_, html) ->
                        JapanPawParser.pasteTabSegments(html)
                    }
                    logProviderCatalogStage(
                        providerId, media.id, "episode_list", if (episodes.isEmpty()) "empty" else "parsed",
                        mapOf(
                            "source" to "paste",
                            "pastePages" to pastePages.size,
                            "rangeLinks" to discoveredPasteRanges,
                            "tabCount" to parsedPasteTabs.size,
                            "tabRanges" to parsedPasteTabs.mapNotNull { tab ->
                                if (tab.rangeStart != null && tab.rangeEnd != null) {
                                    "${tab.rangeStart}-${tab.rangeEnd}"
                                } else null
                            }.distinct().joinToString(","),
                            "episodeCount" to episodes.size,
                            "maxEpisode" to (episodes.keys.maxOrNull() ?: 0),
                        ),
                    )
                }

                fun pasteCatalogComplete(): Boolean = when {
                    episodes.isEmpty() -> false
                    expectedEpisodeCount == null -> true
                    // Paste filenames are occasionally missing a language marker or an episode
                    // link even when the release itself is present. If almost the whole series
                    // is listed, use those direct links instead of delaying the provider to scan
                    // VIP's global directory for a couple of missing entries.
                    else -> episodes.size >= expectedEpisodeCount ||
                        episodes.size.toDouble() / expectedEpisodeCount >= PASTE_COMPLETION_RATIO
                }

                // Prefer episode-level links exposed by Paste. Only ask its VIP folders when the
                // episode list is missing or incomplete, then consult the global tree as the last
                // fallback. This keeps ordinary lookups fast and follows the site's own catalog.
                if (!pasteCatalogComplete() && pastePages.isNotEmpty()) {
                    val vipFolders = pastePages.flatMap { (_, html) -> JapanPawParser.vipFolders(html) }
                        .distinct().take(MAX_VIP_LINKS)
                    for (folder in vipFolders) {
                        if (deadline.expired()) break
                        val vipEpisodes = runCatchingProviderLookup {
                            readVipFolder(
                                folderUrl = folder,
                                latinAudio = detail.latinAudio,
                                latinSubtitles = detail.latinSubtitles,
                                deadline = deadline,
                                defaultEpisode = if (isMovie(media, detail.format)) 1 else null,
                            )
                        }.getOrDefault(emptyMap())
                        vipEpisodes.forEach { (number, releases) ->
                            episodes[number] = (episodes[number].orEmpty() + releases)
                                .distinctBy(JapanPawParser.Release::url)
                        }
                    }
                }
                if (!pasteCatalogComplete() && !deadline.expired()) {
                    val vipEpisodes = runCatchingProviderLookup {
                        readGlobalVipTree(
                            media = media,
                            title = detail.title,
                            latinAudio = detail.latinAudio,
                            latinSubtitles = detail.latinSubtitles,
                            deadline = deadline,
                        )
                    }.getOrDefault(emptyMap())
                    vipEpisodes.forEach { (number, releases) ->
                        episodes[number] = (episodes[number].orEmpty() + releases)
                            .distinctBy(JapanPawParser.Release::url)
                    }
                }
                if (episodes.isEmpty()) {
                    logProviderCatalogStage(providerId, media.id, "episode_list", "empty", mapOf("source" to "all"))
                    continue
                }
                logProviderCatalogStage(
                    providerId, media.id, "episode_list", "parsed",
                    mapOf("episodeCount" to episodes.size, "maxEpisode" to (episodes.keys.maxOrNull() ?: 0)),
                )
                selected = Entry(
                    title = detail.title,
                    // A ficha can omit its audio options while Paste filenames identify a
                    // Latin track. Preserve the per-file evidence in the aggregate availability.
                    latinAudio = detail.latinAudio || episodes.values.flatten().any(JapanPawParser.Release::dub),
                    latinSubtitles = detail.latinSubtitles || episodes.values.flatten().any(JapanPawParser.Release::sub),
                    episodes = episodes,
                )
                break
            }
            if (selected != null || deadline.expired() || inspected >= MAX_DETAIL_CHECKS) break
        }

        selected?.let { return it }
        if (deadline.expired()) error("JapanPaw catalog lookup timed out")

        // Keep VIP-only titles available when JapanPaw's public search or ficha is missing.
        val vipEpisodes = runCatchingProviderLookup {
            readGlobalVipTree(
                media = media,
                title = media.title.preferred,
                latinAudio = false,
                latinSubtitles = true,
                deadline = deadline,
            )
        }.onFailure { DiagnosticsLog.throwable("JapanPaw VIP fallback lookup failed", it) }
            .getOrDefault(emptyMap())
        if (vipEpisodes.isNotEmpty()) {
            return Entry(
                title = media.title.preferred,
                latinAudio = vipEpisodes.values.flatten().any(JapanPawParser.Release::dub),
                latinSubtitles = vipEpisodes.values.flatten().any(JapanPawParser.Release::sub),
                episodes = vipEpisodes,
            )
        }
        error("JapanPaw has no confirmed title, season, or Spanish tracks")
    }

    private fun searchUrl(query: String): String = BASE.toHttpUrl().newBuilder()
        .addQueryParameter("s", query)
        .build()
        .toString()

    /** Read JapanPaw's language badges for a direct VIP match that lacks track tags in its files. */
    private fun findMatchingDetail(
        media: Media,
        titles: List<String>,
        deadline: ProviderDeadline,
    ): JapanPawParser.Detail? {
        val expectedYear = media.startDate?.year ?: media.seasonYear
        val expectedSeason = NativeProviderParsers.seasonHint(titles)
        for (query in NativeProviderParsers.providerTitleQueries(titles).take(MAX_SEARCH_QUERIES)) {
            if (deadline.expired()) break
            val hits = runCatchingProviderLookup {
                JapanPawParser.search(get(searchUrl(query), "$BASE/", deadline))
            }.getOrDefault(emptyList())
            val candidates = hits.map { hit ->
                hit to (titles.maxOfOrNull { NativeProviderParsers.titleSelectionScore(it, hit.title) } ?: 0.0)
            }.filter { (_, score) -> score >= SEARCH_FLOOR }
                .sortedByDescending { it.second }
                .take(MAX_CANDIDATES)
            for ((hit, searchScore) in candidates) {
                if (deadline.expired()) break
                val detail = runCatchingProviderLookup {
                    JapanPawParser.detail(get(hit.url, "$BASE/", deadline), hit.url)
                }.getOrNull() ?: continue
                val titleScore = (listOf(detail.title) + detail.alternateTitles).maxOfOrNull { candidate ->
                    titles.maxOfOrNull { NativeProviderParsers.titleSelectionScore(it, candidate) } ?: 0.0
                } ?: 0.0
                val actualSeason = detail.season
                    ?: detail.alternateTitles.firstNotNullOfOrNull(NativeProviderParsers::seasonNumber)
                    ?: NativeProviderParsers.seasonNumber(detail.title)
                    ?: NativeProviderParsers.seasonNumber(
                        runCatching { URI(hit.url).path.orEmpty().substringAfterLast('/').replace('-', ' ') }
                            .getOrDefault(""),
                    )
                if (expectedSeason != null && actualSeason != null && actualSeason != expectedSeason) continue
                val exactTitleMatch = (listOf(detail.title) + detail.alternateTitles).any { providerTitle ->
                    titles.any { NativeProviderParsers.normalize(it) == NativeProviderParsers.normalize(providerTitle) }
                }
                if (expectedSeason != null && expectedSeason > 1 && actualSeason == null && !exactTitleMatch) continue
                val seasonMatches = expectedSeason != null && actualSeason == expectedSeason
                val yearMatches = expectedYear != null && detail.year != null &&
                    kotlin.math.abs(expectedYear - detail.year) <= YEAR_TOLERANCE
                if (expectedYear != null && detail.year != null && !yearMatches &&
                    !NativeProviderParsers.titleSupportedByEvidence(titleScore, TITLE_FLOOR, seasonMatches)
                ) continue
                if (expectedSeason != null && expectedSeason > 1 && actualSeason == null &&
                    !NativeProviderParsers.titleSupportedByEvidence(titleScore, TITLE_FLOOR, yearMatches)
                ) continue
                if (media.format?.uppercase() == "MOVIE" && detail.format == "TV") continue
                if (media.format?.uppercase() in setOf("TV", "TV_SHORT") && detail.format == "MOVIE") continue
                val combined = maxOf(
                    searchScore,
                    (titleScore + NativeProviderParsers.descriptionOverlap(media.description, detail.description) * 0.12)
                        .coerceAtMost(1.0),
                )
                if (combined >= TITLE_FLOOR) return detail
            }
        }
        return null
    }

    private fun get(url: String, referer: String, deadline: ProviderDeadline? = null): String {
        if (deadline?.expired() == true) error("JapanPaw catalog lookup timed out")
        val request = Request.Builder().url(url)
            .header("User-Agent", JapanPawParser.USER_AGENT)
            .header("Referer", referer)
            .header("Accept-Language", "es-MX,es;q=0.8,en-US;q=0.5,en;q=0.3")
            .header("Accept", "text/html,application/xhtml+xml,*/*")
            .build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) error("JapanPaw HTTP ${response.code} for ${response.request.url.encodedPath}")
            return response.body?.string().orEmpty()
        }
    }

    /**
     * JapanPaw's VIP button opens a GoIndex folder. Its HTML is only an SPA shell; the file list
     * comes from a POST to the same folder path. Paste links and the alphabetized global tree both
     * use this reader, with a bounded descent through season and release-quality directories.
     */
    private fun readVipFolder(
        folderUrl: String,
        latinAudio: Boolean,
        latinSubtitles: Boolean,
        deadline: ProviderDeadline,
        maxFolders: Int = MAX_VIP_FOLDERS,
        expectedEpisodeCount: Int? = null,
        defaultEpisode: Int? = null,
    ): Map<Int, List<JapanPawParser.Release>> {
        val pending = ArrayDeque<Pair<String, Int>>()
        pending.add(folderUrl to 0)
        val visited = mutableSetOf<String>()
        val releases = mutableListOf<JapanPawParser.Release>()
        var inspectedFolders = 0

        while (pending.isNotEmpty() && inspectedFolders < maxFolders && !deadline.expired()) {
            val (folder, depth) = pending.removeFirst()
            if (!visited.add(folder)) continue
            inspectedFolders++
            // Season/release folders can contain more than 100 episodes. The compact two-page
            // budget used for alphabet/index folders silently stopped Naruto at episode 100.
            val listing = vipListing(
                folder,
                deadline,
                maxPages = MAX_VIP_RELEASE_PAGES,
                stage = "release",
            )
            listing.asSequence().filter(VipItem::folder)
                .sortedByDescending { vipFolderQuality(it.name) }
                .forEach { item ->
                    if (depth < MAX_VIP_DEPTH) pending.add(item.url to depth + 1)
                }
            for (item in listing.filterNot(VipItem::folder)) {
                // Movie folders often contain a single bare filename such as `Akira.mkv`.
                // There is no SxxExx or episode label to parse, but Anirin addresses the movie
                // as episode 1, so keep that direct file instead of silently discarding it.
                val episode = JapanPawParser.vipEpisode(item.name) ?: defaultEpisode ?: continue
                val release = JapanPawParser.vipRelease(
                    url = item.url,
                    name = item.name,
                    folder = folder,
                    episode = episode,
                    latinAudio = latinAudio,
                    latinSubtitles = latinSubtitles,
                ) ?: continue
                releases += release
            }
            if (expectedEpisodeCount != null &&
                releases.mapTo(mutableSetOf(), JapanPawParser.Release::episode).size >= expectedEpisodeCount
            ) break
        }
        return releases.groupBy(JapanPawParser.Release::episode)
            .mapValues { (_, items) -> items.distinctBy(JapanPawParser.Release::url) }
    }

    /**
     * Walk the public VIP index as the site presents it: archive initial or airing root → title
     * → season → release group → MKV files. Folder listings use the same GoIndex JSON endpoint
     * as a VIP link from Paste, but the global tree also exposes editions Paste does not list.
     */
    private fun readGlobalVipTree(
        media: Media,
        title: String,
        latinAudio: Boolean,
        latinSubtitles: Boolean,
        deadline: ProviderDeadline,
    ): Map<Int, List<JapanPawParser.Release>> {
        val titleQueries = (listOfNotNull(title, media.title.romaji, media.title.english, media.title.userPreferred) +
            japanPawTitleAliases(media.id))
            .map(String::trim)
            .filter(String::isNotBlank)
            .distinct()
        val initials = titleQueries.mapNotNull(::vipInitial).distinct().take(MAX_TITLE_INITIALS)
        val allReleases = linkedMapOf<Int, MutableList<JapanPawParser.Release>>()
        val seenTitleFolders = mutableSetOf<String>()
        val expectedCount = media.nextAiringEpisode?.episode?.minus(1)
            ?.takeIf { it > 0 } ?: media.episodes?.takeIf { it > 0 }

        // This sequel is filed directly under JapanPaw's airing root, and the user verified its
        // best release folder. Probe that exact folder before scanning the large /1:/ index; the
        // index request repeatedly consumed the catalog deadline before this title was reached.
        if (media.id == 195604 && !deadline.expired()) {
            val directFolder = "$VIP_BASE/1:/Black%20Clover%202nd%20Season/%5BToonsHub%5D%5BWeb%201080p%5D/"
            val directEpisodes = runCatchingProviderLookup {
                readVipFolder(
                    folderUrl = directFolder,
                    latinAudio = latinAudio,
                    latinSubtitles = latinSubtitles,
                    deadline = deadline,
                    maxFolders = 1,
                    expectedEpisodeCount = expectedCount,
                )
            }.onFailure {
                DiagnosticsLog.throwable("JapanPaw VIP verified season folder failed", it)
            }.getOrDefault(emptyMap())
            if (directEpisodes.isNotEmpty()) {
                DiagnosticsLog.event(
                    "JapanPaw VIP verified season folder resolved episodes=${directEpisodes.size}",
                )
                return directEpisodes
            }
        }

        fun inspectTitleFolder(titleFolder: VipItem, knownListing: List<VipItem>? = null) {
            if (deadline.expired() || titleFolder.url in seenTitleFolders) return
            val listing = knownListing ?: runCatchingProviderLookup {
                vipListing(titleFolder.url, deadline, stage = "title")
            }
                .onFailure { DiagnosticsLog.throwable("JapanPaw VIP listing failed stage=title", it) }
                .getOrNull() ?: return
            // Only mark a title path visited after JapanPaw accepted its listing request. A
            // transient HTTP error must not suppress a later retry from the persisted index.
            seenTitleFolders.add(titleFolder.url)
            val children = listing
            if (children.isEmpty()) return
            val allSeasonFolders = children.asSequence()
                .filter(VipItem::folder)
                .filter { JapanPawParser.vipSeasonNumber(it.name) != null }
                .sortedBy { JapanPawParser.vipSeasonNumber(it.name) ?: Int.MAX_VALUE }
                .toList()
            val requestedSeason = NativeProviderParsers.seasonHint(titleQueries) ?: 1
            val titleFolderSeason = NativeProviderParsers.seasonNumber(titleFolder.name)
            // JapanPaw stores Shippuuden under the Naruto franchise root's S2. Its episode
            // folders are split into numbered blocks and must not be combined with original Naruto.
            val wantedSeason = if (isNarutoShippuden(titleQueries)) 2 else null
            val seasonFolders = when {
                wantedSeason != null -> allSeasonFolders.filter {
                    JapanPawParser.vipSeasonNumber(it.name) == wantedSeason
                }
                requestedSeason > 1 -> allSeasonFolders.filter {
                    JapanPawParser.vipSeasonNumber(it.name) == requestedSeason
                }
                allSeasonFolders.any { JapanPawParser.vipSeasonNumber(it.name) == 1 } ->
                    allSeasonFolders.filter { JapanPawParser.vipSeasonNumber(it.name) == 1 }
                else -> allSeasonFolders
            }

            // A franchise folder can contain several separate works. For example, Bleach's
            // root also contains Sennen Kessen Hen; accepting every child with episode 01
            // made that sequel win over the original series. Prefer release folders whose
            // unwrapped title exactly matches the requested work. Keep the broad legacy walk
            // only when no exact edition name is available (some groups append nicknames,
            // such as "Naruto Chikito", to their release folder names).
            val exactEditions = if (seasonFolders.isEmpty()) {
                children.asSequence()
                    .filter(VipItem::folder)
                    .filter { isExactVipEdition(titleQueries, it.name) }
                    .filter {
                        requestedSeason == 1 ||
                            titleFolderSeason == requestedSeason ||
                            NativeProviderParsers.seasonNumber(it.name) == requestedSeason
                    }
                    .sortedByDescending { vipFolderQuality(it.name) }
                    .toList()
            } else {
                emptyList()
            }
            val foldersToRead = when {
                wantedSeason != null -> seasonFolders
                requestedSeason > 1 && seasonFolders.isNotEmpty() -> seasonFolders
                requestedSeason > 1 &&
                    titleFolderSeason == requestedSeason &&
                    exactEditions.isNotEmpty() -> exactEditions
                requestedSeason > 1 && titleFolderSeason == requestedSeason -> listOf(titleFolder)
                requestedSeason > 1 -> emptyList()
                seasonFolders.isNotEmpty() -> seasonFolders
                exactEditions.isNotEmpty() -> exactEditions
                else -> listOf(titleFolder)
            }
            for (seasonFolder in foldersToRead) {
                if (deadline.expired()) break
                val found = runCatchingProviderLookup {
                    if (wantedSeason == 2 && isNarutoShippuden(titleQueries)) {
                        readNarutoShippudenSeason(
                            seasonFolder = seasonFolder,
                            latinAudio = latinAudio,
                            latinSubtitles = latinSubtitles,
                            deadline = deadline,
                            expectedEpisodeCount = expectedCount ?: 500,
                        )
                    } else {
                        readVipFolder(
                            folderUrl = seasonFolder.url,
                            latinAudio = latinAudio,
                            latinSubtitles = latinSubtitles,
                            deadline = deadline,
                            maxFolders = MAX_GLOBAL_VIP_FOLDERS,
                            expectedEpisodeCount = expectedCount,
                            defaultEpisode = if (isMovie(media)) 1 else null,
                        )
                    }
                }.onFailure {
                    DiagnosticsLog.throwable("JapanPaw VIP listing failed stage=season", it)
                }.getOrDefault(emptyMap())
                found.forEach { (number, releases) ->
                    allReleases.getOrPut(number) { mutableListOf() }.addAll(releases)
                }
                if (expectedCount != null && (1..expectedCount).all(allReleases::containsKey)) break
            }
        }

        // Most archived series can be reached from a predictable title folder (for example
        // /0:/B/Black Clover/). Probe it before crawling the letter index: that endpoint can
        // return 404 or consume most of the provider budget, even though the title folder itself
        // is available. Sequels and current titles also live directly under the airing root.
        val preferredIndexRoot = if (
            media.status.equals("RELEASING", ignoreCase = true) ||
            (NativeProviderParsers.seasonHint(titleQueries) ?: 1) > 1
        ) {
            "$VIP_BASE/1:/"
        } else {
            null
        }
        val directTitleNames = titleQueries.distinctBy(::vipTitleKey).take(1)
        val directTitleFolders = buildList {
            if (isNarutoShippuden(titleQueries)) {
                // The VIP catalogue nests Shippuuden under Naruto/S2; probing a literal
                // "Naruto Shippuuden" folder misses the only path to its 361–500 block.
                add("Naruto" to "$VIP_BASE/0:/N/Naruto/")
            }
            directTitleNames.forEach { query ->
                val initial = vipInitial(query) ?: return@forEach
                val root = preferredIndexRoot ?: "$VIP_BASE/0:/$initial/"
                add(query to "$root${Uri.encode(query.trim())}/")
            }
        }.distinctBy { it.second }
        for ((folderTitle, directFolder) in directTitleFolders) {
            if (deadline.expired()) break
            val titleFolder = VipItem(name = folderTitle, url = directFolder, folder = true)
            val listing = runCatchingProviderLookup {
                vipListing(directFolder, deadline, stage = "direct-title")
            }.onFailure {
                DiagnosticsLog.throwable(
                    "JapanPaw VIP direct title probe failed title=${folderTitle.take(48)}",
                    it,
                )
            }.getOrNull()
            if (listing != null) {
                DiagnosticsLog.event(
                    category = "catalog",
                    name = "catalog.lookup.stage",
                    attributes = mapOf(
                        "provider" to providerId,
                        "stage" to "vip_direct_title",
                        "outcome" to if (listing.isEmpty()) "empty" else "listed",
                        "title" to folderTitle.take(48),
                        "entries" to listing.size,
                    ),
                )
                inspectTitleFolder(titleFolder, listing)
                if (allReleases.isNotEmpty()) {
                    return allReleases.mapValues { (_, releases) ->
                        releases.distinctBy(JapanPawParser.Release::url)
                    }
                }
            }
        }

        // A cold alphabetical index can take the whole provider budget just to locate a movie
        // whose folder is already its exact title (Akira is /A/Akira/). Try that direct path
        // first, then retain the index walk as the fallback for sites with non-title folder names.
        if (isMovie(media)) {
            // Some films are filed under a franchise root and then their own title directory
            // (for example K/Kimetsu no Yaiba/Kimetsu no Yaiba Movie Mugen Ressha-hen). When an
            // AniList title contains a subtitle after `:`, inspect that parent folder first and
            // descend only into child folders matching the complete movie title. Reading the
            // parent as a release folder would wrongly merge all of the franchise's movies into
            // episode 1.
            val nestedMovieParents = titleQueries.mapNotNull { query ->
                val parent = query.substringBefore(':').trim()
                parent.takeIf {
                    it.contains(' ') && vipTitleKey(it).isNotBlank() &&
                        vipTitleKey(it) != vipTitleKey(query)
                }
            }.distinct()
            for (parent in nestedMovieParents) {
                if (deadline.expired()) break
                val initial = vipInitial(parent) ?: continue
                val parentUrl = "$VIP_BASE/0:/$initial/${Uri.encode(parent)}/"
                val childFolders = runCatchingProviderLookup {
                    vipListing(parentUrl, deadline, stage = "movie-franchise")
                }.getOrDefault(emptyList()).asSequence()
                    .filter(VipItem::folder)
                    .filter { isExactVipEdition(titleQueries, it.name) || vipTitleScore(titleQueries, it.name) >= VIP_TITLE_FLOOR }
                    .sortedWith(compareByDescending<VipItem> { vipTitleScore(titleQueries, it.name) }
                        .thenByDescending { vipFolderQuality(it.name) })
                    .take(MAX_TITLE_FOLDERS)
                    .toList()
                for (child in childFolders) {
                    if (deadline.expired()) break
                    val episodes = runCatchingProviderLookup {
                        readVipFolder(
                            folderUrl = child.url,
                            latinAudio = latinAudio,
                            latinSubtitles = latinSubtitles,
                            deadline = deadline,
                            maxFolders = MAX_GLOBAL_VIP_FOLDERS,
                            defaultEpisode = 1,
                        )
                    }.getOrDefault(emptyMap())
                    if (episodes.isNotEmpty()) {
                        DiagnosticsLog.event(
                            "JapanPaw VIP nested movie folder title=${child.name.take(72)} episodes=${episodes.size}",
                        )
                        return episodes
                    }
                }
            }

            val directNames = titleQueries.flatMap { query ->
                val trimmed = query.trim()
                listOf(trimmed, trimmed.lowercase().replaceFirstChar { it.uppercase() })
            }.distinct()
            for (query in directNames) {
                if (deadline.expired()) break
                val initial = vipInitial(query) ?: continue
                val directFolder = "$VIP_BASE/0:/$initial/${Uri.encode(query.trim())}/"
                val directEpisodes = runCatchingProviderLookup {
                    readVipFolder(
                        folderUrl = directFolder,
                        latinAudio = latinAudio,
                        latinSubtitles = latinSubtitles,
                        deadline = deadline,
                        maxFolders = MAX_GLOBAL_VIP_FOLDERS,
                        defaultEpisode = 1,
                    )
                }.getOrDefault(emptyMap())
                if (directEpisodes.isNotEmpty()) {
                    DiagnosticsLog.event(
                        "JapanPaw VIP movie direct folder title=${query.take(48)} episodes=${directEpisodes.size}",
                    )
                    return directEpisodes
                }
            }
        }

        val airingIndex = "airing" to "$VIP_BASE/1:/"
        val archiveIndexes = initials.map { initial -> initial to "$VIP_BASE/0:/$initial/" }
        val catalogIndexes = when {
            media.status.equals("RELEASING", ignoreCase = true) -> listOf(airingIndex)
            (NativeProviderParsers.seasonHint(titleQueries) ?: 1) > 1 -> listOf(airingIndex) + archiveIndexes
            else -> archiveIndexes
        }
        // JapanPaw places current titles directly under /1:/, without the alphabetical
        // initial folders used by its archive at /0:/. Sequel lookups check /1:/ first too,
        // since a separately listed season there is stronger evidence than the base archive.
        for ((indexId, indexFolder) in catalogIndexes) {
            if (deadline.expired()) break
            // Resolve against names and paths actually returned by the folder index. Guessing
            // encoded title paths first produced HTTP 500s and could consume the deadline before
            // the matching folder appeared on a later index page.
            val catalogItems = catalogIndex(indexId, indexFolder, deadline)
            val scoredFolders = catalogItems.asSequence()
                .filter(VipItem::folder)
                .map { item ->
                    val ordinaryScore = vipTitleScore(titleQueries, item.name)
                    val movieParentScore = if (isMovie(media)) vipMovieParentScore(titleQueries, item.name) else 0.0
                    item to maxOf(ordinaryScore, movieParentScore)
                }
                .filter { (_, score) -> score >= VIP_TITLE_FLOOR }
                .sortedWith(compareByDescending<Pair<VipItem, Double>> { it.second }
                    .thenByDescending { vipFolderQuality(it.first.name) })
                .toList()
            // Some franchise roots use a short catalogue name (e.g. `Boruto`) while AniList
            // supplies the full title. If a full multiword folder also matched, prefer it over
            // that broad root so a sequel cannot inherit the original series' episodes.
            val hasSpecificTitleFolder = scoredFolders.any { (item, score) ->
                score >= VIP_TITLE_FLOOR && vipTitleKey(item.name).split(' ').size > 1
            }
            val narutoShippudenParent = if (isNarutoShippuden(titleQueries)) {
                scoredFolders.firstOrNull { (item, _) -> vipTitleKey(item.name) == "naruto" }
            } else {
                null
            }
            val titleFolders = narutoShippudenParent?.let { listOf(it) } ?: scoredFolders.asSequence()
                .filterNot { (item, score) ->
                    hasSpecificTitleFolder && score < 1.0 && vipTitleKey(item.name).split(' ').size == 1
                }
                .take(MAX_TITLE_FOLDERS)
                .toList()

            titleFolders.forEach { (titleFolder, _) -> inspectTitleFolder(titleFolder) }
            if (expectedCount != null && (1..expectedCount).all(allReleases::containsKey)) break
        }
        DiagnosticsLog.event(
            "JapanPaw VIP tree resolved title=${title.take(48)} episodes=${allReleases.size} " +
                "expired=${deadline.expired()}",
        )
        return allReleases.mapValues { (_, releases) ->
            releases.distinctBy(JapanPawParser.Release::url)
        }
    }

    /** Resolve the one AniList sequel stored in the Naruto franchise's S2 folder. */
    private fun readNarutoShippudenSeason(
        seasonFolder: VipItem,
        latinAudio: Boolean,
        latinSubtitles: Boolean,
        deadline: ProviderDeadline,
        expectedEpisodeCount: Int,
    ): Map<Int, List<JapanPawParser.Release>> {
        val editions = vipListing(seasonFolder.url, deadline, stage = "naruto-shippuden-editions")
            .filter(VipItem::folder)
            .sortedWith(
                compareByDescending<VipItem> { vipFolderQuality(it.name) }
                    .thenByDescending { it.name.contains("VZanime", ignoreCase = true) },
            )
        val edition = editions.firstOrNull() ?: return emptyMap()
        val blockFolders = vipListing(edition.url, deadline, stage = "naruto-shippuden-blocks")
            .filter(VipItem::folder)
            .mapNotNull { item -> item.name.trim().toIntOrNull()?.let { it to item } }
            .sortedBy { it.first }
        val releases = linkedMapOf<Int, MutableList<JapanPawParser.Release>>()

        DiagnosticsLog.event(
            "JapanPaw Shippuuden edition=${edition.name.take(80)} blocks=${blockFolders.size}",
        )
        for ((_, block) in blockFolders) {
            if (deadline.expired()) break
            val files = vipListing(
                block.url,
                deadline,
                maxPages = MAX_VIP_RELEASE_PAGES,
                stage = "naruto-shippuden-episodes",
            )
            for (file in files.filterNot(VipItem::folder)) {
                val episode = JapanPawParser.vipEpisode(file.name) ?: continue
                val release = JapanPawParser.vipRelease(
                    url = file.url,
                    name = file.name,
                    folder = block.url,
                    episode = episode,
                    latinAudio = latinAudio,
                    latinSubtitles = latinSubtitles,
                ) ?: continue
                releases.getOrPut(episode) { mutableListOf() }.add(release)
            }
            if ((1..expectedEpisodeCount).all(releases::containsKey)) break
        }
        return releases.mapValues { (_, items) -> items.distinctBy(JapanPawParser.Release::url) }
    }

    private fun isNarutoShippuden(titles: List<String>): Boolean = titles.any { title ->
        title.contains("naruto", ignoreCase = true) &&
            Regex("\\bshippu{1,2}den\\b", RegexOption.IGNORE_CASE).containsMatchIn(title)
    }

    private fun vipInitial(title: String): String? {
        val first = title.firstOrNull { it.isLetterOrDigit() } ?: return null
        return when {
            first.isDigit() -> "0-9"
            first.code < 128 -> first.uppercaseChar().toString()
            else -> null
        }
    }

    private fun isMovie(media: Media, providerFormat: String? = null): Boolean =
        media.format.equals("MOVIE", ignoreCase = true) ||
            providerFormat.equals("MOVIE", ignoreCase = true)

    /** JapanPaw-specific names for entries filed under a franchise folder in its VIP tree. */
    private fun japanPawTitleAliases(anilistId: Int): List<String> = when (anilistId) {
        // AniList's English name starts with "Demon Slayer"; JapanPaw files it under the Romaji
        // franchise folder and labels the child directory "Kimetsu no Yaiba Movie Mugen Ressha-hen".
        112151 -> listOf(
            "Kimetsu no Yaiba: Mugen Ressha-hen",
            "Kimetsu no Yaiba Movie Mugen Ressha-hen",
        )
        else -> NativeProviderParsers.providerTitleAliases(anilistId)
    }

    private fun vipTitleScore(queries: List<String>, folderName: String): Double {
        val folderKey = vipTitleKey(folderName)
        val exact = queries.any { vipTitleKey(it) == folderKey }
        if (exact) return 1.0
        val folderTokens = folderKey.split(' ').filter(String::isNotBlank).toSet()
        val tokenScore = queries.maxOfOrNull { query ->
            val queryKey = vipTitleKey(query)
            val queryTokens = queryKey.split(' ').filter(String::isNotBlank).toSet()
            val hasShortMismatch = queryTokens.any { token ->
                token.length <= 2 && token !in folderTokens
            }
            if (hasShortMismatch || queryTokens.isEmpty()) 0.0
            else NativeProviderParsers.titleSelectionScore(queryKey, folderKey)
        } ?: 0.0
        if (tokenScore >= VIP_TITLE_FLOOR) return tokenScore

        // A few title roots are indexed only by their leading franchise name, such as `Boruto`
        // for `Boruto: Naruto Next Generations`. Accept that one-token prefix conservatively;
        // inspectTitleFolder will then require a matching release edition when there are no
        // explicit season folders.
        val isSimplePrefix = folderTokens.size == 1 && folderKey.length >= 5 &&
            queries.any { vipTitleKey(it).startsWith("$folderKey ") }
        return if (isSimplePrefix) VIP_TITLE_PREFIX_FLOOR else tokenScore
    }

    /** A movie can be nested inside its franchise folder, which prefixes (but is shorter than) its title. */
    private fun vipMovieParentScore(queries: List<String>, folderName: String): Double {
        val folderTokens = vipTitleKey(folderName).split(' ').filter(String::isNotBlank)
        if (folderTokens.size < 3) return 0.0
        return if (queries.any { query ->
                val queryTokens = vipTitleKey(query).split(' ').filter(String::isNotBlank)
                queryTokens.size > folderTokens.size && queryTokens.take(folderTokens.size) == folderTokens
            }
        ) VIP_MOVIE_PARENT_FLOOR else 0.0
    }

    private fun vipTitleKey(value: String): String {
        val noMarks = java.text.Normalizer.normalize(value, java.text.Normalizer.Form.NFD)
            .replace(Regex("\\p{Mn}+"), "")
            .lowercase()
        return noMarks
            .replace(Regex("\\b(?:\\d+(?:st|nd|rd|th)|season\\s*\\d+|s\\d+|tv|ova|oad|ona|movie|film|season)\\b"), " ")
            .replace(Regex("\\b(?:19|20)\\d{2}\\b"), " ")
            .replace(Regex("[^\\p{L}\\p{N}]+"), " ")
            .trim()
    }

    private fun isExactVipEdition(queries: List<String>, folderName: String): Boolean {
        // VIP folders conventionally look like `[Release Group] Title [Quality]`. Remove the
        // release-group prefix and bracketed quality tags, then compare the remaining work title.
        val editionTitle = folderName.trim()
            .replace(Regex("""^\[[^\]]+]\s*"""), "")
            .replace(Regex("""\[[^\]]*]"""), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (editionTitle.isBlank()) return false
        val editionKey = vipTitleKey(editionTitle)
        return queries.any { query ->
            val queryKey = vipTitleKey(query)
            queryKey.isNotBlank() && queryKey == editionKey
        }
    }

    private fun vipFolderQuality(name: String): Long {
        val height = JapanPawParser.qualityHeight(name)?.toLong() ?: 0L
        val format = when {
            Regex("\\b(?:BD|BDRIP|BLURAY)\\b", RegexOption.IGNORE_CASE).containsMatchIn(name) -> 3L
            Regex("\\bWEB\\b", RegexOption.IGNORE_CASE).containsMatchIn(name) -> 2L
            Regex("\\bDVD\\b", RegexOption.IGNORE_CASE).containsMatchIn(name) -> 1L
            else -> 0L
        }
        return height * 10L + format
    }

    /**
     * Return the cached contents of one letter and keep crawling its remaining pages in the
     * background. The first lookup reads a few pages within the caller's deadline; each page is
     * persisted so the next app launch can resume where it stopped.
     */
    private fun catalogIndex(indexId: String, folder: String, deadline: ProviderDeadline): List<VipItem> {
        var snapshot = readIndexSnapshot(indexId) ?: VipIndexSnapshot()
        val indexStage = if (indexId == "airing") "airing-root" else "letter"
        val needsRefresh = !snapshot.complete ||
            System.currentTimeMillis() - snapshot.updatedAtMs >= INDEX_REFRESH_MS

        if (!snapshot.complete && !deadline.expired() &&
            indexCacheKey(indexId) !in activeIndexScans
        ) {
            var scanItems = snapshot.scanItems.toMutableList()
            var nextToken = snapshot.nextPageToken
            var nextIndex = snapshot.nextPageIndex
            runCatchingProviderLookup {
                vipListing(
                    folderUrl = folder,
                    deadline = deadline,
                    maxPages = MAX_VIP_FOREGROUND_INDEX_PAGES,
                    stage = "$indexStage-foreground",
                    startPageToken = nextToken,
                    startPageIndex = nextIndex,
                    onPage = { pageItems, token, pageIndex ->
                        scanItems += pageItems
                        nextToken = token
                        nextIndex = pageIndex
                        snapshot = if (token == null) {
                            VipIndexSnapshot(
                                items = scanItems.distinctBy(VipItem::url),
                                nextPageIndex = pageIndex,
                                complete = true,
                                updatedAtMs = System.currentTimeMillis(),
                            )
                        } else {
                            snapshot.copy(
                                scanItems = scanItems.distinctBy(VipItem::url),
                                nextPageToken = token,
                                nextPageIndex = pageIndex,
                                complete = false,
                            )
                        }
                        persistIndexSnapshot(indexId, snapshot)
                    },
                )
            }.onFailure {
                DiagnosticsLog.throwable("JapanPaw VIP index scan failed index=$indexId", it)
            }
        }

        if (needsRefresh || !snapshot.complete) startIndexScan(indexId, folder)
        val items = snapshot.usableItems()
        DiagnosticsLog.event(
            category = "catalog",
            name = "catalog.index.loaded",
            attributes = mapOf(
                "provider" to providerId,
                "stage" to indexStage,
                "index" to indexId,
                "entries" to items.size,
                "pages" to snapshot.nextPageIndex,
                "complete" to snapshot.complete,
            ),
        )
        return items
    }

    private fun startIndexScan(indexId: String, folder: String) {
        val key = indexCacheKey(indexId)
        val indexStage = if (indexId == "airing") "airing-root" else "letter"
        if (!activeIndexScans.add(key)) return
        indexScope.launch {
            try {
                var snapshot = readIndexSnapshot(indexId) ?: VipIndexSnapshot()
                if (snapshot.complete &&
                    System.currentTimeMillis() - snapshot.updatedAtMs < INDEX_REFRESH_MS
                ) return@launch

                var scanItems = snapshot.scanItems.toMutableList()
                var nextToken = snapshot.nextPageToken
                var nextIndex = snapshot.nextPageIndex
                if (snapshot.complete) {
                    // Keep the previous complete index available until the replacement is complete.
                    scanItems = mutableListOf()
                    nextToken = null
                    nextIndex = 0
                    snapshot = snapshot.copy(
                        scanItems = emptyList(),
                        nextPageToken = null,
                        nextPageIndex = 0,
                        complete = false,
                    )
                    persistIndexSnapshot(indexId, snapshot)
                }

                vipListing(
                    folderUrl = folder,
                    deadline = ProviderDeadline(INDEX_SCAN_BUDGET_MS),
                    maxPages = MAX_VIP_SCAN_PAGES,
                    stage = "$indexStage-background",
                    startPageToken = nextToken,
                    startPageIndex = nextIndex,
                    onPage = { pageItems, token, pageIndex ->
                        scanItems += pageItems
                        nextToken = token
                        nextIndex = pageIndex
                        snapshot = if (token == null) {
                            VipIndexSnapshot(
                                items = scanItems.distinctBy(VipItem::url),
                                nextPageIndex = pageIndex,
                                complete = true,
                                updatedAtMs = System.currentTimeMillis(),
                            )
                        } else {
                            snapshot.copy(
                                scanItems = scanItems.distinctBy(VipItem::url),
                                nextPageToken = token,
                                nextPageIndex = pageIndex,
                                complete = false,
                            )
                        }
                        persistIndexSnapshot(indexId, snapshot)
                    },
                )
                if (!snapshot.complete) {
                    DiagnosticsLog.event(
                        category = "catalog",
                        name = "catalog.index.incomplete",
                        attributes = mapOf("provider" to providerId, "stage" to indexStage, "index" to indexId),
                    )
                } else {
                    DiagnosticsLog.event(
                        category = "catalog",
                        name = "catalog.index.completed",
                        attributes = mapOf(
                            "provider" to providerId,
                            "stage" to indexStage,
                            "index" to indexId,
                            "entries" to snapshot.items.size,
                            "pages" to snapshot.nextPageIndex,
                        ),
                    )
                }
            } catch (failure: Exception) {
                DiagnosticsLog.throwable("JapanPaw background VIP index scan failed index=$indexId", failure)
            } finally {
                activeIndexScans.remove(key)
            }
        }
    }

    private fun readIndexSnapshot(indexId: String): VipIndexSnapshot? =
        runCatching {
            runBlocking(Dispatchers.IO) {
                cache.getIfFresh(indexCacheKey(indexId), VipIndexSnapshot.serializer())
            }
        }.getOrNull()

    private fun persistIndexSnapshot(indexId: String, snapshot: VipIndexSnapshot) {
        runCatching {
            runBlocking(Dispatchers.IO) {
                cache.putBatch(
                    mapOf(indexCacheKey(indexId) to json.encodeToString(VipIndexSnapshot.serializer(), snapshot)),
                    INDEX_STORAGE_TTL_MS,
                )
            }
        }.onFailure { DiagnosticsLog.throwable("JapanPaw VIP index cache write failed index=$indexId", it) }
    }

    private fun indexCacheKey(indexId: String): String = "japanpaw:index:v2:${indexId.lowercase()}"

    @Serializable
    private data class VipItem(val name: String, val url: String, val folder: Boolean)

    @Serializable
    private data class VipIndexSnapshot(
        /** Last complete index, retained while a background refresh is in progress. */
        val items: List<VipItem> = emptyList(),
        /** Pages fetched for the current scan; usable immediately while the scan continues. */
        val scanItems: List<VipItem> = emptyList(),
        val nextPageToken: String? = null,
        val nextPageIndex: Int = 0,
        val complete: Boolean = false,
        val updatedAtMs: Long = 0L,
    ) {
        fun usableItems(): List<VipItem> = (items + scanItems).distinctBy(VipItem::url)
    }

    private fun vipListing(
        folderUrl: String,
        deadline: ProviderDeadline,
        maxPages: Int = MAX_VIP_INDEX_PAGES,
        stage: String = "index",
        startPageToken: String? = null,
        startPageIndex: Int = 0,
        onPage: ((pageItems: List<VipItem>, nextPageToken: String?, nextPageIndex: Int) -> Unit)? = null,
    ): List<VipItem> {
        require(maxPages > 0)
        require(startPageIndex >= 0)
        val folderUri = URI(folderUrl)
        require(folderUri.scheme in setOf("http", "https"))
        require(folderUri.host.equals(VIP_HOST, ignoreCase = true))
        val catalogRoot = when {
            folderUri.rawPath.orEmpty().startsWith("/0:/") -> "0:"
            folderUri.rawPath.orEmpty().startsWith("/1:/") -> "1:"
            else -> error("Unsupported JapanPaw VIP root")
        }

        val folderPath = folderUri.rawPath.let { if (it.endsWith('/')) it else "$it/" }
        val results = mutableListOf<VipItem>()
        var token = startPageToken
        var pageIndex = startPageIndex
        var pagesFetched = 0
        do {
            if (deadline.expired()) break
            // The JapanPaw VIP uses a GoIndex form endpoint. It parses multipart/form-data or
            // urlencoded form fields; sending JSON here produces an HTTP error even for a valid
            // folder URL. Match its browser client and the GoIndex directory-list contract.
            val body = FormBody.Builder()
                .add("password", "")
                .add("page_token", token.orEmpty())
                .add("page_index", pageIndex.toString())
                .build()
            val endpoint = "https://${folderUri.host}$folderPath"
            val request = Request.Builder().url(endpoint)
                .header("User-Agent", JapanPawParser.USER_AGENT)
                .header("Origin", "https://${folderUri.host}")
                .header("Referer", "https://${folderUri.host}$folderPath")
                .header("X-Requested-With", "XMLHttpRequest")
                .header("Accept", "application/json, text/plain, */*")
                .post(body)
                .build()
            val responseText = client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    error(
                        "JapanPaw VIP HTTP ${response.code} stage=$stage " +
                            "path=${response.request.url.encodedPath}",
                    )
                }
                response.body?.string().orEmpty()
            }
            val page = JSONObject(responseText)
            val files = page.optJSONObject("data")?.optJSONArray("files") ?: break
            val pageItems = mutableListOf<VipItem>()
            for (index in 0 until files.length()) {
                val file = files.optJSONObject(index) ?: continue
                val name = file.optString("name").takeIf(String::isNotBlank) ?: continue
                val isFolder = file.optString("mimeType") == FOLDER_MIME
                val encodedName = Uri.encode(name)
                val encodedPath = folderPath + encodedName + if (isFolder) "/" else ""
                val itemPath = if (isFolder) encodedPath else encodedPath.replaceFirst("/$catalogRoot/", "/${catalogRoot}down/")
                val item = VipItem(
                    name = name,
                    url = "https://${folderUri.host}$itemPath",
                    folder = isFolder,
                )
                results += item
                pageItems += item
            }
            token = page.optString("nextPageToken").takeIf { it.isNotBlank() && it != "null" }
            pageIndex++
            pagesFetched++
            onPage?.invoke(pageItems, token, pageIndex)
        } while (token != null && pagesFetched < maxPages)
        if (token != null && pagesFetched >= maxPages) {
            DiagnosticsLog.event(
                category = "catalog",
                name = "catalog.pagination.capped",
                attributes = mapOf(
                    "provider" to providerId,
                    "stage" to stage,
                    "pages" to pageIndex,
                    "pagesFetched" to pagesFetched,
                ),
            )
        }
        return results
    }

    private companion object {
        const val BASE = "https://japanpaw.com"
        const val VIP_HOST = "vips.frierenbestoshounen.online"
        const val VIP_BASE = "https://vips.frierenbestoshounen.online"
        const val FOLDER_MIME = "application/vnd.google-apps.folder"
        const val MAX_VIP_DEPTH = 2
        const val MAX_VIP_FOLDERS = 3
        const val MAX_GLOBAL_VIP_FOLDERS = 8
        const val MAX_VIP_INDEX_PAGES = 12
        const val MAX_VIP_RELEASE_PAGES = 12
        const val MAX_VIP_FOREGROUND_INDEX_PAGES = 12
        const val MAX_VIP_SCAN_PAGES = 500
        const val MAX_VIP_LINKS = 12
        const val MAX_PASTE_LINKS = 16
        const val MAX_PASTE_PAGES = 48
        const val MAX_PASTE_CONCURRENCY = 6
        const val MAX_PASTE_DEPTH = 4
        const val MAX_TITLE_INITIALS = 2
        const val MAX_TITLE_FOLDERS = 2
        const val INDEX_SCAN_BUDGET_MS = 10 * 60_000L
        const val INDEX_REFRESH_MS = 24 * 60 * 60_000L
        const val INDEX_STORAGE_TTL_MS = 365 * 24 * 60 * 60_000L
        const val VIP_TITLE_FLOOR = 0.80
        const val VIP_TITLE_PREFIX_FLOOR = 0.86
        const val VIP_MOVIE_PARENT_FLOOR = 0.84
        // Keep the index-first tree or website/Paste work below AnivexaClient's per-provider ceiling.
        const val LOOKUP_BUDGET_MS = 17_500L
        const val PASTE_COMPLETION_RATIO = 0.90
        // The ficha may carry the matching English/alternate title even when its search-card
        // title is a franchise subtitle. Keep a few plausible hits for ficha-level confirmation.
        const val SEARCH_FLOOR = 0.35
        const val TITLE_FLOOR = 0.68
        const val MAX_SEARCH_QUERIES = 3
        const val MAX_CANDIDATES = 3
        const val MAX_DETAIL_CHECKS = 3
        const val YEAR_TOLERANCE = 1
    }
}

internal object JapanPawParser {
    data class Hit(val title: String, val url: String)
    data class Detail(
        val title: String,
        val alternateTitles: List<String>,
        val year: Int?,
        val season: Int?,
        val format: String?,
        val description: String?,
        val latinAudio: Boolean,
        val latinSubtitles: Boolean,
        val pasteUrls: List<String>,
    )
    @Serializable
    data class Release(
        val url: String,
        val episode: Int,
        val height: Int?,
        val quality: String,
        val groupRank: Int,
        val sub: Boolean,
        val dub: Boolean,
        val qualityRank: Int = 0,
    )

    const val USER_AGENT =
        "Mozilla/5.0 (X11; Linux x86_64; rv:120.0) Gecko/20100101 Firefox/120.0"

    private val article = Regex("""<article\b[^>]*>([\s\S]*?)</article>""", RegexOption.IGNORE_CASE)
    private val anchor = Regex("""<a\b[^>]*>[\s\S]*?</a>""", RegexOption.IGNORE_CASE)
    private val tag = Regex("""<[^>]+>""")
    private val titleHeader = Regex("""<h2\b[^>]*>([\s\S]*?)</h2>""", RegexOption.IGNORE_CASE)
    private val h1 = Regex("""<h1\b[^>]*>([\s\S]*?)</h1>""", RegexOption.IGNORE_CASE)
    private val latinAudioToken = Regex(
        """(?:\bLAT(?:AM|INO(?:AMERICA)?)?\b|\bES-419\b|español\s+(?:latino|latinoamérica)|spanish\s+(?:latin(?:\s+america)?|latam))""",
        RegexOption.IGNORE_CASE,
    )
    private val multiAudioToken = Regex(
        """\b(?:MULTI|MULTi|DUAL)(?:[ ._-]*AUDIO)?\b|\bMULTI[- ]?LANG(?:UAGE)?\b""",
        RegexOption.IGNORE_CASE,
    )
    private val explicitAudioTrackToken = Regex(
        """\b(?:LAT(?:AM|INO(?:AMERICA)?)?|ES-419|JPN|JAP|JAPANESE|ENG|ENGLISH|SPANISH|ESPAÑOL|ESP)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val spanishSubtitleToken = Regex(
        """\b(?:SUBESP|SUB[- ]?ESP|MSubs|ES-LA|LAT(?:INO)?[- ]?SUBS?)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val heightToken = Regex(
        """(?<![\p{L}\p{N}])(?:(\d{3,4})p|([48])\s?K)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val filenameEpisode = Regex("""\bS\d{1,2}E0*(\d{1,4})\b""", RegexOption.IGNORE_CASE)
    private val seasonEpisodeAbsolute = Regex(
        """\bS\d{1,2}E0*\d{1,4}\s*\((\d{1,4})\)""",
        RegexOption.IGNORE_CASE,
    )
    private val labelEpisode = Regex("""(?:cap[ií]tulo|episode)\s*0*(\d{1,4})""", RegexOption.IGNORE_CASE)
    private val vipDelimitedEpisode = Regex("""(?:^|\s[-–_]\s)0*(\d{1,4})(?=\s*(?:\[|\.|-|_|$))""")
    private val vipLeadingEpisode = Regex("""^\s*0*(\d{1,4})(?=[\s._-])""")
    private val vipSeasonFolder = Regex("""^(?:S|SEASON\s*)(\d+)$""", RegexOption.IGNORE_CASE)
    private val pasteEpisodeRange = Regex("""\b0*(\d{1,4})\s*[-–]\s*0*(\d{1,4})\b""")

    fun search(html: String): List<Hit> = article.findAll(html).mapNotNull { match ->
        val body = match.groupValues[1]
        val titleMarkup = titleHeader.find(body)?.groupValues?.get(1) ?: return@mapNotNull null
        val title = cleanText(titleMarkup)
        if (title.isBlank()) return@mapNotNull null
        val h2Block = titleHeader.find(body)?.value.orEmpty()
        val href = anchor.findAll(h2Block).firstNotNullOfOrNull { NativeProviderParsers.attr(it.value, "href") }
            ?: return@mapNotNull null
        val absolute = NativeProviderParsers.absoluteUrl("$BASE/", href)
        val uri = runCatching { URI(absolute) }.getOrNull() ?: return@mapNotNull null
        if (uri.host?.equals("japanpaw.com", true) != true || uri.path.orEmpty().trim('/').isBlank()) return@mapNotNull null
        Hit(title, absolute)
    }.distinctBy(Hit::url).toList()

    fun detail(html: String, url: String): Detail? {
        val titleMarkup = h1.find(html)?.groupValues?.get(1) ?: return null
        val title = cleanText(titleMarkup)
        if (title.isBlank()) return null
        val alternateTitle = Regex(
            """T[ií]tulos?\s+Alternativos?[\s\S]{0,500}?>([^<>]{2,160})<""",
            RegexOption.IGNORE_CASE,
        ).find(html)?.groupValues?.get(1)?.let(::cleanText)?.takeIf(String::isNotBlank)
        val alternateTitles = listOfNotNull(alternateTitle)
        val text = cleanText(html)
        val audio = Regex("""Audio\s+([\s\S]*?)(?:Subt[ií]tulos|¡Descargar Ahora)""", RegexOption.IGNORE_CASE)
            .find(text)?.groupValues?.get(1).orEmpty()
        val subtitles = Regex("""Subt[ií]tulos\s+([\s\S]*?)(?:¡Descargar Ahora|Etiquetas:)""", RegexOption.IGNORE_CASE)
            .find(text)?.groupValues?.get(1).orEmpty()
        val articleBody = article.find(html)?.groupValues?.get(1).orEmpty()
        // The Paste button can live outside the article wrapper in the current page layout.
        // Inspect article links first, then the rest of the ficha, and only accept its own host.
        val pasteUrls = sequenceOf(articleBody, html)
            .flatMap { anchor.findAll(it) }
            .mapNotNull { match ->
                val href = NativeProviderParsers.attr(match.value, "href")
                href.takeIf {
                    runCatching { URI(it).host?.equals("paste.japan-paw.net", true) == true }
                        .getOrDefault(false)
                }
            }.distinct().toList()
        val classValue = article.find(html)?.value?.let { NativeProviderParsers.attr(it.substringBefore('>'), "class") }.orEmpty()
        val format = when {
            classValue.contains("category-pelicula", true) -> "MOVIE"
            classValue.contains("category-serie", true) -> "TV"
            else -> null
        }
        val year = Regex("""Fecha de Estreno\s*:?[\s]+((?:19|20)\d{2})""", RegexOption.IGNORE_CASE)
            .find(text)?.groupValues?.get(1)?.toIntOrNull()
        val season = NativeProviderParsers.seasonNumber(title)
            ?: alternateTitles.firstNotNullOfOrNull(NativeProviderParsers::seasonNumber)
        val description = Regex("""<meta\b[^>]*property=["']og:description["'][^>]*content=["']([^"']+)""", RegexOption.IGNORE_CASE)
            .find(html)?.groupValues?.get(1)?.let(NativeProviderParsers::decodeEntities)
        return Detail(
            title = title,
            alternateTitles = alternateTitles,
            year = year,
            season = season,
            format = format,
            description = description,
            latinAudio = audio.contains("Latino", true) ||
                audio.contains("Latinoamérica", true) ||
                audio.contains("Latin American Spanish", true) ||
                audio.contains("ES-419", true) ||
                audio.contains("Latam", true),
            // JapanPaw labels many Spanish subtitle releases simply "Español" (for example
            // Monster's ficha). SUB means Spanish subtitles in AniRin, regardless of whether the
            // site distinguishes Latin American Spanish from Spain Spanish; the episode filename
            // is still checked below before any row is exposed.
            latinSubtitles = subtitles.contains("Español", true) || subtitles.contains("Spanish", true),
            pasteUrls = pasteUrls,
        )
    }

    data class PasteRangeLink(val url: String, val rangeStart: Int, val rangeEnd: Int)

    data class PasteTabSegment(
        val id: Int?,
        val rangeStart: Int?,
        val rangeEnd: Int?,
        val html: String,
    )

    /** JapanPaw Paste range selectors are in-page tabs, not links to separately fetchable pages. */
    fun pasteTabSegments(html: String): List<PasteTabSegment> {
        val rangeById = Regex("""<li\b[^>]*>[\s\S]*?</li>""", RegexOption.IGNORE_CASE)
            .findAll(html)
            .mapNotNull { item ->
                val target = NativeProviderParsers.attr(item.value.substringBefore('>'), "tab-target")
                val id = Regex("""tab_content_(\d+)""", RegexOption.IGNORE_CASE)
                    .find(target)?.groupValues?.get(1)?.toIntOrNull() ?: return@mapNotNull null
                val range = pasteEpisodeRange.find(cleanText(item.value)) ?: return@mapNotNull null
                val start = range.groupValues[1].toIntOrNull() ?: return@mapNotNull null
                val end = range.groupValues[2].toIntOrNull() ?: return@mapNotNull null
                if (end < start) return@mapNotNull null
                id to (start to end)
            }
            .toMap()
        if (rangeById.isEmpty()) return emptyList()

        val contentBlocks = Regex(
            """<div\b[^>]*\bid=["']tab_content_(\d+)["'][^>]*>""",
            RegexOption.IGNORE_CASE,
        ).findAll(html).toList()
        return contentBlocks.mapIndexedNotNull { index, content ->
            val id = content.groupValues[1].toIntOrNull() ?: return@mapIndexedNotNull null
            val range = rangeById[id] ?: return@mapIndexedNotNull null
            val end = contentBlocks.getOrNull(index + 1)?.range?.first ?: html.length
            val bodyStart = content.range.last + 1
            if (bodyStart >= end) return@mapIndexedNotNull null
            PasteTabSegment(id, range.first, range.second, html.substring(bodyStart, end))
        }
    }

    /** Child Paste pages named by episode range, used by the long-series Paste hierarchy. */
    fun pasteRangeLinks(html: String, pageUrl: String): List<PasteRangeLink> = anchor.findAll(html)
        .mapNotNull { match ->
            val href = NativeProviderParsers.attr(match.value, "href") ?: return@mapNotNull null
            val label = cleanText(match.value.substringAfter('>', "").substringBeforeLast("</a>"))
            val range = pasteEpisodeRange.find("$label ${Uri.decode(href)}") ?: return@mapNotNull null
            val rangeStart = range.groupValues[1].toIntOrNull() ?: return@mapNotNull null
            val rangeEnd = range.groupValues[2].toIntOrNull() ?: return@mapNotNull null
            if (rangeEnd < rangeStart) return@mapNotNull null
            val absolute = NativeProviderParsers.absoluteUrl(pageUrl, href)
            val uri = runCatching { URI(absolute) }.getOrNull() ?: return@mapNotNull null
            if (!uri.host.equals("paste.japan-paw.net", ignoreCase = true)) return@mapNotNull null
            uri.toASCIIString().substringBefore('#')
                .takeIf { it != pageUrl.substringBefore('#') }
                ?.let { PasteRangeLink(it, rangeStart, rangeEnd) }
        }
        .distinctBy(PasteRangeLink::url)
        .toList()

    fun episodes(
        html: String,
        latinAudio: Boolean = false,
        latinSubtitles: Boolean = false,
        episodeOffset: Int = 0,
        episodeRangeEnd: Int? = null,
    ): Map<Int, List<Release>> {
        val result = linkedMapOf<Int, MutableList<Release>>()
        val episodeLinks = anchor.findAll(html).map { it.value }.filter { anchorTag ->
            val className = NativeProviderParsers.attr(anchorTag.substringBefore('>'), "class")
            val href = NativeProviderParsers.attr(anchorTag.substringBefore('>'), "href")
            // JapanPaw's Paste markup changed on some title pages: direct episode anchors no
            // longer carry the old `ep-link` class. Accept only known redirect anchors as the
            // fallback, then validate their unwrapped host and MKV path below.
            className.split(Regex("\\s+")).contains("ep-link") ||
                href.contains("redirect.japan-paw.net", ignoreCase = true)
        }
        data class ParsedEpisodeLink(
            val directUrl: String,
            val fileName: String,
            val rawEpisode: Int,
            val filenameEpisode: Int?,
            val labelNumber: Int?,
            val pathRangeStart: Int?,
            val pathRangeEnd: Int?,
        )
        val parsedLinks = episodeLinks.mapNotNull { anchorTag ->
            val href = NativeProviderParsers.attr(anchorTag.substringBefore('>'), "href")
            val directUrl = directEpisodeUrl(href) ?: return@mapNotNull null
            val fileName = Uri.parse(directUrl).lastPathSegment.orEmpty()
            val label = cleanText(anchorTag.substringAfter('>', "").substringBeforeLast("</a>"))
            // The Paste label is authoritative inside a range page: the 080–360 page labels
            // its 122nd entry "Capitulo 122", which is global episode 201. Filenames can use
            // a different numbering scheme, so use them only when the link has no episode label.
            val filenameEpisode = fileEpisode(fileName) ?: filenameDelimitedEpisode(fileName)
            val labelNumber = labelEpisode.find(label)?.groupValues?.get(1)?.toIntOrNull()
            val rawEpisode = labelNumber ?: filenameEpisode
                ?: return@mapNotNull null
            // The Paste entry URL can be a generic ?v= page with no range in its own address.
            // The linked file path carries the actual nested segment (e.g. [080 - 360]); use its
            // innermost range when the page-level link metadata did not provide one.
            val pathRange = pasteEpisodeRange.findAll(Uri.decode(directUrl)).lastOrNull()
            ParsedEpisodeLink(
                directUrl,
                fileName,
                rawEpisode,
                filenameEpisode,
                labelNumber,
                pathRange?.groupValues?.get(1)?.toIntOrNull(),
                pathRange?.groupValues?.get(2)?.toIntOrNull(),
            )
        }
        val pageRangeStart = episodeOffset
        val pageRangeEnd = episodeRangeEnd
        for ((rangeStart, rangeEnd, rangeLinks) in parsedLinks.groupBy { link ->
            (link.pathRangeStart?.takeIf { it > 0 } ?: pageRangeStart) to
                (link.pathRangeEnd ?: pageRangeEnd)
        }.map { (range, links) -> Triple(range.first, range.second, links) }) {
            val rangeLength = rangeEnd?.minus(rangeStart)?.plus(1)
            // Absolute-numbered pages have no labels below their start. Local-numbered pages do:
            // e.g. 080–360 labels 1–281, and 361–500 labels 1–140. Detect per segment because
            // one Paste response can contain links from more than one nested range.
            val hasLocalRangeNumbering = rangeStart > 1 && rangeLength != null &&
                rangeLinks.any { link ->
                    (link.labelNumber ?: link.filenameEpisode ?: link.rawEpisode) in 1 until rangeStart
                }
            for ((directUrl, fileName, rawEpisode, filenameEpisode, labelNumber, _, _) in rangeLinks) {
            // Paste range pages number links locally. A page 080–360 has 281 items, so its
            // label "Capitulo 122" is global episode 201. Use the absolute filename number only
            // when it confirms the declared range or exactly matches this local-label offset.
            val filenameAbsoluteEpisode = filenameDelimitedEpisode(fileName)
            val offsetEpisode = rawEpisode + rangeStart - 1
            // Some JapanPaw Paste ranges have a stale end label (e.g. [1001–1122]) while
            // their files and local links continue past it (through 1142). The filename is
            // authoritative when it is inside the declared range, or exactly agrees with the
            // segment offset calculated from the local chapter label.
            val filenameConfirmsEpisode = filenameAbsoluteEpisode != null && rangeStart > 0 && (
                (rangeEnd != null && filenameAbsoluteEpisode in rangeStart..rangeEnd) ||
                    (hasLocalRangeNumbering && filenameAbsoluteEpisode == offsetEpisode)
                )
            val episode = when {
                seasonEpisodeAbsolute.containsMatchIn(fileName) -> filenameEpisode ?: rawEpisode
                filenameConfirmsEpisode -> filenameAbsoluteEpisode ?: rawEpisode
                hasLocalRangeNumbering && rangeLength != null && rawEpisode in 1..rangeLength ->
                    offsetEpisode
                rangeStart > 1 && rangeEnd == null && rawEpisode < rangeStart ->
                    rawEpisode + rangeStart - 1
                else -> rawEpisode
            }
            val sub = latinSubtitles || spanishSubtitleToken.containsMatchIn(fileName)
            // Evaluate explicit language tags per file. A JPN/ENG tag on another release or
            // episode must not suppress Latin audio confirmed by this file's own ficha.
            // A single-language JPN/ENG label must not inherit the title-level Latin option;
            // multi-audio labels are the exception because that same file carries both tracks.
            val explicitLatinAudio = latinAudioToken.containsMatchIn(fileName)
            val hasExplicitAudioTrack = explicitAudioTrackToken.containsMatchIn(fileName)
            // A multi-audio release is the same playable file for both categories when its
            // JapanPaw ficha confirms Latin Spanish audio. Do not let a JPN/ENG tag elsewhere
            // in the filename suppress that confirmed second audio track.
            val hasMultipleAudioTracks = multiAudioToken.containsMatchIn(fileName)
            val dub = explicitLatinAudio ||
                (latinAudio && (!hasExplicitAudioTrack || hasMultipleAudioTracks))
            if (!sub && !dub) continue
            val path = Uri.parse(directUrl).encodedPath.orEmpty()
            val height = qualityHeight(path)
            val qualityRank = sourceQualityRank(Uri.decode(path))
            val group = Regex("""\[([^\]]+)]\[Web""", RegexOption.IGNORE_CASE)
                .find(Uri.decode(path))?.groupValues?.get(1).orEmpty()
            val quality = listOfNotNull(
                height?.let(::qualityLabel),
                sourceQualityLabel(Uri.decode(path)),
                group.takeIf(String::isNotBlank),
                "MKV",
            )
                .joinToString(" · ")
            val release = Release(
                url = directUrl,
                episode = episode,
                height = height,
                quality = quality,
                groupRank = if (group.equals("ToonsHub", true)) 0 else 1,
                sub = sub,
                dub = dub,
                qualityRank = qualityRank,
            )
            result.getOrPut(episode) { mutableListOf() }.add(release)
            }
        }
        return result.mapValues { (_, releases) -> releases.distinctBy(Release::url) }
    }

    /** Direct folder links are explicit on VIP buttons; ignore Drive search and shortener links. */
    fun vipFolders(html: String): List<String> = anchor.findAll(html).mapNotNull { match ->
        val markup = match.value
        val startTag = markup.substringBefore('>')
        val href = NativeProviderParsers.attr(startTag, "href")
        val className = NativeProviderParsers.attr(startTag, "class")
        val label = cleanText(markup.substringAfter('>', "").substringBeforeLast("</a>"))
        val isVipControl = className.contains("vip", ignoreCase = true) ||
            label.contains("VIP", ignoreCase = true) || label.contains("Enlace directo", ignoreCase = true)
        if (!isVipControl) return@mapNotNull null
        val absolute = NativeProviderParsers.absoluteUrl("https://paste.japan-paw.net/", href)
        val uri = runCatching { URI(absolute) }.getOrNull() ?: return@mapNotNull null
        if (!uri.host.equals("vips.frierenbestoshounen.online", ignoreCase = true)) return@mapNotNull null
        if (!uri.rawPath.orEmpty().startsWith("/0:/")) return@mapNotNull null
        uri.toASCIIString().substringBefore('#').substringBefore('?')
    }.distinct().toList()

    /** Prefer the absolute catalogue number in names such as `S05E16 (201)`. */
    private fun fileEpisode(fileName: String): Int? =
        seasonEpisodeAbsolute.find(fileName)?.groupValues?.get(1)?.toIntOrNull()
            ?: filenameEpisode.find(fileName)?.groupValues?.get(1)?.toIntOrNull()

    /** Generic release names such as `Naruto Shippuuden - 201 [1080p]` encode global numbering. */
    private fun filenameDelimitedEpisode(fileName: String): Int? =
        vipDelimitedEpisode.find(Uri.decode(fileName))?.groupValues?.get(1)?.toIntOrNull()

    fun vipEpisode(fileName: String): Int? = fileEpisode(fileName)
        ?: vipLeadingEpisode.find(fileName)?.groupValues?.get(1)?.toIntOrNull()
        ?: labelEpisode.find(fileName)?.groupValues?.get(1)?.toIntOrNull()
        ?: vipDelimitedEpisode.find(fileName)?.groupValues?.get(1)?.toIntOrNull()

    fun vipExplicitlySubbed(fileName: String): Boolean =
        spanishSubtitleToken.containsMatchIn(fileName) ||
            Regex(
                """\b(?:multiple|multi)[ ._-]*subs?(?:title)?\b""",
                RegexOption.IGNORE_CASE,
            ).containsMatchIn(fileName)

    fun vipSeasonNumber(folderName: String): Int? =
        vipSeasonFolder.matchEntire(folderName.trim())?.groupValues?.get(1)?.toIntOrNull()

    fun vipRelease(
        url: String,
        name: String,
        folder: String,
        episode: Int,
        latinAudio: Boolean,
        latinSubtitles: Boolean,
    ): Release? {
        if (!name.endsWith(".mkv", ignoreCase = true) || !isVipPlaybackUrl(url)) return null
        val explicitLatinAudio = latinAudioToken.containsMatchIn(name)
        val hasExplicitAudioTrack = explicitAudioTrackToken.containsMatchIn(name)
        val hasMultipleAudioTracks = multiAudioToken.containsMatchIn(name)
        val audio = explicitLatinAudio ||
            (latinAudio && (!hasExplicitAudioTrack || hasMultipleAudioTracks))
        val explicitlySubbed = vipExplicitlySubbed(name)
        // Ficha language options apply to all episodes in that release. Otherwise use explicit
        // filename tags; the direct index path defaults untagged files to SUB before ficha lookup.
        val sub = latinSubtitles || explicitlySubbed
        if (!audio && !sub) return null
        val context = "$folder $name"
        val height = qualityHeight(context)
        val decodedContext = Uri.decode(context)
        val qualityRank = sourceQualityRank(decodedContext)
        val group = Regex("""\[([^\]]+)]""").find(name)?.groupValues?.get(1).orEmpty()
        val quality = listOfNotNull(
            height?.let(::qualityLabel),
            sourceQualityLabel(decodedContext),
            group.takeIf(String::isNotBlank),
            "VIP MKV",
        )
            .distinct().joinToString(" · ")
        return Release(
            url = url,
            episode = episode,
            height = height,
            quality = quality,
            groupRank = if (context.contains("Japan Paw", true)) 0 else 1,
            sub = sub,
            dub = audio,
            qualityRank = qualityRank,
        )
    }

    /** Prefer a better encode source when two releases have the same pixel resolution. */
    private fun sourceQualityRank(value: String): Int = when {
        Regex("""\b(?:BD\s*REMUX|BLU[- ]?RAY\s*REMUX|REMUX)\b""", RegexOption.IGNORE_CASE)
            .containsMatchIn(value) -> 4
        Regex("""\b(?:BLU[- ]?RAY|BDRIP|BD)\b""", RegexOption.IGNORE_CASE)
            .containsMatchIn(value) -> 3
        Regex("""\b(?:WEB[- ]?DL|WEBRIP|WEB)\b""", RegexOption.IGNORE_CASE)
            .containsMatchIn(value) -> 2
        Regex("""\b(?:HDTV|TVRIP)\b""", RegexOption.IGNORE_CASE)
            .containsMatchIn(value) -> 1
        else -> 0
    }

    private fun sourceQualityLabel(value: String): String? = when (sourceQualityRank(value)) {
        4 -> "Remux"
        3 -> "BluRay"
        2 -> "Web"
        1 -> "HDTV"
        else -> null
    }

    fun qualityHeight(value: String): Int? = heightToken.find(value)?.let { match ->
        match.groupValues[1].toIntOrNull() ?: when (match.groupValues[2].toIntOrNull()) {
            4 -> 2160
            8 -> 4320
            else -> null
        }
    }

    private fun qualityLabel(height: Int): String = when (height) {
        2160 -> "4K"
        4320 -> "8K"
        else -> "${height}p"
    }

    fun directoryReferer(fileUrl: String): String {
        val uri = Uri.parse(fileUrl)
        val folder = uri.encodedPath.orEmpty().substringBeforeLast('/') + "/"
        val refererPath = folder.replaceFirst("/0:down/", "/0:/")
        return uri.buildUpon().encodedPath(refererPath).clearQuery().fragment(null).build().toString()
    }

    fun playbackHeaders(referer: String): Map<String, String> = mapOf(
        "User-Agent" to USER_AGENT,
        "Accept" to "video/webm,video/ogg,video/*;q=0.9,application/ogg;q=0.7,audio/*;q=0.6,*/*;q=0.5",
        "Accept-Language" to "es-MX,es;q=0.8,en-US;q=0.5,en;q=0.3",
        "Referer" to referer,
        "Connection" to "keep-alive",
        "Sec-Fetch-Dest" to "video",
        "Sec-Fetch-Mode" to "cors",
        "Sec-Fetch-Site" to "same-origin",
    )

    private fun canonicalCrafterVaultMkv(url: String): String? = runCatching {
        val uri = Uri.parse(url)
        val host = uri.host.orEmpty()
        val path = uri.path.orEmpty()
        if (uri.scheme !in setOf("http", "https") ||
            setOf("emision.craftervault.com", "anime.craftervault.com").none { host.equals(it, true) } ||
            !path.endsWith(".mkv", true)
        ) return@runCatching null

        // Uri.decode() may expose spaces and brackets in the embedded file path. Re-encode
        // that path before handing it to the media stack so the URL remains valid HTTP.
        val encodedPath = Uri.encode(path, "/:@")
        uri.buildUpon().encodedPath(encodedPath).fragment(null).build().toString()
    }.getOrNull()

    /** Unwrap JapanPaw redirect fragments while accepting both current and legacy file hosts. */
    private fun directEpisodeUrl(href: String): String? {
        if (!href.contains("redirect.japan-paw.net", true)) return null
        var candidate = runCatching { Uri.parse(href).encodedFragment }.getOrNull() ?: return null
        repeat(5) {
            val decoded = Uri.decode(candidate)
            canonicalCrafterVaultMkv(candidate)?.let { return it }
            canonicalCrafterVaultMkv(decoded)?.let { return it }
            if (isVipPlaybackUrl(candidate)) return candidate
            if (isVipPlaybackUrl(decoded)) return decoded

            // Current JapanPaw entries wrap CrafterVault in redirect.japan-paw.net ->
            // ouo.io and put the playable URL in the `s` query parameter. Peel that layer,
            // but validate the unwrapped destination against our known playback hosts.
            val query = Uri.parse(decoded).encodedQuery
            val nestedTarget = query.orEmpty()
                .split('&')
                .firstNotNullOfOrNull { parameter ->
                    val key = parameter.substringBefore('=')
                    if (key !in setOf("s", "url", "u", "redirect")) return@firstNotNullOfOrNull null
                    parameter.substringAfter('=', "").takeIf(String::isNotBlank)
                }
            if (nestedTarget != null) {
                candidate = nestedTarget
            } else if (decoded != candidate) {
                candidate = decoded
            } else {
                return null
            }
        }
        return canonicalCrafterVaultMkv(candidate)
            ?: candidate.takeIf(::isVipPlaybackUrl)
    }

    private fun isVipPlaybackUrl(url: String): Boolean = runCatching {
        val uri = URI(url)
        uri.scheme in setOf("http", "https") &&
            uri.host.equals("vips.frierenbestoshounen.online", true) &&
            uri.rawPath.orEmpty().contains("/0:down/")
    }.getOrDefault(false)

    private fun cleanText(value: String): String = NativeProviderParsers.stripTags(value)
        .replace(Regex("\\s+"), " ")
        .trim()

    private const val BASE = "https://japanpaw.com"
}
