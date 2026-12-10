package com.anirin.ui.torrent

import android.util.LruCache
import com.anirin.ui.rethrowIfCancellation
import java.io.IOException
import java.net.URI
import java.net.URLEncoder
import org.json.JSONArray
import org.json.JSONObject
import kotlinx.coroutines.async
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull

/** Resolves AniList IDs without guessing a season from its name. */
internal class TsukiHimeSource(private val get: suspend (String) -> String) {
    private val animeIds = LruCache<Int, Int>(128)

    suspend fun animeId(anilistId: Int): Int? {
        animeIds.get(anilistId)?.let { return it }
        val anime = try {
            JSONObject(get("$API/v1/animes/anilist/$anilistId"))
        } catch (error: TorrentLookupHttpException) {
            if (error.statusCode == 404) return null
            throw error
        }
        return anime.optInt("id").takeIf { it > 0 && anime.optInt("anilist") == anilistId }
            ?.also { animeIds.put(anilistId, it) }
    }

    suspend fun find(anilistId: Int, episode: Int, dubbed: Boolean): List<AnimeToshoSource.Release> = coroutineScope {
        val id = animeId(anilistId) ?: return@coroutineScope emptyList()
        val feed = async(start = CoroutineStart.LAZY) {
            runCatching { get("$API/feed/rss2?anime_id=$id&limit=100&magnet_only=1") }
                .onFailure { it.rethrowIfCancellation() }
                .getOrNull()?.let(::feedMagnets).orEmpty()
        }
        val result = try {
            JSONObject(get("$API/v1/animes/$id/episodes/$episode?limit=100"))
        } catch (error: TorrentLookupHttpException) {
            if (error.statusCode == 404) {
                feed.cancel()
                return@coroutineScope emptyList()
            }
            throw error
        }
        val releases = (result.optJSONArray("results") ?: throw IOException("TsukiHime devolvió una lista de publicaciones inválida."))
            .objects()
            .filter { !it.optBoolean("is_adult") && it.optInt("is_adult") == 0 && it.optInt("episode_no") in setOf(0, episode) }
            .filter { accepts(it, dubbed) && it.optLong("id") > 0 }
            .sortedByDescending { it.optJSONArray("sublangs").languages().any(AnimeToshoSource::isLatinSpanish) }
            .take(12)
        if (releases.isEmpty()) {
            feed.cancel()
            return@coroutineScope emptyList()
        }
        releases.chunked(4).flatMap { batch ->
            batch.map { entry ->
                async {
                    runCatching { inspect(entry, episode, dubbed) { hash -> feed.await()[hash] } }
                        .onFailure { it.rethrowIfCancellation() }
                }
            }.awaitAll()
        }.let { checks ->
            feed.cancel()
            checks.mapNotNull { it.getOrNull() }.ifEmpty {
                checks.firstNotNullOfOrNull { it.exceptionOrNull() }?.let { throw it }
                emptyList()
            }
        }
    }

    private suspend fun inspect(
        entry: JSONObject, episode: Int, dubbed: Boolean, feedMagnet: suspend (String) -> String?,
    ): AnimeToshoSource.Release? {
        val hash = entry.optString("btih").lowercase().takeIf(BTIH::matches) ?: return null
        val detail = JSONObject(get("$API/v1/torrents/${entry.optLong("id")}"))
        if (!detail.optString("btih").equals(hash, ignoreCase = true)) return null
        val videos = detail.optJSONArray("files").objects().filter {
            it.optString("filename").substringAfterLast('.').lowercase() in VIDEO_EXTENSIONS
        }
        val file = if (detail.optInt("episode_no") == episode && videos.size == 1) {
            videos.single()
        } else {
            val series = detail.optJSONObject("anime")?.optInt("anidb") ?: 0
            videos.singleOrNull {
                val name = it.optString("filename").substringAfterLast('/').substringBeforeLast('.')
                AnimeToshoSource.episodeInSeriesTitle(series, name) == episode.toDouble()
            }
        } ?: return null
        if (!accepts(file, dubbed)) return null
        val latinSubtitles = file.optJSONArray("sublangs").languages().any(AnimeToshoSource::isLatinSpanish)
        val tracks = if (latinSubtitles && file.optLong("id") > 0) {
            withTimeoutOrNull(1_800L) {
                runCatching {
                    val metadata = JSONObject(get("$API/v1/torrents/${entry.optLong("id")}/file/${file.optLong("id")}"))
                    AnimeToshoSource.mediaTracks(metadata.optString("mediainfo"))
                }.onFailure { it.rethrowIfCancellation() }.getOrNull()
            }
        } else null
        val trackers = detail.optJSONArray("trackers").objects()
            .map { it.optString("url").trim() }
            .filter { url ->
                val tracker = runCatching { URI(url) }.getOrNull()
                tracker?.host != null && tracker.scheme.lowercase() in TRACKER_SCHEMES
            }.distinct().take(12)
        val magnet = "magnet:?xt=urn:btih:$hash"
        return AnimeToshoSource.Release(
            title = entry.optString("name").ifBlank { file.optString("filename") },
            magnet = if (trackers.isEmpty()) feedMagnet(hash) ?: magnet else trackers.joinToString(
                separator = "", prefix = magnet,
            ) { "&tr=${URLEncoder.encode(it, "UTF-8")}" },
            audioLatino = file.optJSONArray("audiolangs").languages().any(AnimeToshoSource::isLatinSpanish),
            subsLatinos = latinSubtitles,
            audioTrackIds = tracks?.first?.filterNotNull()?.toSet().orEmpty(),
            subtitleTrackIds = tracks?.second?.filterNotNull()?.toSet().orEmpty(),
            spanishSubtitles = true,
            fileName = file.optString("filename").substringAfterLast('/'),
        )
    }

    private fun accepts(item: JSONObject, dubbed: Boolean): Boolean {
        val audio = item.optJSONArray("audiolangs").languages()
        val subs = item.optJSONArray("sublangs").languages()
        return if (dubbed) {
            audio.any(AnimeToshoSource::isLatinSpanish) && subs.any(AnimeToshoSource::isLatinSpanish)
        } else {
            audio.any { it == "ja" || it == "jpn" } &&
                subs.any { it == "es" || it == "spa" || it.startsWith("es-") || AnimeToshoSource.isLatinSpanish(it) }
        }
    }

    private fun JSONArray?.objects(): List<JSONObject> =
        if (this == null) emptyList() else (0 until length()).mapNotNull(::optJSONObject)

    private fun JSONArray?.languages(): List<String> =
        if (this == null) emptyList() else (0 until length()).map { optString(it).lowercase() }

    private fun feedMagnets(xml: String): Map<String, String> = MAGNET.findAll(xml).associate { match ->
        match.groupValues[1].lowercase() to match.value.replace("&amp;", "&")
    }

    private companion object {
        const val API = "https://api.tsukihime.org"
        val BTIH = Regex("[a-f0-9]{40}")
        val MAGNET = Regex("""(?i)magnet:\?xt=urn:btih:([a-f0-9]{40})[^"'<\s]*""")
        val VIDEO_EXTENSIONS = setOf("mkv", "mp4", "m4v", "webm", "avi", "ts")
        val TRACKER_SCHEMES = setOf("udp", "http", "https")
    }
}
