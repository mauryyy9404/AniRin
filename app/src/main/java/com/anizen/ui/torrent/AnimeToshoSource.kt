package com.anizen.ui.torrent

import android.text.Html
import android.util.Log
import android.util.LruCache
import android.util.Xml
import java.io.IOException
import java.io.InterruptedIOException
import java.io.StringReader
import java.text.Normalizer
import java.util.concurrent.TimeUnit
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.xmlpull.v1.XmlPullParser
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal class TorrentLookupHttpException(val statusCode: Int, provider: String) :
    IOException("$provider respondió HTTP $statusCode.")

internal class AnimeToshoSource {
    data class Release(
        val title: String,
        val magnet: String,
        val audioLatino: Boolean,
        val subsLatinos: Boolean,
        val audioTrackIds: Set<String>,
        val subtitleTrackIds: Set<String>,
        val spanishSubtitles: Boolean = subsLatinos,
        val fileName: String? = null,
    ) {
        val label: String get() = when {
            audioLatino && subsLatinos -> "Audio y subtítulos latinos"
            audioLatino -> "Audio latino"
            else -> "Subtítulos latinos"
        }
    }

    private data class Listing(val id: Int, val title: String, val series: Int, val seriesTitle: String, val magnet: String)

    suspend fun hasCatalogEntry(anilistId: Int, title: String, aliases: List<String> = emptyList()): Boolean =
        withContext(lookupDispatcher) { seriesFor(anilistId, title, aliases) != null }

    private fun titleQueries(title: String, aliases: List<String>): List<String> {
        val titles = (listOf(title) + aliases).map(String::trim).filter(String::isNotBlank)
        val cleaned = titles.map { value -> value.replace(Regex("""[^\p{L}\p{N}]+"""), " ").trim() }
        return (cleaned + titles).filter(String::isNotBlank).distinctBy(String::lowercase).take(5)
    }

    private suspend fun seriesFor(anilistId: Int, title: String, aliases: List<String>): Int? {
        verifiedSeries[anilistId]?.let { return it }
        resolvedSeries.get(anilistId)?.let { return it }
        val queries = titleQueries(title, aliases)
        val checked = mutableSetOf<Int>()
        val mapped = withTimeoutOrNull(3_000L) {
            val mappings = try {
                JSONObject(get("https://api.ani.zip/mappings?anilist_id=$anilistId")).optJSONObject("mappings")
            } catch (_: IOException) {
                null
            } catch (_: org.json.JSONException) {
                null
            }
            mappings?.takeIf { it.optInt("anilist_id") == anilistId }
                ?.optInt("anidb_id")?.takeIf { it > 0 }
        }
        if (mapped != null) {
            val info = try { seriesPageInfo(mapped) } catch (_: IOException) { null }
            if (info != null && (anilistId in info.aniListIds ||
                    info.aniDbId == mapped && (
                        info.aniListIds.isEmpty() ||
                            info.aniListIds.size > 1 && queries.any { normalize(it) == normalize(info.title) }
                        ))
            ) return mapped.also { resolvedSeries.put(anilistId, it) }
            if (!info?.aniListIds.isNullOrEmpty()) checked += mapped
        }
        var failure: IOException? = null
        for (query in queries) {
            try {
                val match = resolveSeries(search(query), anilistId, query, checked)
                if (match != null) return match.also { resolvedSeries.put(anilistId, it) }
            } catch (error: IOException) {
                failure = error
            }
        }
        failure?.let { throw it }
        return null
    }

    suspend fun find(
        anilistId: Int,
        title: String,
        episode: Double,
        movie: Boolean,
        mode: String? = null,
        aliases: List<String> = emptyList(),
        onInspectionProgress: (checked: Int, total: Int) -> Unit,
    ): List<Release> = withContext(lookupDispatcher) {
        var originError: IOException? = null
        val fromTosho = try {
            withTimeoutOrNull(10_000L) {
                findOnAnimeTosho(anilistId, title, episode, movie, mode, aliases, onInspectionProgress)
            }
        } catch (error: IOException) {
            originError = error
            null
        }
        if (!fromTosho.isNullOrEmpty()) return@withContext fromTosho

        val fromNyaa = withTimeoutOrNull(12_000L) {
            try {
                findOnNyaa(anilistId, title, episode, movie, mode, aliases, onInspectionProgress)
            } catch (error: IOException) {
                Log.w(TAG, "Nyaa fallback unavailable: ${error.message}")
                emptyList()
            } catch (error: org.xmlpull.v1.XmlPullParserException) {
                Log.w(TAG, "Nyaa fallback feed could not be parsed", error)
                emptyList()
            }
        }.orEmpty()
        if (fromNyaa.isNotEmpty()) return@withContext fromNyaa
        if (fromTosho != null) return@withContext fromTosho
        throw originError ?: IOException("AnimeTosho no respondió y Nyaa no confirmó un archivo compatible.")
    }

    private suspend fun findOnAnimeTosho(
        anilistId: Int,
        title: String,
        episode: Double,
        movie: Boolean,
        mode: String? = null,
        aliases: List<String> = emptyList(),
        onInspectionProgress: (checked: Int, total: Int) -> Unit,
    ): List<Release> = withContext(lookupDispatcher) {
        val series = seriesFor(anilistId, title, aliases)
            ?: throw IOException("AnimeTosho no confirmó la ficha de esta temporada.")
        val isMovie = movie || series == 16169
        val target = if (isMovie) 1.0 else episode
        val candidates = prioritize(seriesEpisodeListings(series, target, isMovie, includeBatches = mode != null))
        Log.i(TAG, "series=$series episode=$episode candidates=${candidates.size}")
        val inspected = inspectAll(candidates, target, onInspectionProgress, if (mode != null) 11_000L else null)
        fun accepts(release: Release): Boolean = when (mode) {
            "dub" -> release.audioLatino && release.subsLatinos
            "sub" -> release.spanishSubtitles
            else -> release.audioLatino || release.subsLatinos
        }
        var verified = inspected.mapNotNull { it.getOrNull() }.filter(::accepts)
        if (verified.isEmpty()) {
            val query = fallbackQuery(series, titleQueries(title, aliases).firstOrNull() ?: title, target, isMovie)
            suspend fun inspectSupplementary(): List<Result<Release?>> {
                val fallback = supplementaryListings(query, series, candidates)
                return inspectAll(
                    fallback, target, onInspectionProgress, if (mode != null) 5_000L else null,
                )
            }
            val extra = if (mode == null) inspectSupplementary() else {
                withTimeoutOrNull(8_000L) { inspectSupplementary() }
                    ?: listOf(Result.failure(IOException("AnimeTosho supplemental lookup timed out")))
            }
            verified = extra.mapNotNull { it.getOrNull() }.filter(::accepts)
            if (verified.isEmpty() && (inspected + extra).any { it.isFailure }) {
                throw IOException("No pude comprobar todas las pistas en AnimeTosho. Vuelve a intentar la búsqueda.")
            }
        }
        verified.sortedWith(compareByDescending<Release> { isPreferredGroup(it.title) }
            .thenByDescending { it.audioLatino }).also {
            Log.i(TAG, "series=$series episode=$episode verified=${it.size}")
        }
    }

    private data class NyaaResult(val id: String, val title: String, val seeds: Int)

    private suspend fun findOnNyaa(
        anilistId: Int,
        title: String,
        episode: Double,
        movie: Boolean,
        mode: String?,
        aliases: List<String>,
        onInspectionProgress: (Int, Int) -> Unit,
    ): List<Release> {
        val series = verifiedSeries[anilistId] ?: resolvedSeries.get(anilistId) ?: 0
        val names = titleQueries(title, aliases)
        val searchTitle = names.firstOrNull() ?: return emptyList()
        val query = if (movie) searchTitle else fallbackQuery(series, searchTitle, episode, false)
        val expectedSeason = namedSeason.find(query)?.groupValues?.get(1)?.toIntOrNull()
            ?: (listOf(title) + aliases).firstNotNullOfOrNull { label ->
                seasonSuffix.find(label)?.groupValues?.drop(1)?.firstNotNullOfOrNull(String::toIntOrNull)
            }
        val candidates = nyaaResults(query).filter { result ->
            nyaaMatches(result.title, names, episode, movie, expectedSeason)
        }.sortedWith(
            compareByDescending<NyaaResult> { it.seeds > 0 }
                .thenByDescending { isPreferredGroup(it.title) }
                .thenByDescending { it.seeds },
        ).take(10)
        Log.i(TAG, "Nyaa fallback episode=$episode candidates=${candidates.size}")
        var checked = 0
        withContext(Dispatchers.Main.immediate) { onInspectionProgress(checked, candidates.size) }
        return coroutineScope {
            candidates.map { candidate ->
                async {
                    val result = try {
                        inspectNyaa(candidate, names, episode, movie, expectedSeason, mode)
                    } catch (error: IOException) {
                        Log.w(TAG, "Nyaa release=${candidate.id} metadata unavailable: ${error.message}")
                        null
                    }
                    withContext(Dispatchers.Main.immediate) { onInspectionProgress(++checked, candidates.size) }
                    result
                }
            }.awaitAll().filterNotNull()
        }
    }

    private suspend fun nyaaResults(query: String): List<NyaaResult> {
        val url = "https://nyaa.si".toHttpUrl().newBuilder()
            .addQueryParameter("page", "rss").addQueryParameter("c", "1_2")
            .addQueryParameter("q", query).build()
        val parser = Xml.newPullParser()
        parser.setInput(StringReader(get(url.toString())))
        val results = mutableListOf<NyaaResult>()
        var inItem = false
        var title = ""
        var id: String? = null
        var seeds = 0
        while (parser.next() != XmlPullParser.END_DOCUMENT) {
            val name = parser.name?.substringAfterLast(':')
            when {
                parser.eventType == XmlPullParser.START_TAG && name == "item" -> {
                    inItem = true
                    title = ""
                    id = null
                    seeds = 0
                }
                parser.eventType == XmlPullParser.END_TAG && name == "item" -> {
                    id?.takeIf { title.isNotBlank() }?.let { results += NyaaResult(it, title, seeds) }
                    inItem = false
                }
                parser.eventType == XmlPullParser.START_TAG && inItem -> when (name) {
                    "title" -> title = parser.nextText()
                    "link" -> id = nyaaDownloadId.matchEntire(parser.nextText().trim())?.groupValues?.get(1)
                    "seeders" -> seeds = parser.nextText().toIntOrNull() ?: 0
                }
            }
        }
        return results.distinctBy(NyaaResult::id)
    }

    private suspend fun inspectNyaa(
        candidate: NyaaResult,
        names: List<String>,
        episode: Double,
        movie: Boolean,
        expectedSeason: Int?,
        mode: String?,
    ): Release? {
        val page = get("https://nyaa.si/view/${candidate.id}")
        val file = nyaaFile.findAll(page).map { text(it.groupValues[1]) }.distinct().singleOrNull() ?: return null
        if (!nyaaMatches(file.substringBeforeLast('.'), names, episode, movie, expectedSeason)) return null
        val description = nyaaDescription.find(page)?.groupValues?.get(1)
            ?.let { text(it.replace("&#10;", "\n").replace("&#xA;", "\n", ignoreCase = true)) } ?: return null
        val (audio, subtitles) = nyaaLanguageLines(description)
        val latinAudio = isLatinSpanish(audio)
        val latinSubs = isLatinSpanish(subtitles)
        val spanishSubs = latinSubs || spanishLabel.containsMatchIn(subtitles)
        val japaneseAudio = japaneseLabel.containsMatchIn(audio)
        val eligible = when (mode) {
            "dub" -> latinAudio && latinSubs
            "sub" -> japaneseAudio && spanishSubs
            else -> latinAudio || latinSubs
        }
        if (!eligible) return null
        val magnet = magnetLink.find(page) ?: return null
        val hash = normalizeHash(magnet.groupValues[1]) ?: return null
        return Release(
            candidate.title, "magnet:?xt=urn:btih:$hash" + text(magnet.groupValues[2]),
            latinAudio, latinSubs, emptySet(), emptySet(), spanishSubs, file,
        )
    }

    private fun prioritize(listings: List<Listing>): List<Listing> = listings
        .sortedWith(compareByDescending<Listing> { isPreferredGroup(it.title) }
            .thenByDescending { it.title.contains("1080p", ignoreCase = true) })
        .distinctBy { it.magnet.substringBefore('&') }
        .take(MAX_CANDIDATES)

    private suspend fun inspectAll(
        candidates: List<Listing>,
        episode: Double,
        onInspectionProgress: (Int, Int) -> Unit,
        budgetMs: Long?,
    ): List<Result<Release?>> {
        if (candidates.isEmpty()) return emptyList()
        val completed = ConcurrentHashMap<Int, Result<Release?>>()
        var checked = 0
        withContext(Dispatchers.Main.immediate) { onInspectionProgress(checked, candidates.size) }
        suspend fun inspectCandidates() = coroutineScope {
            candidates.mapIndexed { index, candidate ->
                async {
                    completed[index] = try {
                        Result.success(inspect(candidate, episode))
                    } catch (error: IOException) {
                        Log.w(TAG, "release=${candidate.id} metadata unavailable: ${error.message}")
                        Result.failure(error)
                    }
                    withContext(Dispatchers.Main.immediate) {
                        onInspectionProgress(++checked, candidates.size)
                    }
                }
            }.awaitAll()
        }
        if (budgetMs == null) {
            inspectCandidates()
        } else {
            withTimeoutOrNull(budgetMs) { inspectCandidates() }
        }
        Log.i(TAG, "episode=$episode inspected=${completed.size}/${candidates.size}")
        return candidates.indices.map { index ->
            completed[index] ?: Result.failure(IOException("AnimeTosho release inspection timed out"))
        }
    }

    private suspend fun supplementaryListings(query: String, series: Int, inspected: List<Listing>): List<Listing> =
        coroutineScope {
            val animeTosho = async { search(query) }
            val nyaa = async { nyaaHashes(query) }
            val seen = inspected.map { it.magnet.substringBefore('&') }.toSet()
            val hashes = nyaa.await()
            val remaining = animeTosho.await().filter { it.series == series && it.magnet.substringBefore('&') !in seen }
            val (matched, others) = remaining.partition { it.magnet.substringBefore('&').substringAfterLast(':') in hashes }
            val knownHashes = (seen + matched.map { it.magnet.substringBefore('&') })
                .map { it.substringAfterLast(':') }.toSet()
            // Look up Nyaa-only hits by BTIH so a different release title cannot break the join.
            val recovered = hashes.filterNot { it in knownHashes }.take(3).map { hash ->
                async {
                    try {
                        search(hash).filter {
                            it.series == series && it.magnet.substringBefore('&').substringAfterLast(':') == hash
                        }
                    } catch (error: IOException) {
                        Log.w(TAG, "Could not verify an additional Nyaa result", error)
                        emptyList()
                    }
                }
            }.awaitAll().flatten()
            Log.i(TAG, "series=$series nyaa_hashes=${hashes.size} matches=${matched.size} recovered=${recovered.size}")
            (prioritize(matched + recovered) + prioritize(others))
                .distinctBy { it.magnet.substringBefore('&') }.take(MAX_CANDIDATES)
        }

    private suspend fun nyaaHashes(query: String): Set<String> = coroutineScope {
        nyaaGroups.map { account ->
            async {
                val url = "https://nyaa.si".toHttpUrl().newBuilder()
                    .addQueryParameter("page", "rss").addQueryParameter("u", account).addQueryParameter("q", query)
                    .build()
                try {
                    val parser = Xml.newPullParser()
                    parser.setInput(StringReader(get(url.toString())))
                    buildSet {
                        while (parser.next() != XmlPullParser.END_DOCUMENT) {
                            if (parser.eventType == XmlPullParser.START_TAG &&
                                parser.name.substringAfter(':') == "infoHash"
                            ) normalizeHash(parser.nextText().trim())?.let { add(it) }
                        }
                    }
                } catch (error: IOException) {
                    Log.w(TAG, "Nyaa feed unavailable for $account", error)
                    emptySet()
                } catch (error: org.xmlpull.v1.XmlPullParserException) {
                    Log.w(TAG, "Invalid Nyaa feed for $account", error)
                    emptySet()
                }
            }
        }.awaitAll().flatten().toSet()
    }

    private fun fallbackQuery(series: Int, title: String, episode: Double, movie: Boolean): String {
        if (movie) return if (series == 16169) "Jujutsu Kaisen 0 2021" else title
        val number = if (episode == episode.toInt().toDouble()) episode.toInt().toString().padStart(2, '0') else episode.toString()
        return when (series) {
            19203 -> "Black Torch S01E$number"
            17954 -> "Blue Lock S02E$number"
            19433 -> "Black Clover S02E$number"
            19079 -> "Bleach Kashin ${episode.toInt() + 40}"
            17303 -> "Attack on Titan The Final Chapters Part ${episode.toInt()}"
            else -> "$title $number"
        }
    }

    private suspend fun search(query: String): List<Listing> {
        val url = origin.toHttpUrl().newBuilder().addPathSegment("search").addQueryParameter("q", query).build()
        return listings(getIndex(url.toString()))
    }

    private suspend fun seriesEpisodeListings(
        series: Int, episode: Double, movie: Boolean, includeBatches: Boolean,
    ): List<Listing> {
        val seriesUrl = "$origin/series/$series"
        val found = mutableListOf<Listing>()
        var matchedSingleEpisode = false
        var page = 1
        repeat(MAX_SERIES_PAGES) {
            val html = getIndex(if (page == 1) seriesUrl else "$seriesUrl?page=$page")
            val pageListings = listings(html, pageSeries = series).filter { it.series == series }
            if (includeBatches && !movie) {
                found += pageListings.filter { batchContains(it.title, episode) }
            }
            val episodes = pageListings.mapNotNull { listing ->
                if (listing.series != series) return@mapNotNull null
                val number = if (movie) episode else episodeInSeriesTitle(series, listing.title)
                number?.let { it to listing }
            }
            val matches = episodes.filter { (number, _) -> number == episode }.map { (_, listing) -> listing }
            found.addAll(matches)
            matchedSingleEpisode = matchedSingleEpisode || matches.isNotEmpty()
            Log.d(TAG, "series=$series episode=$episode page=$page matches=${matches.size}")
            // Uploads can arrive out of order. The oldest episode on this page may continue on the next one.
            val oldestEpisode = episodes.minOfOrNull { it.first }
            if (found.size >= MAX_CANDIDATES || (matchedSingleEpisode && oldestEpisode != episode)) {
                return found
            }
            val next = olderPage.find(html)?.groupValues?.get(1)?.toIntOrNull() ?: return found
            if (next <= page) return found
            page = next
        }
        return found
    }

    private data class SeriesPageInfo(val aniListIds: Set<Int>, val aniDbId: Int?, val title: String)

    private suspend fun seriesPageInfo(series: Int): SeriesPageInfo {
        val html = getIndex("$origin/series/$series")
        val info = seriesInfo.find(html)?.groupValues?.get(1).orEmpty()
        return SeriesPageInfo(
            aniListLink.findAll(info).mapNotNull { it.groupValues[1].toIntOrNull() }.toSet(),
            aniDbLink.find(info)?.groupValues?.get(1)?.toIntOrNull(),
            text(seriesTitleTag.find(html)?.groupValues?.get(1).orEmpty()),
        )
    }

    private suspend fun resolveSeries(
        results: List<Listing>, anilistId: Int, title: String, checked: MutableSet<Int>,
    ): Int? {
        val normalizedTitle = normalize(title)
        // Prefer exact names, but let the series' AniList ID decide when sites use different aliases.
        val candidates = results.sortedByDescending { normalize(it.seriesTitle) == normalizedTitle }
            .map { it.series }.distinct()
        for (series in candidates.filterNot(checked::contains).take(5)) {
            val ids = seriesPageInfo(series).aniListIds
            checked += series
            if (anilistId in ids) return series
        }
        return null
    }

    private suspend fun inspect(candidate: Listing, episode: Double): Release? {
        val detail = get("$origin/view/${candidate.id}")
        val association = seriesEpisode.find(detail)
        if (batchContains(candidate.title, episode)) {
            if (seriesLink.findAll(detail).none { it.groupValues[1].toIntOrNull() == candidate.series }) return null
            return inspectBatch(candidate, detail, episode)
        }
        association ?: return null
        if (association.groupValues[1].toIntOrNull() != candidate.series ||
            association.groupValues[2].toDoubleOrNull() != episode
        ) return null

        // Language evidence must belong to a single video, not another file within a batch.
        val videoPaths = videoFile.findAll(detail).map { it.groupValues[1] }.distinct().toList()
        val path = videoPaths.singleOrNull() ?: return null
        val subtitles = subtitleLink.findAll(detail).any { isLatinSpanish(text(it.groupValues[1])) }
        return inspectFile(candidate, path, subtitles)
    }

    private suspend fun inspectFile(
        candidate: Listing, path: String, subtitles: Boolean = false, fileName: String? = null,
    ): Release? {
        val info = try {
            fileInfo.find(get("$origin$path"))?.groupValues?.get(1).orEmpty()
        } catch (error: IOException) {
            if (!subtitles) throw error
            ""
        }
        // MediaInfo is a preformatted text block inside a div. Preserve its line breaks and
        // section boundaries, decoding HTML entities only in individual track labels.
        val tracks = mediaTracks(info)
        val spanishSubs = subtitles || spanishTextTrack(info)
        val audio = tracks.first.isNotEmpty()
        val subs = subtitles || tracks.second.isNotEmpty()
        Log.d(TAG, "release=${candidate.id} mediaInfo=${info.isNotBlank()} audioLatino=$audio subsLatinos=$subs")
        return if (audio || spanishSubs || subs) Release(
            candidate.title, candidate.magnet, audio, subs,
            tracks.first.filterNotNull().toSet(), tracks.second.filterNotNull().toSet(),
            spanishSubs || subs, fileName,
        ) else null
    }

    private suspend fun inspectBatch(candidate: Listing, detail: String, episode: Double): Release? {
        val exactFile = namedVideoFile.findAll(detail).map { match ->
            match.groupValues[1] to text(match.groupValues[2])
        }.filter { (_, name) -> episodeInTitle(name.substringBeforeLast('.')) == episode }
            .distinct().toList().singleOrNull()
        if (exactFile != null) {
            val (path, name) = exactFile
            val result = try {
                inspectFile(candidate, path, fileName = name)
            } catch (error: IOException) {
                // The file may be indexed before MediaInfo is published.
                if (nyaaRelease.find(detail) == null) throw error
                null
            }
            if (result != null) return result
        }
        val nyaaId = nyaaRelease.find(detail)?.groupValues?.get(1) ?: return null
        val listing = try {
            get("https://nyaa.si/view/$nyaaId")
        } catch (_: IOException) {
            get("https://cache.animetosho.net/nyaasi/view/$nyaaId")
        }
        val name = nyaaFile.findAll(listing).map { text(it.groupValues[1]) }
            .filter { episodeInTitle(it.substringBeforeLast('.')) == episode }
            .distinct().singleOrNull() ?: return null
        val description = nyaaDescription.find(listing)?.groupValues?.get(1)?.let(::text) ?: return null
        val subtitleInfo = description.substringAfter("Subtitles Info:", "")
        val audioInfo = description.substringBefore("Subtitles Info:").substringAfter("Audio Info:", "")
        val latinSubs = isLatinSpanish(subtitleInfo)
        val latinAudio = isLatinSpanish(audioInfo)
        // Some batches document subtitles in a table instead of using an explicit section.
        // Treat that declaration as a hint for SUB only. Media3 still checks the selected MKV.
        val spanishSubs = latinSubs || spanishSubtitleHint.containsMatchIn(description)
        if (!spanishSubs && !latinAudio) return null
        return Release(candidate.title, candidate.magnet, latinAudio, latinSubs, emptySet(), emptySet(), spanishSubs, name)
    }

    private fun listings(html: String, pageSeries: Int? = null): List<Listing> = releaseRow.findAll(html).mapNotNull { row ->
        // Series pages show upload groups here. Search results show the series itself.
        val series = seriesLink.find(row.groupValues[3])
        val seriesId = series?.groupValues?.get(1)?.toIntOrNull() ?: pageSeries ?: return@mapNotNull null
        val magnet = magnetLink.find(row.groupValues[3]) ?: return@mapNotNull null
        val hash = normalizeHash(magnet.groupValues[1]) ?: return@mapNotNull null
        Listing(
            row.groupValues[1].toInt(),
            text(row.groupValues[2]),
            seriesId,
            series?.groupValues?.get(2)?.let(::text).orEmpty(),
            "magnet:?xt=urn:btih:$hash" + text(magnet.groupValues[2]),
        )
    }.toList()

    private suspend fun getIndex(url: String): String = try {
        get(url)
    } catch (_: InterruptedIOException) {
        Log.i(TAG, "Index timed out; retrying")
        delay(500)
        try {
            get(url)
        } catch (error: InterruptedIOException) {
            throw IOException("AnimeTosho tardó demasiado en responder. Vuelve a intentar la búsqueda.", error)
        }
    }

    internal suspend fun get(
        url: String,
        provider: String = "AnimeTosho",
        httpClient: OkHttpClient = client,
    ): String = suspendCancellableCoroutine { continuation ->
        val request = Request.Builder().url(url).header("User-Agent", "AniZen/$provider").build()
        val call = httpClient.newCall(request)
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                continuation.resumeWithException(e)
            }

            override fun onResponse(call: Call, response: Response) {
                val html = try {
                    response.use {
                        if (!it.isSuccessful) throw TorrentLookupHttpException(it.code, provider)
                        it.peekBody(2L * 1024 * 1024).string()
                    }
                } catch (error: IOException) {
                    continuation.resumeWithException(error)
                    return
                }
                continuation.resume(html)
            }
        })
    }

    companion object {
        private const val TAG = "AniZenAnimeTosho"
        private const val MAX_SERIES_PAGES = 4
        private const val MAX_CANDIDATES = 16
        private const val origin = "https://animetosho.net"
        private val resolvedSeries = LruCache<Int, Int>(128)
        @OptIn(ExperimentalCoroutinesApi::class)
        private val lookupDispatcher = Dispatchers.IO.limitedParallelism(3)
        private val client = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
            .dispatcher(Dispatcher().apply { maxRequests = 3 })
            .callTimeout(10, TimeUnit.SECONDS).build()

        // Verified against the series records and their links to AniList, independent of release names.
        private val verifiedSeries = mapOf(
            19 to 1539, // Monster (2004)
            183231 to 18936, // Rilakkuma
            178083 to 18693, // Tokyo Revengers: Santen Sensou Hen
            195604 to 19433, // Black Clover 2nd Season
            163146 to 17954, // Blue Lock VS. U-20 JAPAN
            131573 to 16169, // Jujutsu Kaisen 0
            131681 to 16177, // Attack on Titan Final Season Part 2
            146984 to 17303, // The Final Chapters, special 1 (episode 1 in AniDB)
        )
        private val nyaaGroups = listOf("Judas", "Erai-raws", "DKB0512", "varyg1001")
        private const val BASE32 = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"
        private const val HEX = "0123456789abcdef"
        private val preferredGroup = Regex(
            """^\s*\[(?:ToonsHub|Judas|Erai-raws|VARYG)]|-(?:ToonsHub|Judas|Erai-raws|VARYG)(?=\s*(?:[\[(]|\.(?:mkv|mp4|webm)\b|$))""",
            RegexOption.IGNORE_CASE,
        )

        private fun isPreferredGroup(title: String): Boolean = preferredGroup.containsMatchIn(title)
        private val releaseRow = Regex("""(?s)<div class="link"><a href="/view/(\d+)"[^>]*>(.*?)</a></div>(.*?)(?=<div class="link"><a href="/view/|\z)""")
        private val olderPage = Regex("""href="\?page=(\d+)"[^>]*>\s*Older Entries\b""", RegexOption.IGNORE_CASE)
        private val seriesLink = Regex("""<a href="/series/(\d+)"[^>]*>([^<]+)</a>""")
        private val seriesInfo = Regex("""(?s)<table class="series_info"[^>]*>(.*?)</table>""")
        private val seriesTitleTag = Regex("""(?is)<title>\s*(.*?)\s*::\s*Anime Tosho\s*</title>""")
        private val aniDbLink = Regex("""href="https://anidb\.net/anime/(\d+)"""")
        private val aniListLink = Regex("""href="https://anilist\.co/anime/(\d+)(?:/[^"]*)?"""")
        private val magnetLink = Regex(
            """href="magnet:\?xt=urn:btih:([a-f0-9]{40}|[a-z2-7]{32})((?:&amp;[^"]*)?)"""",
            RegexOption.IGNORE_CASE,
        )
        private val seriesEpisode = Regex(
            """<a href="/series/(\d+)"[^>]*>[^<]+</a>\s*-\s*<a href="/episode/\d+"[^>]*>\s*(\d+(?:\.\d+)?)(?:\s*,[^<]*)?\s*</a>""",
        )
        private val videoFile = Regex("""href="(/file/[^"/?#]+-(?:mkv|mp4|webm|m4v)\.\d+)"""", RegexOption.IGNORE_CASE)
        private val subtitleLink = Regex("""<a href="/download/\d+/subs/file/\d+"[^>]*>([^<]+)</a>""")
        private val fileInfo = Regex("""(?s)<div class="additional_info_text"[^>]*>(.*?)</div>""")
        private val seasonEpisode = Regex("""(?i)\bS(?!0+E)\d+\s*E(\d+(?:\.\d+)?)\b""")
        private val absoluteEpisode = Regex("""(?i)\bE(\d+)\b""")
        private val dashEpisode = Regex("""\s-\s*(\d+(?:\.\d+)?)(?:v\d+)?(?=\s|\[|\(|$)""", RegexOption.IGNORE_CASE)
        private val episodeRange = Regex("""(?i)\d\s*(?:-|–|~)\s*E?\d""")
        private val batchRange = Regex(
            """(?i)(?<![\p{L}\p{N}])(?:(?<=\[)|(?<= - )|(?=S\d{1,2}E|\d{1,4}[~–-]))(?:S\d{1,2}E)?(\d{1,4})\s*[~–-]\s*E?(\d{1,4})(?![\p{L}\p{N}])""",
        )
        private val batchMarker = Regex("""(?i)\b(?:batch|complete|season\s+\d{1,2}|S\d{1,2}(?!\d|\s*E\d))\b""")
        private val namedVideoFile = Regex(
            """(?is)<a href="(/file/[^"/?#]+-(?:mkv|mp4|webm|m4v)\.\d+)"[^>]*>(.*?)</a>""",
        )
        private val spanishSubtitleHint = Regex("""(?im)(?:\b(?:spanish|español|castellano)\b[^\r\n]{0,60}\b(?:ASS|SRT|PGS|VobSub)\b|^.*\b(?:subtitles?|subtítulos?)\b[^\r\n]{0,80}\b(?:Spanish|Español|Castellano)\b)""")
        private val namedSeason = Regex("""(?i)\bS(\d{1,2})E\d+""")
        private val seasonSuffix = Regex("""(?i)\b(\d{1,2})(?:st|nd|rd|th)\s+season\b|\bseason\s+(\d{1,2})\b""")
        private val nyaaDownloadId = Regex("""https://nyaa\.si/download/(\d+)\.torrent""")
        private val nyaaTrackDeclaration = Regex(
            """(?im)^[ \t]*(?:[-*][ \t]+)?[\x60*]*(audios?|subtitles?|subtítulos?)(?:[ \t]+info|[ \t]+\(\d+\))?[\x60*]*:[\x60*]*[ \t]*([^\r\n]+)""",
        )

        internal fun nyaaLanguageLines(description: String): Pair<String, String> {
            val (audio, subtitles) = nyaaTrackDeclaration.findAll(description)
                .partition { it.groupValues[1].startsWith("audio", ignoreCase = true) }
            return audio.joinToString(" ") { it.groupValues[2] } to
                subtitles.joinToString(" ") { it.groupValues[2] }
        }

        private val japaneseLabel = Regex("""(?i)\b(?:japanese|jpn|japonés)\b""")
        private val spanishLabel = Regex("""(?i)\b(?:spanish|español|castellano)\b""")
        private val nyaaLatinTag = Regex("""(?i)\b(?:spanish|español)\s*\[\s*(?:LAT|LATAM)\s*]""")
        private val groupPrefix = Regex("""^\s*\[[^]]+]\s*""")
        private val mediaSuffix = Regex("""\s*[\[(](?=[^\])]*(?:\d{3,4}p|HEVC|x26[45]|WEB|BluRay|BD\b))""", RegexOption.IGNORE_CASE)

        internal fun nyaaMatches(
            release: String,
            aliases: List<String>,
            episode: Double,
            movie: Boolean,
            expectedSeason: Int?,
        ): Boolean {
            val title = groupPrefix.replaceFirst(release, "")
            val clean = mediaSuffix.split(title, limit = 2).first().trim()
            val names = aliases.map { normalize(seasonSuffix.replace(it, "")) }.filter(String::isNotBlank)
            if (movie) {
                val normalized = normalize(clean)
                return names.any { normalized == it || normalized.matches(Regex("""${Regex.escape(it)} (?:19|20)\d{2}""")) ||
                    normalized.matches(Regex(""".+ movie \d{1,2} ${Regex.escape(it)}(?: (?:19|20)\d{2})?"""))
                }
            }
            if (episodeInTitle(clean) != episode) return false
            val season = namedSeason.find(clean)?.groupValues?.get(1)?.toIntOrNull()
            if (expectedSeason != null && season != expectedSeason) return false
            if (expectedSeason == null && season != null && season != 1) return false
            val marker = seasonEpisode.find(clean) ?: dashEpisode.find(clean) ?: absoluteEpisode.find(clean) ?: return false
            return normalize(clean.substring(0, marker.range.first)) in names
        }

        private val nyaaRelease = Regex("""href="https://nyaa\.si/view/(\d+)"""")
        private val nyaaFile = Regex("""<i class="fa fa-file"></i>([^<]+\.(?:mkv|mp4))\s*<span class="file-size">""", RegexOption.IGNORE_CASE)
        private val nyaaDescription = Regex("""(?s)id="torrent-description"[^>]*>(.*?)</div>""")
        private val trackHeader = Regex("""(?m)^[ \t]*(Audio|Text)(?: #\d+)?[ \t]*\r?$""")
        private val trackLabel = Regex("""(?m)^\s*(?:Title|Language)\s*:\s*([^\r\n]+)""")
        private val trackId = Regex("""(?m)^ID[ \t]*:[ \t]*(\d+)[ \t]*\r?$""")
        private val latinSpanish = Regex("""\b(?:es[-_ ]419|es[-_ ]mx|(?:spanish|espanol)[ _(-]+(?:latino(?:americano)?|latin[ _-]+american?|latam|mexico)|latin[ _-]+american[ _-]+spanish)\b""")
        private val spanishLanguage = Regex("""(?im)^Language[ \t]*:[ \t]*(?:Spanish|Español|spa|es)[ \t]*\r?$""")
        private val latinRegion = Regex("""(?i)^\s*(?:latin[ _-]+american?|latino(?:americano)?|latam)(?:\s*\[[^\]]+\]|\s*\([^)]+\))*\s*$""")

        private fun text(html: String): String =
            Html.fromHtml(html.replace("\n", "<br>"), Html.FROM_HTML_MODE_COMPACT).toString().trim()

        private fun normalize(value: String): String = Normalizer.normalize(value, Normalizer.Form.NFD)
            .lowercase().replace(Regex("""\p{M}+"""), "").replace(Regex("""[^\p{L}\p{N}]+"""), " ").trim()

        private fun batchContains(title: String, episode: Double): Boolean {
            val range = batchRange.find(title)
            if (range != null) return episode in range.groupValues[1].toDouble()..range.groupValues[2].toDouble()
            return batchMarker.containsMatchIn(title) && episodeInTitle(title) == null
        }

        private fun episodeInTitle(title: String): Double? {
            if (episodeRange.containsMatchIn(title) || Regex("""(?i)\bS0+E""").containsMatchIn(title)) return null
            return (seasonEpisode.find(title) ?: dashEpisode.find(title) ?: absoluteEpisode.find(title))
                ?.groupValues?.get(1)?.toDoubleOrNull()
        }

        internal fun episodeInSeriesTitle(series: Int, title: String): Double? {
            if (series == 17303) {
                // Episode numbers in the TV cut and the original two specials differ.
                val tv = seasonEpisode.find(title)?.groupValues?.get(1)?.toIntOrNull()
                return when (tv) {
                    29 -> 1.0
                    30 -> if (episodeRange.containsMatchIn(title)) null else 2.0
                    else -> when (absoluteEpisode.find(title)?.groupValues?.get(1)) {
                        "88" -> 1.0
                        "89" -> 2.0
                        else -> episodeInTitle(title)
                    }
                }
            }
            val number = episodeInTitle(title) ?: return null
            return when {
                series == 16177 && number in 17.0..28.0 -> number - 16
                series == 16177 && number in 76.0..87.0 -> number - 75
                series == 19079 && number in 41.0..50.0 -> number - 40
                else -> number
            }
        }

        private fun normalizeHash(raw: String): String? {
            if (raw.length == 40 && raw.all { it.lowercaseChar() in HEX }) return raw.lowercase()
            if (raw.length != 32) return null
            return buildString(40) {
                var buffer = 0
                var bits = 0
                for (symbol in raw) {
                    val index = BASE32.indexOf(symbol.uppercaseChar())
                    if (index < 0) return null
                    buffer = (buffer shl 5) or index
                    bits += 5
                    if (bits >= 8) {
                        bits -= 8
                        val byte = (buffer shr bits) and 0xff
                        append(HEX[byte shr 4])
                        append(HEX[byte and 15])
                    }
                }
            }
        }

        internal fun isLatinSpanish(label: String): Boolean = nyaaLatinTag.containsMatchIn(label) || latinSpanish.containsMatchIn(
            Normalizer.normalize(label, Normalizer.Form.NFD).lowercase()
                .replace('_', ' ').replace(Regex("""\p{M}+"""), ""),
        )

        internal fun isLatinRegion(label: String): Boolean = latinRegion.matches(label)

        private fun spanishTextTrack(info: String): Boolean {
            val headers = trackHeader.findAll(info).toList()
            return headers.withIndex().any { (index, header) ->
                header.groupValues[1] == "Text" && spanishLanguage.containsMatchIn(
                    info.substring(header.range.last + 1, headers.getOrNull(index + 1)?.range?.first ?: info.length),
                )
            }
        }

        internal fun mediaTracks(info: String): Pair<List<String?>, List<String?>> {
            val audio = mutableListOf<String?>()
            val subtitles = mutableListOf<String?>()
            val headers = trackHeader.findAll(info).toList()
            for ((index, header) in headers.withIndex()) {
                val block = info.substring(header.range.last + 1, headers.getOrNull(index + 1)?.range?.first ?: info.length)
                val labels = trackLabel.findAll(block).map { text(it.groupValues[1]) }.toList()
                if (labels.any(::isLatinSpanish) || (spanishLanguage.containsMatchIn(block) && labels.any(::isLatinRegion))) {
                    val id = trackId.find(block)?.groupValues?.get(1)
                    if (header.groupValues[1] == "Audio") audio.add(id) else subtitles.add(id)
                }
            }
            return audio to subtitles
        }
    }
}

