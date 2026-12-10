package com.anirin.data.remote

import android.content.Context
import com.anirin.BuildConfig
import java.io.File
import android.net.Uri
import android.media.MediaCodecList
import android.media.MediaCodecInfo.CodecProfileLevel
import android.os.Build
import android.util.LruCache
import com.anirin.data.model.Media
import com.anirin.data.model.SourcesResult
import com.anirin.data.model.StreamItem
import com.anirin.playback.ANIMETOSHO_SCHEME
import com.anirin.ui.torrent.AnimeToshoSource
import com.anirin.ui.torrent.TsukiHimeSource
import java.util.concurrent.TimeUnit
import okhttp3.Dispatcher
import okhttp3.OkHttpClient

internal class AnimeToshoProvider(
    private val context: Context,
    private val providerId: String = "animetosho",
    lookupClient: OkHttpClient? = null,
) {
    private val source = AnimeToshoSource()
    private val tsukiHime by lazy {
        val client = requireNotNull(lookupClient).newBuilder()
            .dispatcher(Dispatcher().apply { maxRequests = 4 })
            .callTimeout(8, TimeUnit.SECONDS)
            .build()
        TsukiHimeSource { source.get(it, "TsukiHime", client) }
    }

    suspend fun availability(media: Media, count: Int): EpisodeAvailability {
        if (!isSupported(context) || media.isAdult == true) return EpisodeAvailability.counts(0, 0)
        val exists = if (providerId == "tsukihime") tsukiHime.animeId(media.id) != null
        else source.hasCatalogEntry(media.id, media.title.romajiPreferred, aliases(media))
        if (!exists) return EpisodeAvailability.counts(0, 0)
        // The series index has no language coverage table. Each requested episode is
        // checked in sources() before a release is offered to the player.
        val aired = media.airedEpisodes ?: count
        return EpisodeAvailability.counts(aired, aired)
    }

    suspend fun sources(media: Media, audio: String, episode: Int): SourcesResult {
        check(isSupported(context)) { "El motor torrent no está disponible para la arquitectura del dispositivo" }
        val releases = if (providerId == "tsukihime") tsukiHime.find(media.id, episode, audio == "dub") else source.find(
            media.id, media.title.romajiPreferred, episode.toDouble(), media.format == "MOVIE", audio, aliases(media),
        ) { _, _ -> }
        val ranked = releases.sortedWith(
            compareByDescending<AnimeToshoSource.Release> { it.subsLatinos }
                .thenByDescending { codecRank(it.title) }
                .thenByDescending { startupResults.get(startupKey(author(it.title), publicationCodecLabel(it.title))) ?: 0 }
                .thenByDescending { resolution(it.title) },
        ).distinctBy { it.magnet.substringBefore('&') to it.fileName }
        val labels = animeToshoPublicationLabels(ranked.map { author(it.title) to it.title })
        return SourcesResult(ranked.mapIndexed { index, release ->
            val uri = Uri.Builder().scheme(ANIMETOSHO_SCHEME).authority("release").appendPath("episode.mkv")
                .appendQueryParameter("magnet", release.magnet)
                .appendQueryParameter("audio", audio)
                .appendQueryParameter("author", author(release.title))
                .apply { publicationCodecLabel(release.title)?.let { appendQueryParameter("codec", it) } }
                .appendQueryParameter("latinText", release.subsLatinos.toString())
                .apply { if (!supportsAutomaticPlayback(release.title)) appendQueryParameter("manualOnly", "1") }
                .appendQueryParameter("audioIds", release.audioTrackIds.joinToString(","))
                .appendQueryParameter("textIds", release.subtitleTrackIds.joinToString(","))
                .apply { release.fileName?.let { appendQueryParameter("file", it) } }
                .build()
            StreamItem(uri.toString(), "torrent", labels[index], if (audio == "dub") "Spanish" else "Japanese",
                null, index == 0, null, null)
        }, emptyList(), null, null)
    }

    private fun aliases(media: Media): List<String> =
        listOfNotNull(media.title.english, media.title.userPreferred, media.title.native)

    private fun author(title: String): String =
        namedAuthor.find(title)?.value ?: leadingGroup.find(title)?.groupValues?.get(1) ?: title

    private fun resolution(title: String): Int = animeToshoResolution(title)?.first ?: 0

    private fun codecRank(title: String): Int = if (supportsAutomaticPlayback(title)) 1 else -1

    private fun supportsAutomaticPlayback(title: String): Boolean {
        if (Build.VERSION.SDK_INT < 29) return true
        val codec = animeToshoCodec(title)
        val mime = when (codec) {
            "AV1" -> "video/av01"
            "HEVC" -> "video/hevc"
            "H.264" -> "video/avc"
            "VP9" -> "video/x-vnd.on2.vp9"
            else -> return true
        }
        val height = resolution(title)
        val hardware = hardwareDecoders ?: return true
        return hardware.any { decoder ->
            runCatching {
                val caps = decoder.getCapabilitiesForType(mime).videoCapabilities
                val supportsProfile = !isH264TenBit(title) ||
                    decoder.getCapabilitiesForType(mime).profileLevels.any { it.profile == CodecProfileLevel.AVCProfileHigh10 }
                supportsProfile && (height < 2160 || caps?.isSizeSupported(height * 16 / 9, height) == true)
            }.getOrDefault(false)
        }
    }

    companion object {
        private val startupResults = LruCache<String, Int>(32)
        private val hardwareDecoders by lazy {
            runCatching {
                MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
                    .filter { !it.isEncoder && it.isHardwareAccelerated }
            }.getOrNull()
        }

        private fun startupKey(author: String, codec: String?): String =
            "${author.lowercase()}|${codec.orEmpty()}"

        @Synchronized
        fun recordStartup(mediaId: String, elapsedMs: Long?) {
            val uri = Uri.parse(mediaId)
            if (uri.scheme != ANIMETOSHO_SCHEME) return
            val author = uri.getQueryParameter("author") ?: return
            val key = startupKey(author, uri.getQueryParameter("codec"))
            val change = if (elapsedMs == null) -2 else if (elapsedMs <= 15_000L) 2 else 1
            startupResults.put(key, ((startupResults.get(key) ?: 0) + change).coerceIn(-6, 6))
        }

        fun isSupported(context: Context): Boolean {
            if (Build.VERSION.SDK_INT < 26) return false
            if (android.os.Process.is64Bit()) return "arm64-v8a" in Build.SUPPORTED_64_BIT_ABIS
            return BuildConfig.FLAVOR == "tv" &&
                "armeabi-v7a" in Build.SUPPORTED_32_BIT_ABIS &&
                File(context.applicationInfo.nativeLibraryDir, "libengine.so").isFile
        }
        private val namedAuthor = Regex("""(?i)\b(ToonsHub|Erai-raws|Judas|VARYG|DKB|Tsundere-Raws|Feibanyama)\b""")
        private val leadingGroup = Regex("""^\s*\[([^\]]+)]""")
    }
}

private val publicationResolution = Regex("""(?i)\b(4320|2160|1440|1080|720|540|480|360)p\b|\b(8|4)k\b""")
private val publicationCodec = mapOf(
    "AV1" to Regex("""(?i)\b(?:av1|av01)\b"""),
    "HEVC" to Regex("""(?i)\b(?:hevc|x265|h[. ]?265)\b"""),
    "H.264" to Regex("""(?i)\b(?:avc|x264|h[. ]?264|hi10p?)\b"""),
    "VP9" to Regex("""(?i)\bvp9\b"""),
)

internal fun animeToshoResolution(title: String): Pair<Int, String>? {
    val tag = publicationResolution.find(title) ?: return null
    val height = tag.groupValues[1].toIntOrNull() ?: when (tag.groupValues[2]) {
        "8" -> 4320
        "4" -> 2160
        else -> return null
    }
    val label = when (height) {
        4320 -> "8K (4320p)"
        2160 -> "4K (2160p)"
        else -> "${height}p"
    }
    return height to label
}

internal fun animeToshoCodec(title: String): String? =
    publicationCodec.entries.firstOrNull { (_, pattern) -> pattern.containsMatchIn(title) }?.key

private val tenBitTag = Regex("""(?i)\b(?:hi10p?|high[ ._-]*10|10[ ._-]*bits?)\b""")

internal fun isH264TenBit(title: String): Boolean = animeToshoCodec(title) == "H.264" && tenBitTag.containsMatchIn(title)

private fun publicationCodecLabel(title: String): String? =
    if (isH264TenBit(title)) "H.264 10 bits" else animeToshoCodec(title)

internal fun animeToshoPublicationLabels(publications: List<Pair<String, String>>): List<String> {
    val labels = publications.map { (author, title) ->
        listOfNotNull(author, animeToshoResolution(title)?.second, publicationCodecLabel(title)).joinToString(" · ")
    }
    val counts = labels.groupingBy(String::lowercase).eachCount()
    val seen = mutableMapOf<String, Int>()
    return labels.map { label ->
        val key = label.lowercase()
        if (counts.getValue(key) == 1) label else "$label · ${seen.merge(key, 1, Int::plus)}"
    }
}
