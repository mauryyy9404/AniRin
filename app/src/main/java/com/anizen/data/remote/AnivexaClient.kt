package com.anizen.data.remote

import com.anizen.diagnostics.ProviderPlaybackReport

import android.os.SystemClock
import android.app.ActivityManager
import android.content.Context
import com.anizen.data.ProviderCatalog
import com.anizen.data.model.EpisodeItem
import com.anizen.data.model.EpisodeMetadata
import com.anizen.data.model.EpisodesResult
import com.anizen.data.model.Media
import com.anizen.data.model.ProviderData
import com.anizen.data.model.SkipTimes
import com.anizen.data.model.SourcesResult
import com.anizen.data.model.StreamItem
import com.anizen.data.model.SubtitleItem
import com.anizen.util.cached
import kotlinx.serialization.builtins.ListSerializer
import com.anizen.diagnostics.DiagnosticsLog
import java.io.IOException
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Collections
import java.util.LinkedHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okio.ByteString.Companion.decodeBase64

/** MegaPlay paths carry the episode's hash then the encode's: `/{episode}/{encode}/master.m3u8`. */
private val MEGAPLAY_ENCODE_TAG = Regex("""/([0-9a-f]{32})(?=/)""")

/**
 * The source route as MegaPlay's own client script spells it, and any suffixed successor.
 *
 * The literal is anchored to its opening quote but not its closing one: today the script assigns
 * whole routes (`var E="stream/getSources",C="stream/getSourcesNew"`), but a script that built the
 * URL inline as `"stream/getSources?id="+n` would otherwise name a route this never found.
 */
private val MEGAPLAY_SOURCE_ROUTE = Regex("""["'](stream/getSources[\w/-]*)""", RegexOption.IGNORE_CASE)

private val HTML_SCRIPT_SRC = Regex("""<script\b[^>]*\bsrc=["']([^"']+)["']""", RegexOption.IGNORE_CASE)

/** 2Dhive names its BabaStream servers by their embed URL; the host moves, the shape does not. */
private val BABASTREAM_EMBED = Regex("""babastream\.[^/]+/embed/""", RegexOption.IGNORE_CASE)

/**
 * Every `getSources` route [script] knows about, most specific first.
 *
 * MegaPlay does not replace this route when it changes how the answer is encoded, it *adds* one and
 * leaves the old name serving something else. On 2026-09-09 the original `stream/getSources` stopped
 * returning a `sources` object at all — only an encrypted `enc` blob — while `stream/getSourcesNew`,
 * which the same script had been shipping alongside it, still answered in the clear. Every AniKoto
 * play in the app had quietly fallen back to the embed WebView in the meantime, because the one
 * route we knew about was hardcoded here.
 *
 * Eight days later the newer route went the same way, so today both answer `enc` and the reading
 * below is no longer what keeps AniKoto playable on its own — see [MEGAPLAY_ENC_KEY]. It is still
 * worth doing: a route that answers in the clear costs no key, and the next route MegaPlay adds is
 * found here rather than guessed.
 *
 * So the route is read back out of the page's own script rather than written down. Ordering is
 * longest-first because a successor is the old name plus a suffix, which puts the newest route in
 * front; it is only a running order, though. Which route is actually live is decided by asking, in
 * [AnivexaClient.megaPlaySources] — the first one that answers with a playable file wins, so
 * guessing wrong here costs a request rather than the provider.
 */
internal fun megaPlaySourceRoutes(script: String): List<String> = MEGAPLAY_SOURCE_ROUTE.findAll(script)
    .map { it.groupValues[1] }
    .distinct()
    .sortedWith(compareByDescending<String> { it.length }.thenBy { it })
    .toList()

/**
 * The scripts on a MegaPlay embed page that might name its source routes, likeliest first.
 *
 * Only same-origin scripts: the page also pulls jQuery and an HLS build off public CDNs, and those
 * can neither carry MegaPlay's routes nor be worth a request. `newclient` leads because that is the
 * file the routes have lived in, but it is a preference and not a requirement, so a rename costs at
 * most the two extra fetches [AnivexaClient.MEGAPLAY_SCRIPT_LOOKUPS] allows.
 */
internal fun megaPlayClientScripts(pageHtml: String, embedUrl: String): List<String> {
    val origin = runCatching { URI(embedUrl).let { "${it.scheme}://${it.authority}" } }.getOrNull()
    return HTML_SCRIPT_SRC.findAll(pageHtml)
        .map { NativeProviderParsers.absoluteUrl(embedUrl, it.groupValues[1]) }
        .filter { origin == null || it.startsWith("$origin/") }
        .distinct()
        .sortedByDescending { it.contains("newclient", ignoreCase = true) }
        .toList()
}

/**
 * The half of the cipher over MegaPlay's `enc` blob, as its own `newclient.min.js` spells them.
 *
 * On 2026-09-17 the rotation described above went one step further: `stream/getSources` *and*
 * `stream/getSourcesNew` both stopped carrying a `sources` object, answering only
 * `{tracks, t, intro, outro, server, enc}` — byte-identical bodies, verified 5/5 across AniList and
 * MAL id forms, sub and dub. Reading the route out of the script no longer rescues anything when
 * every route says the same thing, so decrypting is the only way left to a manifest.
 *
 * Pinned rather than discovered, unlike [megaPlaySourceRoutes]. A route costs one regex over a
 * script already in hand; recovering these costs a brute force — every string literal ≤32 bytes in
 * the script as a key against every 16-byte literal as an IV, which lands 52 hits out of 1120
 * pairs. That is not a price to pay on a resolve, and it is not a price to pay on a television box
 * at all. [AnivexaClient.megaPlaySourceFile] writes a diagnostics line when the decrypt misses, so
 * the next rotation arrives as a log entry rather than as another silent demotion to the embed.
 */
private const val MEGAPLAY_ENC_KEY = "i?LMTAx0Q6,:}50U"
private const val MEGAPLAY_ENC_IV = "W0;27ToaUpl_P%'c"

/**
 * MegaPlay's `enc` blob as the JSON it hides, or null when it is not this cipher.
 *
 * AES-256-CBC over base64url. The key is the literal above widened to 32 bytes with zeros — the
 * script does that rather than hashing it, which is what makes this AES-256 and not AES-128.
 */
internal fun megaPlayDecryptSources(enc: String): String? = runCatching {
    // An empty payload decrypts to an empty string rather than throwing, which would be a "success"
    // naming no file at all.
    val ciphertext = enc.decodeBase64()?.toByteArray()?.takeIf { it.isNotEmpty() } ?: return null
    val keyBytes = MEGAPLAY_ENC_KEY.toByteArray(Charsets.UTF_8)
    val key = ByteArray(32)
    keyBytes.copyInto(key, endIndex = minOf(key.size, keyBytes.size))
    val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
    cipher.init(
        Cipher.DECRYPT_MODE,
        SecretKeySpec(key, "AES"),
        IvParameterSpec(MEGAPLAY_ENC_IV.toByteArray(Charsets.UTF_8)),
    )
    String(cipher.doFinal(ciphertext), Charsets.UTF_8)
}.getOrNull()

/**
 * The single-rendition playlist that sits beside a MegaPlay `master.m3u8`, or null for a URL that
 * is not shaped like one.
 *
 * The master was refused on 2026-09-17. Every host probed answered it `403` from the origin —
 * measured from a phone as well as from a desktop, under every referer, origin and browser header
 * set tried — while `index-f1-v1-a1.m3u8` in the same directory serves `200`, names its segments,
 * and carries `#EXT-X-ENDLIST`. So it is the file name that is blocked and not the credential, the
 * network or the directory: the segments that playlist names serve `200` under the same referer
 * this rewrite keeps. Verified across five titles, sub and dub.
 *
 * This is only a fallback candidate now. On 2026-09-22 masters worked again, and Bleach's gained
 * lower qualities while new Liar Game encodes used `index-f1.m3u8` instead. Always preferring this
 * sibling hid working quality choices. [resolveMegaPlayManifest] validates the master first.
 */
internal fun megaPlayRenditionUrl(masterUrl: String): String? {
    val query = masterUrl.indexOfFirst { it == '?' || it == '#' }.takeIf { it >= 0 } ?: masterUrl.length
    val path = masterUrl.substring(0, query)
    if (!path.endsWith("/master.m3u8")) return null
    return path.removeSuffix("master.m3u8") + "index-f1-v1-a1.m3u8" + masterUrl.substring(query)
}

/** The shape every host in MegaPlay's CDN pool serves: `/anime/{episode}/{encode}/…`. */
private val MEGAPLAY_POOL_PATH = Regex("""^/anime/[0-9a-f]{32}/[0-9a-f]{32}/""", RegexOption.IGNORE_CASE)

/**
 * [subtitleUrl] moved onto the host [streamUrl] was served from, or [subtitleUrl] unchanged when
 * either is not a MegaPlay pool path.
 *
 * The pool's hostnames are one origin under many names — the same path answers the same bytes on
 * each — but not at the same speed. On 2026-09-30 `getSourcesNew` named `forgotwhichbutton.online`
 * for One Piece 1180's subtitles and `broclickedskip.online` for 1179's: both send headers at once
 * and then hold a 17 KB body for 10-12 s, every time, past Cronet's 8 s read timeout. Media3 retried,
 * disabled the text track and held the first frame for the ~16 s that took. The manifest host
 * served the same file in 0.15 s, and it is the one host this resolve has just proven answers —
 * verified on One Piece, Frieren and a Solo Leveling dub borrowing the sub encode's file.
 */
internal fun megaPlaySubtitleOnStreamHost(subtitleUrl: String, streamUrl: String?): String {
    val subtitle = runCatching { URI(subtitleUrl) }.getOrNull() ?: return subtitleUrl
    val stream = streamUrl?.let { runCatching { URI(it) }.getOrNull() } ?: return subtitleUrl
    if (subtitle.scheme != "https" || stream.scheme != "https") return subtitleUrl
    if (subtitle.rawAuthority.isNullOrBlank() || stream.rawAuthority.isNullOrBlank()) return subtitleUrl
    if (!MEGAPLAY_POOL_PATH.containsMatchIn(subtitle.rawPath.orEmpty())) return subtitleUrl
    if (!MEGAPLAY_POOL_PATH.containsMatchIn(stream.rawPath.orEmpty())) return subtitleUrl
    if (subtitle.rawAuthority == stream.rawAuthority) return subtitleUrl
    return "https://${stream.rawAuthority}" + subtitleUrl.substringAfter(subtitle.rawAuthority)
}

/** One `data-type` group of AniKoto's server list, from its opening tag to the next group's. */
private val ANIKOTO_SERVER_BLOCK = Regex(
    """<div\b[^>]*\bdata-type=["']([^"']+)["'][^>]*>([\s\S]*?)(?=<div\b[^>]*\bdata-type=|$)""",
    RegexOption.IGNORE_CASE,
)

private val ANIKOTO_SERVER_ITEM = Regex(
    """<li\b[^>]*\bdata-link-id=["'][^"']+["'][^>]*>[\s\S]*?</li>""",
    setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
)

/** Every anchor on a page, for the walks that have to read attributes before they can filter. */
private val ANY_ANCHOR_TAG = Regex("""<a\b[^>]*>""", RegexOption.IGNORE_CASE)

/**
 * AnimeGG's series page, one list item per episode.
 *
 * Held rather than written inline because One Piece's page is ~1000 of these and the walk over it
 * used to build both of the patterns below afresh inside the loop — see [forEachMatch] for what a
 * per-match `Regex` costs on a TV box.
 */
private val ANIMEGG_LIST_ITEM = Regex("""<li\b[^>]*>([\s\S]*?)</li>""", RegexOption.IGNORE_CASE)
private val ANIMEGG_STRONG_NUMBER = Regex("""<strong[^>]*>[\s\S]*?(\d+)\s*</strong>""", RegexOption.IGNORE_CASE)
private val ANIMEGG_DETAIL_ANCHOR = Regex(
    """<a\b[^>]*class=["'][^"']*anm_det_pop[^"']*["'][^>]*>""",
    RegexOption.IGNORE_CASE,
)

/** Provider fallbacks may ignore ordinary failures, but never consume coroutine cancellation. */
private inline fun <T> runProviderCatching(block: () -> T): Result<T> = runCatching(block).onFailure {
    if (it is CancellationException) throw it
}

/**
 * The encode's own hash in a MegaPlay URL, or null if the path is not shaped that way. Streams and
 * subtitle files that belong together carry the same one; a subtitle file quoting a different
 * encode than its stream is one cut for another release of the episode.
 */
internal fun megaPlayEncodeTag(url: String?): String? = url
    ?.let { MEGAPLAY_ENCODE_TAG.findAll(it).map { match -> match.groupValues[1] }.toList() }
    ?.getOrNull(1)

/**
 * How far a borrowed subtitle file sits from the stream it was handed to, judged from where each
 * encode's intro starts. Under a second is measurement noise in the provider's own marks; over a
 * minute is not a difference in head footage and is more likely mismatched episode data, so both
 * are treated as "leave the subtitles alone".
 */
internal fun borrowedSubtitleOffsetMs(dubIntroSeconds: Double?, subIntroSeconds: Double?): Long {
    val dubIntro = dubIntroSeconds ?: return 0L
    val subIntro = subIntroSeconds ?: return 0L
    val offsetMs = ((dubIntro - subIntro) * 1000.0).toLong()
    return if (kotlin.math.abs(offsetMs) in 1_000L..60_000L) offsetMs else 0L
}

/**
 * The link id of the AniKoto server to open for [audio], or null when the site lists none.
 *
 * The list is grouped by audio: one `<div class="type" data-type="sub|hsub|dub">` per group, each
 * holding its own `<ul>` of `<li data-link-id=…>`. The `<li>` carries no `data-type` of its own,
 * so reading that attribute off the item matched every item on the page — the filter was a no-op —
 * and the `e54`/Vidstream preference then took the first entry in document order, which belongs to
 * whichever group the site printed first. Measured live 2026-09-05 on Shangri-La Frontier Season 2
 * episode 16: seven items, every one with an empty `data-type`, sub printed first, and a dub
 * request came back with the sub group's link — MegaPlay file 3964 where the dub is 3956. Sub
 * requests were right only by accident.
 *
 * No group for the requested audio now answers null rather than borrowing another one's. The
 * borrowed stream was valid HLS, so nothing downstream could tell it apart, and the viewer got
 * Japanese under a DUB label — the outcome this exists to prevent, not a soft landing. Markup with
 * no typed groups at all is a different claim, the grouping being gone rather than the server, so
 * that still scans the whole document as it did before.
 */
internal fun anikotoServerLink(html: String, audio: String): String? {
    fun items(fragment: String) = ANIKOTO_SERVER_ITEM.findAll(fragment).map { it.value }.toList()
    val groups = ANIKOTO_SERVER_BLOCK.findAll(html)
        .map { it.groupValues[1] to it.groupValues[2] }
        .toList()
    val candidates = if (groups.isEmpty()) {
        items(html)
    } else {
        groups.firstOrNull { (type, _) -> type.trim().equals(audio, ignoreCase = true) }
            ?.let { (_, fragment) -> items(fragment) }
            ?: return null
    }
    val preferred = candidates.firstOrNull {
        NativeProviderParsers.attr(it, "data-sv-id").equals("e54", true) ||
            it.contains("Vidstream", ignoreCase = true)
    } ?: candidates.firstOrNull()
    return preferred?.let { NativeProviderParsers.attr(it, "data-link-id").takeIf { link -> link.isNotBlank() } }
}

/**
 * Cache row holding every provider's answer for one title.
 *
 * Keyed by title alone, deliberately. The disk cache holds 800 entries — 300 on a low-RAM device,
 * which is what a TV box is — and evicts the oldest, so a key carrying the provider meant
 * sixteen rows per title and a TV cache filled by twenty titles of browsing, pushing out the
 * metadata that makes the rest of the app quick.
 */
// Black Clover TV (2017) received a targeted catalog-matching fix. Expire only that row so the
// corrected provider answers are fetched once without flushing the catalog cache for everyone.
internal fun availabilityCacheKey(anilistId: Int) = when (anilistId) {
    // Keep this title-specific key generation for the existing Black Clover correction.
    97940 -> "avail:v3:$anilistId"
    else -> "avail:v2:$anilistId"
}

private fun Int?.orZero(): Int = this ?: 0

/**
 * Bound catalogue fan-out before each provider expands into several HTTP requests.
 *
 * Reads the *large* heap class, because that is the one this app gets:
 * `android:largeHeap="true"` is set, so `ActivityManager.memoryClass` describes a limit that does
 * not apply here and understates the real ceiling roughly twofold. Measured consequence of reading
 * the wrong one: a Samsung SM-A366W — Android 16, arm64, 120Hz, `isLowRamDevice=false`,
 * `largeMemoryClass=512` — reports `memoryClass=256` and so was handed the same two lanes as a TV
 * box. Sixteen providers through two lanes cannot finish inside [CATALOG_TIMEOUT_MS], and five
 * diagnostics bundles from 2026-09-11 show exactly that: `asked=16 answered=8 tookMs≈15000` on
 * every one, on two different devices.
 *
 * [isLowRamDevice] still decides on its own, and has to, because `largeMemoryClass` mis-describes
 * an old weak device in the opposite direction: a 2018 amlogic box on Android 5.1 with 377MB of
 * free RAM also reports 512. The heap class says what the app may allocate, never what the device
 * can afford — the low-RAM flag is the only input here that is about the device.
 */
internal fun providerCatalogParallelism(isLowRamDevice: Boolean, largeMemoryClassMb: Int): Int = when {
    isLowRamDevice || largeMemoryClassMb in 1..256 -> 2
    else -> 4
}

/**
 * Native Android implementation of the additional providers that used to be reached through
 * Anivexa-API. Episode rows are built from AniList immediately; provider matching and stream
 * extraction happen lazily when a user starts an episode.
 */
class AnivexaClient(
    private val context: Context,
    private val client: OkHttpClient,
    private val json: Json,
    private val aniList: AniListClient,
    private val cache: com.anizen.data.cache.AppCache,
) {
    private val catalogTimings = com.anizen.data.ProviderCatalogTimings(context)

    /**
     * Pick the small first-wave catalog set using successful, uncached response timings recorded
     * on this device. The remaining providers are still queried by the normal full-catalog pass.
     */
    fun selectEarlyCatalogProviders(
        candidates: List<String>,
        fallbackOrder: List<String>,
        limit: Int = ProviderCatalog.EARLY_CATALOG_PROVIDER_LIMIT,
    ): List<String> {
        val selected = catalogTimings.select(candidates, fallbackOrder, limit)
        DiagnosticsLog.event(
            category = "catalog",
            name = "catalog.early_selection",
            attributes = mapOf(
                "candidates" to candidates.joinToString(","),
                "selected" to selected.joinToString(","),
            ),
        )
        return selected
    }

    private data class Candidate(val slug: String, val title: String)

    /** Storage shape for [EpisodeAvailability]; sets are written sorted so the payload is stable. */
    @kotlinx.serialization.Serializable
    private data class CachedAvailability(
        val sub: List<Int>,
        val dub: List<Int>,
        // A per-provider generation lets a parser fix expire only that provider's old answer,
        // while retaining the other cached provider results for this title.
        val parserVersion: Int = 1,
    )
    private data class MegaPlayEmbed(val url: String, val referer: String, val skip: SkipTimes?)

    /** Discovered [megaPlaySourceRoutes] for one MegaPlay origin, and when to stop trusting them. */
    private data class MegaPlayRouteSet(val routes: List<String>, val expiresAtMs: Long)
    private data class MegaPlayResult(
        val embedUrl: String,
        val origin: String,
        val streams: List<StreamItem>,
        val subtitles: List<SubtitleItem>,
        val skip: SkipTimes?,
        val embedAvailable: Boolean,
    )

    // A provider host must never inherit the app-wide 45 second call budget. Coroutine timeouts
    // cancel the async calls below immediately; this client is also a hard backstop for the few
    // legacy provider parsers that still execute synchronous OkHttp calls.
    private val providerClient = client.newBuilder()
        // Outermost, so the retry it issues after a solved challenge still passes through the
        // response size limit below rather than around it.
        .addInterceptor(CloudflareInterceptor())
        .addInterceptor(ProviderResponseLimitInterceptor(PROVIDER_RESPONSE_MAX_BYTES))
        .connectTimeout(PROVIDER_HTTP_CALL_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .readTimeout(PROVIDER_HTTP_CALL_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .callTimeout(PROVIDER_HTTP_CALL_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .build()
    /** Shared persistent index for stable provider ficha/episode routes (not signed media URLs). */
    private val providerCatalogIndex = ProviderCatalogIndex(cache)
    private val catalogGate = Semaphore(
        (context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager).let { manager ->
            providerCatalogParallelism(
                isLowRamDevice = manager?.isLowRamDevice == true,
                largeMemoryClassMb = manager?.largeMemoryClass ?: 0,
            )
        },
    )

    /**
     * Where a lookup keeps running after the catalogue has stopped waiting for it.
     *
     * Deliberately outside the caller's scope. The providers block inside `runInterruptible`, and a
     * blocked OkHttp socket read does not answer an interrupt, so a lookup that has been cancelled
     * carries on regardless — the question is only what it takes down with it. As a child of the
     * fan-out's `coroutineScope` it took everything: that scope cannot return while a child runs,
     * so one stuck provider held the whole pass, and `withTimeoutOrNull` could not even report the
     * timeout it had already missed. Here it holds nothing.
     */
    private val drainScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * Runs one catalogue lookup under one lane, and gives both back when the caller stops waiting.
     *
     * `catalogGate.withPermit { block() }` releases in a `finally`, which cannot run until `block`
     * returns — so an uncancellable provider held its lane for as long as it ran, not for as long
     * as it was wanted. Measured: AnimeKai held one for 180 seconds against a 15 second budget on a
     * device whose `memoryClass` gives the catalogue two lanes, so half the fan-out's capacity sat
     * behind a lookup nobody was going to read.
     *
     * The lane is therefore released on the timeout rather than on completion, and the orphan drains
     * without one. That trades a hard cap on concurrent lookups for a soft one, which is only
     * sound because an orphan is now bounded from both ends: cancelling the deferred interrupts the
     * worker, which the providers check between requests (see [ProviderDeadline]), and OkHttp caps
     * a host at five concurrent calls regardless.
     *
     * Waiting for a lane still counts against [timeoutMs], as it did before: on a two-lane device
     * that is the only thing bounding a queue of sixteen providers.
     *
     * A lane is also released at [LANE_HOLD_CAP_MS] even when its holder is still working. The
     * timeout above only gives the lane back when the *caller* stops waiting, and by then the
     * damage is done: on a four-lane handset measured 2026-09-22, XFDM and KAA each held a lane
     * for 12–14 of the 15 seconds while the last twelve providers in the queue were cut off
     * waiting for one — hentaihaven ran only in the final second and was cancelled mid-download.
     * A provider still running at the cap is making progress on an answer nobody is waiting for,
     * while the queue behind it is nothing but waiting. The lookup is not cancelled; it drains
     * without a lane and its result is still learned, so the cap costs the early race nothing it
     * would have finished, and gives the tail the lanes it needs to be asked at all.
     */
    private suspend fun <T> withCatalogLane(timeoutMs: Long, block: suspend () -> T): T? {
        val holdsLane = AtomicBoolean(false)
        fun releaseLane() {
            if (holdsLane.compareAndSet(true, false)) catalogGate.release()
        }

        var work: Deferred<T>? = null
        var holdDeadline: Job? = null
        return try {
            withTimeoutOrNull(timeoutMs) {
                // No suspension point between these two, so cancellation cannot slip in and strand
                // a permit that nothing knows it is holding.
                catalogGate.acquire()
                holdsLane.set(true)
                // Launched rather than raced against the work: whoever finishes first releases,
                // and `holdsLane` makes the second release a no-op.
                holdDeadline = drainScope.launch {
                    delay(LANE_HOLD_CAP_MS)
                    releaseLane()
                }
                drainScope.async {
                    try {
                        block()
                    } finally {
                        releaseLane()
                    }
                }.also { work = it }.await()
            }
        } finally {
            holdDeadline?.cancel()
            releaseLane()
            work?.cancel()
        }
    }

    private val megaPlayRouteCache = ConcurrentHashMap<String, MegaPlayRouteSet>()

    private val mediaCache = boundedMap<Int, Media>(100)
    private val identityStore = CatalogIdentityStore(context, cache, json)
    // Slugs used to live in a 250-entry in-memory map that died with the process. They are the
    // expensive half of a catalogue lookup and the stable half, so they now persist and can be
    // seeded from the APK — see CatalogIdentityStore.
    private val animeAv1 = AnimeAv1Provider(providerClient, json, providerCatalogIndex)
    private val jkAnime = JkAnimeProvider(providerClient, providerCatalogIndex)
    private val animeYt = AnimeYtProvider(providerClient, providerCatalogIndex)
    private val tioAnime = TioAnimeProvider(providerClient, providerCatalogIndex)
    private val animeTosho = AnimeToshoProvider(context)
    private val tsukiHime = AnimeToshoProvider(context, "tsukihime", providerClient)
    private val animeD23 = AnimeD23Provider(providerClient, providerCatalogIndex)
    private val japanPaw = JapanPawProvider(providerClient, cache, json, providerCatalogIndex)
    private val animeLhd = AnimeLhdProvider(providerClient, providerCatalogIndex)
    private val cineAnime = CineAnimeProvider(providerClient, { embedUrl, referer ->
        // CineAnime's KAA HLS track does not include Spanish captions. The Japanese · Multi-subs
        // selector exposes the same MegaPlay embed used on the site; resolve its two CDN mirrors
        // into native HLS streams so playback stays in AniZen's player.
        runBlocking(Dispatchers.IO) {
            val label = if (embedUrl.contains("s=bcdn", ignoreCase = true)) {
                "MegaPlay 2 · CineAnime"
            } else {
                "MegaPlay 1 · CineAnime"
            }
            val result = runProviderCatching {
                megaPlaySources(MegaPlayEmbed(embedUrl, referer, null))
            }.getOrNull()
            SourcesResult(
                streams = result?.streams.orEmpty()
                    .filter(StreamItem::isHls)
                    .map { it.copy(quality = label) },
                subtitles = result?.subtitles.orEmpty()
                    .map { it.copy(referer = result?.origin?.plus("/") ?: referer) },
                skip = result?.skip,
                download = null,
            )
        }
    }, providerCatalogIndex)
    private val bingr = BingrProvider(providerClient)
    /** Providers using the common native adapter. */
    private val spanishProviders: Map<String, NativeSpanishProvider> =
        listOf<NativeSpanishProvider>(animeAv1, jkAnime, animeYt, tioAnime, animeD23, japanPaw, animeLhd, cineAnime, bingr).associateBy { it.providerId }

    suspend fun getEpisodes(
        anilistId: Int,
        seedMedia: Media? = null,
        // Adult-only providers drop out unless the viewer has asked to see adult content, so a
        // title that happens to match one by name never offers it uninvited, and so do the servers
        // they have switched off. Both live in the default rather than in every caller because a
        // caller that forgot either would quietly reintroduce a server the viewer had refused.
        providers: List<String> = ProviderCatalog.enabledProviders(
            ProviderCatalog.anivexaProvidersFor(
                com.anizen.data.settings.SettingsStore.hideAdultContent.value,
            ),
            com.anizen.data.settings.SettingsStore.disabledProviders.value,
        ),
        providerTimeoutMs: Long = CATALOG_TIMEOUT_MS,
        providerTimeoutOverridesMs: Map<String, Long> = emptyMap(),
        // A viewer who asks for a refresh is nearly always telling us the answer we have is wrong:
        // a source is missing the newest episode, or offers one that will not play. Serving them
        // the same remembered answer makes the button do nothing visible. This is also the only
        // moment a wrong remembered answer can be caught, since every other path short-circuits
        // before the provider is asked.
        refresh: Boolean = com.anizen.data.ProviderBenchmark.forceCatalogRefreshEnabled(),
        recordTimeouts: Boolean = true,
        /**
         * Called with each provider's row the moment its lookup answers, from whichever thread it
         * answered on, so a screen can show a quick server without waiting for the slowest one in
         * the same pass. The returned result is unchanged and still in catalogue order.
         */
        onProvider: ((ProviderData) -> Unit)? = null,
    ): EpisodesResult = withContext(Dispatchers.IO) {
        require(providerTimeoutMs > 0L) { "providerTimeoutMs must be positive" }
        require(providerTimeoutOverridesMs.values.all { it > 0L }) {
            "provider timeout overrides must be positive"
        }
        // The caller (repository) has usually already fetched this AniList Media through the shared
        // 24h cache; reuse it so a cold catalog doesn't fire a second, rate-limit-exposed request.
        seedMedia?.let { mediaCache[anilistId] = it }
        val media = media(anilistId)
        // A country-locked provider is dropped here rather than by the caller, because this is the
        // first point that is guaranteed to hold the AniList Media. Asking AnimeKhor about a
        // Japanese title costs a semaphore lane and a full search round trip to learn nothing.
        @Suppress("NAME_SHADOWING")
        val providers = ProviderCatalog.providersForCountry(providers, media.countryOfOrigin)
            .filter { ProviderCatalog.isSpanishProvider(it) }
        val aired = media.nextAiringEpisode?.episode?.minus(1)?.takeIf { it > 0 }
        val count = when {
            media.status == "RELEASING" && aired != null -> aired
            media.episodes != null && media.episodes > 0 -> media.episodes
            media.format == "MOVIE" -> 1
            else -> 1
        }

        // One read for the whole title, before the fan-out, so sixteen providers do not each
        // open a file to ask about the same title.
        val storedRow = rememberedTitleRow(anilistId)
        val storedAvailability = storedRow.providers
        val learnedAvailability = ConcurrentHashMap<String, EpisodeAvailability>()
        val tierCounts = ConcurrentHashMap<String, Int>()
        val servedFromSeed = ConcurrentHashMap<String, EpisodeAvailability>()
        val timedOut = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
        val catalogueStartedAt = SystemClock.elapsedRealtime()
        // Give providers that timed out before another chance near the front, but interleave them
        // with providers that answered quickly. Putting every slow provider first can fill all
        // catalogue lanes with stale timeouts and make TioAnime and other healthy providers miss
        // their own 15-second window. Results are still assembled in catalogue order below.
        val slowProviders = providers.filter { it in storedRow.slow }
        val otherProviders = providers.filterNot { it in storedRow.slow }
        val queue = buildList {
            var slowIndex = 0
            var otherIndex = 0
            while (slowIndex < slowProviders.size && otherIndex < otherProviders.size) {
                add(slowProviders[slowIndex++])
                add(otherProviders[otherIndex++])
            }
            while (slowIndex < slowProviders.size) add(slowProviders[slowIndex++])
            while (otherIndex < otherProviders.size) add(otherProviders[otherIndex++])
        }
        coroutineScope {
            val lookups = queue.associateWith { provider ->
                // Enter the semaphore in queue order. A normally dispatched async block lets
                // worker scheduling scramble the order before withPermit is reached; on a
                // two-lane device that made early providers such as RareAnimes wait behind the
                // fifteenth scraper and expire without issuing a request.
                async(start = CoroutineStart.UNDISPATCHED) {
                    val lookupStartedAt = SystemClock.elapsedRealtime()
                    try {
                        // The timeout includes time waiting for a lane. That bounds the whole
                        // catalogue pass even when a constrained device admits only two providers
                        // at once; a series of dead scrapers cannot turn this into a minutes-long
                        // page load.
                        val startedAt = SystemClock.elapsedRealtime()
                        val providerBudgetMs = providerTimeoutOverridesMs[provider] ?: providerTimeoutMs
                        val remembered =
                            if (refresh) null
                            else rememberedAvailability(provider, anilistId, storedAvailability)
                        var providerLookupMs: Long? = null
                        val availability = remembered?.availability ?: withCatalogLane(providerBudgetMs) {
                            val providerStartedAt = SystemClock.elapsedRealtime()
                            try {
                                providerAvailability(
                                    provider,
                                    media,
                                    count,
                                    // Catalog discovery must never open a visible Cloudflare page.
                                    // Interactive challenges are only appropriate after the user
                                    // explicitly selects an AnimeLHD source for playback.
                                    allowInteractiveChallenge = false,
                                )
                            } finally {
                                providerLookupMs = SystemClock.elapsedRealtime() - providerStartedAt
                            }
                        }?.also { learnedAvailability[provider] = it }
                        val tookMs = SystemClock.elapsedRealtime() - startedAt
                        if (remembered != null) {
                            tierCounts.merge(remembered.tier, 1, Int::plus)
                            // A snapshot answer is copied into the device's own cache the first
                            // time it is used, so it then ages like anything else. Left purely in
                            // the asset it would be believed for the life of the install: the seed
                            // has no expiry, so nothing ever refetches to notice it had gone wrong,
                            // and a title a provider has since dropped would be offered forever.
                            if (remembered.tier == "seed") {
                                servedFromSeed[provider] = remembered.availability
                            }
                            DiagnosticsLog.event(
                                category = "catalog",
                                name = "catalog.availability.hit",
                                attributes = mapOf(
                                    "provider" to provider,
                                    "tookMs" to tookMs,
                                    "tier" to remembered.tier,
                                    "subEpisodes" to remembered.availability.sub.size,
                                    "dubEpisodes" to remembered.availability.dub.size,
                                    "requestedEpisodeCount" to count,
                                ),
                            )
                        }
                        if (availability == null) {
                            timedOut += provider
                            logProviderCatalogStage(
                                provider = provider,
                                anilistId = anilistId,
                                stage = "timeout",
                                outcome = "timed_out",
                                attributes = mapOf(
                                    "budgetMs" to providerBudgetMs,
                                    "requestedEpisodeCount" to count,
                                ),
                            )
                            DiagnosticsLog.event(
                                "Native episode catalog timeout provider=$provider id=$anilistId " +
                                    "afterMs=$providerBudgetMs",
                            )
                        } else if (remembered == null) {
                            // Only a real fetch is timed here. A cached answer logs
                            // catalog.availability.hit instead — counting those as fetches would
                            // quietly turn a measurement of the network into a measurement of the
                            // cache, and every conclusion drawn from it would be wrong.
                            //
                            // Which servers belong in the early race is decided by *this* number,
                            // not by how fast they resolve a stream once picked — the two are
                            // separate calls, and only resolve time was ever measurable before.
                            // The returned catalogue still awaits every member; a caller that
                            // passes onProvider sees each row as soon as it lands here.
                            val networkMs = providerLookupMs ?: tookMs
                            catalogTimings.record(provider, networkMs)
                            DiagnosticsLog.event(
                                category = "catalog",
                                name = "catalog.provider",
                                attributes = mapOf(
                                    "provider" to provider,
                                    "tookMs" to tookMs,
                                    "lookupMs" to networkMs,
                                    "queueMs" to (tookMs - networkMs).coerceAtLeast(0L),
                                    "waitedForLane" to (tookMs - networkMs >= providerBudgetMs),
                                ),
                            )
                            logProviderCatalogStage(
                                provider = provider,
                                anilistId = anilistId,
                                stage = "episode_list",
                                outcome = if (availability.sub.isEmpty() && availability.dub.isEmpty()) "empty" else "available",
                                attributes = mapOf(
                                    "subEpisodes" to availability.sub.size,
                                    "dubEpisodes" to availability.dub.size,
                                    "requestedEpisodeCount" to count,
                                    "tookMs" to tookMs,
                                ),
                            )
                        }
                        if (availability != null) {
                            ProviderPlaybackReport.catalogAvailability(
                                provider = provider,
                                anilistId = anilistId,
                                sub = availability.sub,
                                dub = availability.dub,
                            )
                        }
                        if (availability != null && onProvider != null) {
                            runCatching {
                                onProvider(
                                    ProviderData(
                                        name = provider,
                                        sub = episodeRows(provider, media, "sub", availability.sub),
                                        dub = episodeRows(provider, media, "dub", availability.dub),
                                    ),
                                )
                            }.onFailure { DiagnosticsLog.throwable("Catalog partial delivery failed provider=$provider", it) }
                        }
                        availability
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        logProviderCatalogStage(
                            provider = provider,
                            anilistId = anilistId,
                            stage = "provider_lookup",
                            outcome = "error",
                            attributes = mapOf(
                                "errorType" to e.javaClass.simpleName,
                                "reason" to safeCatalogFailureReason(e.message),
                                "requestedEpisodeCount" to count,
                                "tookMs" to (SystemClock.elapsedRealtime() - lookupStartedAt),
                            ),
                        )
                        DiagnosticsLog.throwable("Native episode catalog failed provider=$provider id=$anilistId", e)
                        null
                    }
                }
            }
            val result = EpisodesResult(
                providers.mapNotNull { provider ->
                    lookups.getValue(provider).await()?.let { availability ->
                        ProviderData(
                            name = provider,
                            sub = episodeRows(provider, media, "sub", availability.sub),
                            dub = episodeRows(provider, media, "dub", availability.dub),
                        )
                    }
                },
                // Carried out so the caller can decide how long to believe this. A provider that
                // was still working when the budget expired is missing from the list above and
                // looks exactly like one that had nothing to offer.
                cutOff = timedOut.sorted(),
            )
            rememberTitleAvailability(
                anilistId,
                media,
                learned = learnedAvailability,
                adopted = servedFromSeed,
                alreadyStored = storedAvailability,
                // Anything that answered this time has earned its place back in list order; only
                // what is still being cut off keeps the head start.
                slow = if (recordTimeouts) timedOut.toList() else emptyList(),
            )
            // One row per catalogue build. The per-provider events say what happened; this says
            // whether the caching is working at all, which is the question an uploaded bundle has
            // to answer without anyone reproducing it: a device seeing every provider fetched over
            // and over is a cache that is not being written or is being evicted, and neither shows
            // up in a single provider's timing.
            DiagnosticsLog.event(
                category = "catalog",
                name = "catalog.summary",
                attributes = mapOf(
                    "anilistId" to anilistId,
                    "status" to (media.status ?: "UNKNOWN"),
                    "asked" to providers.size,
                    "answered" to result.providers.size,
                    // Without this, a refresh looks identical to a cache that is not working: both
                    // fetch everything.
                    "refresh" to refresh,
                    "fromDisk" to tierCounts["disk"].orZero(),
                    "fromSeed" to tierCounts["seed"].orZero(),
                    "fetched" to learnedAvailability.size,
                    "tookMs" to (SystemClock.elapsedRealtime() - catalogueStartedAt),
                ),
            )
            result
        }
    }

    suspend fun getSources(
        episodeId: String,
        seedMedia: Media? = null,
        allowInteractiveChallenges: Boolean = true,
    ): SourcesResult {
        val request = NativeProviderParsers.episodeRequest(episodeId)
            ?: error("Invalid native provider episode id: $episodeId")
        require(ProviderCatalog.isSpanishProvider(request.provider)) {
            "Unsupported streaming provider: ${request.provider}"
        }
        seedMedia?.let { mediaCache[request.anilistId] = it }
        val media = media(request.anilistId)
        if (request.provider == "animetosho") return animeTosho.sources(media, request.audio, request.episode)
        if (request.provider == "tsukihime") return tsukiHime.sources(media, request.audio, request.episode)
        spanishProviders[request.provider]?.let { provider ->
            return runInterruptible(Dispatchers.IO) {
                provider.sources(media, request.audio, request.episode)
            }
        }
        error("Unsupported native provider: ${request.provider}")
    }

    private suspend fun media(id: Int): Media = mediaCache[id]
        ?: aniList.animeInfo(id)?.also { mediaCache[id] = it }
        ?: error("Anime $id was not found on AniList")

    private fun episodeRows(provider: String, media: Media, audio: String, numbers: Set<Int>): List<EpisodeItem> {
        // Senshi carried real episode titles and filler flags and was the only Anivexa provider
        // that did. It is gone (2026-09-10) and nothing replaced it, so these rows are numbered
        // only -- the titles the viewer sees come from AniList and TMDB, merged in above this.
        return numbers.sorted().map { number ->
            EpisodeItem(
                pipeId = "watch/$provider/${media.id}/$audio/$provider-$number",
                number = number.toDouble(),
                title = "Episode $number",
                image = null,
                filler = false,
            )
        }
    }

    /**
     * Lends a provider the title match a previous run worked out, and keeps whatever it learns.
     *
     * The providers resolve their matches synchronously, deep inside `runInterruptible`, so they
     * cannot reach a suspending store themselves. They keep their own in-memory map — the source
     * of truth for the session — and this warms it beforehand and harvests it afterwards.
     *
     * A remembered match that the site has since moved would otherwise be worse than none: the
     * provider caches it, fails, and keeps failing for the rest of the session. So a seeded run
     * that throws drops the identity and retries once, unseeded, which is the ordinary search it
     * would have done anyway. A run that was never seeded is left to fail as before.
     *
     * [keepsIdentity] names the failures that prove the match right rather than wrong — the title
     * was found, it just has nothing for this request. Those keep the identity: Rift's "no Arabic
     * dub for this episode" used to drop a correct match and search again, and the search, racing
     * the sub resolve for the same episode, was answered 429 and surfaced as "match not found".
     */
    private fun availabilityTtlMs(media: Media): Long {
        // Deliberately not shortened by the measurement override. That override exists to force
        // the outer catalogue to refetch; applying it here too would expire the very entries the
        // refetch is supposed to find, and measure nothing.
        return when (media.status) {
            "FINISHED", "CANCELLED" -> 30L * 24 * 60 * 60 * 1000
            "RELEASING" -> 60L * 60 * 1000
            // NOT_YET_RELEASED and anything unfamiliar: short, since the next state change is the
            // one that matters and guessing wrong strands a title with an empty catalogue.
            else -> 6L * 60 * 60 * 1000
        }
    }

    private data class RememberedAvailability(val availability: EpisodeAvailability, val tier: String)

    /**
     * Every provider's answer for one title, in a single cache entry.
     *
     * Deliberately not one entry per provider. The disk cache holds 800 entries, 300 on a low-RAM
     * device — which is what a TV box is — and evicts the oldest. Seventeen rows per title would
     * have filled a TV's entire cache after eighteen titles of browsing and pushed out the AniList
     * metadata that makes the rest of the app quick, to cache something the viewer may never open.
     * One row per title is sixteen times fewer, and one file read instead of sixteen.
     */
    @kotlinx.serialization.Serializable
    private data class CachedTitleAvailability(
        val providers: Map<String, CachedAvailability>,
        /**
         * Providers the budget cut off rather than ones that answered or failed, so the next build
         * can give them a lane first. Defaulted so rows written before this field decode unchanged.
         */
        val slow: List<String> = emptyList(),
    )

    private suspend fun rememberedTitleRow(anilistId: Int): CachedTitleAvailability {
        val row = runCatching {
            cache.getIfFresh(availabilityCacheKey(anilistId), CachedTitleAvailability.serializer())
        }.getOrNull()
        // The one number that separates "never stored" from "stored and unreadable": the cache
        // deletes anything it cannot decode, silently, so a row that was written and comes back
        // absent looks exactly like a row that was never written unless the read says so itself.
        DiagnosticsLog.event(
            category = "catalog",
            name = "catalog.availability.row",
            attributes = mapOf(
                "anilistId" to anilistId,
                "providers" to (row?.providers?.size ?: -1),
                // A device that keeps promoting the same providers build after build is one whose
                // budget they still cannot fit inside, which is a different problem from a cache
                // that is not being written.
                "slow" to (row?.slow?.size ?: -1),
            ),
        )
        return row ?: CachedTitleAvailability(emptyMap())
    }

    private fun rememberedAvailability(
        provider: String,
        anilistId: Int,
        stored: Map<String, CachedAvailability>,
    ): RememberedAvailability? {
        stored[provider]?.takeIf { it.parserVersion == availabilityParserVersion(provider) }?.let {
            return RememberedAvailability(EpisodeAvailability(it.sub.toSet(), it.dub.toSet()), "disk")
        }
        // Nothing learned on this device yet: the snapshot shipped in the APK covers the first
        // visit, which is the one case the on-disk cache can never help with. Reported separately
        // because "answered without the network" is two different claims — one about this device
        // having been here before, one about the shipped snapshot — and a measurement that cannot
        // tell them apart cannot show the second.
        if (availabilityParserVersion(provider) > 1) return null
        return identityStore.seededAvailability(provider, anilistId)
            ?.let { (sub, dub) -> RememberedAvailability(EpisodeAvailability(sub, dub), "seed") }
    }

    private fun availabilityParserVersion(provider: String): Int = when (provider) {
        "animetosho", "tsukihime" -> 5
        // TioAnime was previously misclassified as dub from the site's language alone. Its
        // episode pages do not confirm a Spanish dub, so discard stored dub-only availability.
        "tioanime" -> 5
        // JapanPaw resolves availability directly from the alphabetized VIP tree when its own
        // search page omits a usable ficha, and now filters franchise folders to the requested
        // work. Older stored answers could otherwise keep a sequel matched to the base title.
        // Resolve titles from confirmed paginated index entries before opening their seasons,
        // then use the movie-title route, Naruto Shippuuden's numbered S2 blocks, and JapanPaw
        // ficha audio-language options for releases whose filenames omit their track tags.
        // Sequel entries now require a matching season folder or an explicit season on their page;
        // a base-series S1 folder cannot populate a sequel's episode catalog.
        // Search aliases, Paste language tags, range-relative chapter mapping and provider-level
        // lookup timeouts apply to all titles. Old partial range rows hid late episodes such as
        // Naruto Shippuuden 344 and can affect any series split into Paste ranges.
        // JapanPaw often labels Spanish subtitles simply "Español"; invalidate rows that were
        // cached while the old parser required an explicit Latino label.
        // Per-file Latin audio flags now survive across mixed tagged/untagged release lists.
        "japanpaw" -> 29
        // Recheck catalog rows after adding AnimeLHD's own directory and episode-language parser.
        // Catalog discovery no longer opens Cloudflare's interactive challenge, so stale rows
        // learned through the old challenge flow are checked again without showing a web page.
        // Re-run rows after the AnimeLHD episode-language scan and its lookup budget changed.
        "animelhd" -> 5
        // AnimeAV1 has a verified direct route for Black Clover 2nd Season and prioritizes IPv4
        // on Android networks where the returned Cloudflare IPv6 addresses are unreachable.
        "animeav1" -> 2
        // Refresh catalog rows after switching from the English-only KAA player to the Japanese
        // Multi-subs MegaPlay mirrors, which expose Spanish captions on the actual watch page.
        "cineanime" -> 11
        else -> 1
    }

    /** One write per title, after every provider has answered, rather than a write per provider. */
    private suspend fun rememberTitleAvailability(
        anilistId: Int,
        media: Media,
        learned: Map<String, EpisodeAvailability>,
        adopted: Map<String, EpisodeAvailability>,
        alreadyStored: Map<String, CachedAvailability>,
        slow: List<String>,
    ) {
        val fresh = learned.filterValues { it.sub.isNotEmpty() || it.dub.isNotEmpty() }
            .mapValues { (provider, a) -> CachedAvailability(a.sub.sorted(), a.dub.sorted(), availabilityParserVersion(provider)) }
        val fromSeed = adopted.mapValues { (provider, a) -> CachedAvailability(a.sub.sorted(), a.dub.sorted(), availabilityParserVersion(provider)) }
        // A pass where everything was cut off still has something to record: which providers to
        // put first next time. That is the case this whole mechanism exists for, so returning
        // early on it would leave the worst devices exactly as stuck as before.
        if (fresh.isEmpty() && fromSeed.isEmpty() && slow.isEmpty()) return
        // The failure mode this cache introduces: an answer kept for 30 days, or shipped in the
        // APK, that the provider has since changed. It is invisible from the outside — the viewer
        // simply gets a source that does not play — so the one moment it can be caught is when a
        // real fetch finally disagrees with what was being served. Reported per provider so a
        // bundle says which one drifted and by how much, and so a seed that ships a wrong answer
        // can be found without waiting for someone to report a dead episode.
        fresh.forEach { (provider, now) ->
            val before = alreadyStored[provider]
                ?: identityStore.seededAvailability(provider, anilistId)
                    ?.let { (sub, dub) -> CachedAvailability(sub.sorted(), dub.sorted()) }
                ?: return@forEach
            val wasSeed = alreadyStored[provider] == null
            if (before.sub == now.sub && before.dub == now.dub) return@forEach
            DiagnosticsLog.event(
                category = "catalog",
                name = "catalog.availability.changed",
                attributes = mapOf(
                    "provider" to provider,
                    "anilistId" to anilistId,
                    "status" to (media.status ?: "UNKNOWN"),
                    "from" to (if (wasSeed) "seed" else "disk"),
                    "wasSub" to (before.sub.maxOrNull() ?: 0),
                    "nowSub" to (now.sub.maxOrNull() ?: 0),
                    "wasDub" to (before.dub.maxOrNull() ?: 0),
                    "nowDub" to (now.dub.maxOrNull() ?: 0),
                ),
            )
        }
        fresh.forEach { (provider, entry) ->
            // Recorded so a snapshot can be harvested from a device that has browsed: this is the
            // only place a real, provider-confirmed answer exists, and only settled titles are
            // worth shipping — scripts/catalog_seed.py filters on the status carried here.
            DiagnosticsLog.event(
                category = "catalog",
                name = "catalog.availability.learned",
                attributes = mapOf(
                    "provider" to provider,
                    "anilistId" to anilistId,
                    "status" to (media.status ?: "UNKNOWN"),
                    "sub" to (entry.sub.maxOrNull() ?: 0),
                    "dub" to (entry.dub.maxOrNull() ?: 0),
                ),
            )
        }
        val row = alreadyStored + fromSeed + fresh
        runCatching {
            cache.putBatch(
                mapOf(
                    availabilityCacheKey(anilistId) to json.encodeToString(
                        CachedTitleAvailability.serializer(),
                        CachedTitleAvailability(row, slow.sorted()),
                    ),
                ),
                availabilityTtlMs(media),
            )
            // Paired with fromDisk in catalog.summary. A device that stores rows and never reads
            // one back is a different bug from one that never stores — the cache decodes on read
            // and deletes anything it cannot parse, silently, so without both numbers the two look
            // identical from a bundle.
            DiagnosticsLog.event(
                category = "catalog",
                name = "catalog.availability.stored",
                attributes = mapOf(
                    "anilistId" to anilistId,
                    "providers" to row.size,
                    "slow" to slow.size,
                    "ttlMs" to availabilityTtlMs(media),
                ),
            )
        }.onFailure { DiagnosticsLog.throwable("Catalogue availability not stored id=$anilistId", it) }
    }


    private suspend fun providerAvailability(
        provider: String,
        media: Media,
        count: Int,
        allowInteractiveChallenge: Boolean = false,
    ): EpisodeAvailability {
        if (provider == "animetosho") return animeTosho.availability(media, count)
        if (provider == "tsukihime") return tsukiHime.availability(media, count)
        if (provider == "animelhd") {
            return runInterruptible(Dispatchers.IO) {
                animeLhd.episodeAvailability(media, allowInteractiveChallenge)
            }
        }
        spanishProviders[provider]?.let { adapter ->
            return runInterruptible(Dispatchers.IO) { adapter.episodeAvailability(media) }
        }
        error("Unsupported native provider catalog: $provider")
    }

    private fun <K, V> boundedMap(maxEntries: Int): MutableMap<K, V> = Collections.synchronizedMap(
        object : LinkedHashMap<K, V>(maxEntries, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, V>?): Boolean =
                size > maxEntries
        },
    )

    private fun megaPlayPageAvailable(page: String): Boolean = page.isNotBlank() &&
        !Regex.cached("""<title>\s*Error\b|\berror-container\b""", RegexOption.IGNORE_CASE).containsMatchIn(page) &&
        (page.data("id") != null || Regex.cached("""<iframe\b[^>]*src=["'][^"']+["']""", RegexOption.IGNORE_CASE).containsMatchIn(page))

    // ---- AniKoto / MegaPlay ---------------------------------------------------------------

    private suspend fun megaPlayRoutes(origin: String, embedUrl: String, pageHtml: String): List<String> {
        megaPlayRouteCache[origin]?.takeIf { SystemClock.elapsedRealtime() < it.expiresAtMs }?.let {
            return it.routes
        }
        val discovered = megaPlayClientScripts(pageHtml, embedUrl)
            .take(MEGAPLAY_SCRIPT_LOOKUPS)
            .firstNotNullOfOrNull { url ->
                runProviderCatching { getText(url, mapOf("Referer" to embedUrl)) }
                    .getOrNull()
                    ?.let(::megaPlaySourceRoutes)
                    ?.takeIf { it.isNotEmpty() }
            }
            ?: return listOf(MEGAPLAY_FALLBACK_ROUTE)
        val routes = (discovered + MEGAPLAY_FALLBACK_ROUTE).distinct()
        megaPlayRouteCache[origin] = MegaPlayRouteSet(
            routes,
            SystemClock.elapsedRealtime() + MEGAPLAY_ROUTE_TTL_MS,
        )
        return routes
    }

    /**
     * The manifest URL in a `getSources` answer, however that answer is carrying it.
     *
     * `sources` is read first and in both of the shapes MegaPlay's own client accepts — an object
     * and a one-element array — because a route that still answers in the clear is cheaper and
     * needs no key. [megaPlayDecryptSources] is the fallback for the shape every route serves
     * today; a blob that will not decrypt is logged rather than swallowed, because that is the next
     * rotation and the symptom it produces is a provider that quietly plays in a WebView.
     */
    private fun megaPlaySourceFile(answer: JsonObject): String? {
        val sources = answer["sources"]
        val plain = when (sources) {
            is JsonObject -> sources.string("file")
            is JsonArray -> (sources.firstOrNull() as? JsonObject)?.string("file")
            else -> null
        }
        if (!plain.isNullOrBlank()) return plain
        val blob = answer.string("enc")?.takeIf { it.isNotBlank() } ?: return null
        val decrypted = megaPlayDecryptSources(blob)
        if (decrypted == null) {
            DiagnosticsLog.event("MegaPlay enc did not decrypt length=${blob.length}")
            return null
        }
        val root = runProviderCatching { json.parseToJsonElement(decrypted) }.getOrNull() as? JsonObject
        val file = root?.string("file")?.takeIf { it.isNotBlank() }
        if (file == null) DiagnosticsLog.event("MegaPlay enc decrypted but named no file")
        return file
    }

    /**
     * Keep a working master's full ladder; try the legacy sibling only after a master failure.
     * Return no native stream when neither playlist works, leaving the embed available.
     */
    private suspend fun megaPlayPlayableUrl(file: String, origin: String): String? {
        val chosen = resolveMegaPlayManifest(file) { getText(it, mapOf("Referer" to "$origin/")) }
        val kind = when (chosen) { null -> "unavailable"; file -> "master"; else -> "legacy" }
        DiagnosticsLog.event("MegaPlay manifest using=$kind")
        return chosen
    }

    private suspend fun megaPlaySources(embed: MegaPlayEmbed): MegaPlayResult {
        MegaPlayCdnHealth.refreshIfNeeded()
        var embedUrl = embed.url
        var page = runProviderCatching { getText(embedUrl, mapOf("Referer" to embed.referer)) }.getOrDefault("")
        val iframe = Regex.cached("""<iframe\b[^>]*src=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
            .find(page)?.groupValues?.get(1)
        if (page.data("id").isNullOrBlank() && !iframe.isNullOrBlank()) {
            embedUrl = NativeProviderParsers.absoluteUrl(embedUrl, iframe)
            page = runProviderCatching { getText(embedUrl, mapOf("Referer" to embed.referer)) }.getOrDefault(page)
        }

        val streams = mutableListOf<StreamItem>()
        val subtitles = mutableListOf<SubtitleItem>()
        val fileId = page.data("id")
        val origin = origin(embedUrl)
        var skip = embed.skip
        if (!fileId.isNullOrBlank()) {
            // Ask each route in turn and keep the first answer that carries a playable file. Routes
            // MegaPlay has retired still answer — with tracks, intro and outro but no file of any
            // kind — so "responded" is not the test; having a file is. The first answer of any kind
            // is still worth keeping for its subtitles and skip marks, which the embed fallback
            // below can use even when no route hands over a stream.
            var metadata: JsonObject? = null
            var sourceFile: String? = null
            for (route in megaPlayRoutes(origin, embedUrl, page)) {
                val answer = runProviderCatching {
                    getJson("$origin/$route?id=${enc(fileId)}&id=${enc(fileId)}", mapOf(
                        "Referer" to "$origin/",
                        "X-Requested-With" to "XMLHttpRequest",
                    )) as? JsonObject
                }.getOrNull() ?: continue
                if (metadata == null) metadata = answer
                val file = megaPlaySourceFile(answer)
                if (!file.isNullOrBlank()) {
                    metadata = answer
                    sourceFile = file
                    break
                }
            }
            val source = metadata
            val playableUrl = sourceFile?.takeIf { it.isNotBlank() }?.let { megaPlayPlayableUrl(it, origin) }
            if (playableUrl != null) {
                streams += stream(playableUrl, "hls", "MegaPlay", "$origin/", active = true)
            }
            (source?.get("tracks") as? JsonArray).orEmpty().forEach { track ->
                val obj = track as? JsonObject ?: return@forEach
                val kind = obj.string("kind")?.lowercase()
                if (kind != null && kind != "captions" && kind != "subtitles") return@forEach
                val file = obj.string("file")?.let { megaPlaySubtitleOnStreamHost(it, playableUrl) } ?: return@forEach
                val item = SubtitleItem(file, obj.string("label") ?: "Subtitle", language(obj.string("label")))
                val isDefault = (obj["default"] as? JsonPrimitive)?.booleanOrNull == true
                if (isDefault) subtitles.add(0, item) else subtitles += item
            }
            skip = skipTimes(source) ?: skip
        }
        return MegaPlayResult(
            embedUrl,
            origin,
            streams.distinctBy { it.url },
            subtitles.distinctBy { it.url },
            skip,
            embedAvailable = megaPlayPageAvailable(page),
        )
    }

    private suspend fun getText(url: String, headers: Map<String, String> = emptyMap()): String =
        suspendCancellableCoroutine { continuation ->
            val builder = Request.Builder().url(url)
                .header("User-Agent", USER_AGENT)
                .header("Accept", "text/html,application/json,*/*")
            headers.forEach(builder::header)
            val call = providerClient.newCall(builder.get().build())
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    continuation.resumeWith(Result.failure(e))
                }

                override fun onResponse(call: Call, response: Response) {
                    try {
                        val body = response.use {
                            if (!response.isSuccessful) {
                                throw IOException("HTTP ${response.code} fetching $url")
                            }
                            response.body?.string().orEmpty()
                        }
                        continuation.resumeWith(Result.success(body))
                    } catch (e: Exception) {
                        continuation.resumeWith(Result.failure(e))
                    }
                }
            })
        }

    private suspend fun getJson(url: String, headers: Map<String, String> = emptyMap()): JsonElement =
        json.parseToJsonElement(getText(url, headers + ("Accept" to "application/json, */*")))

    private fun stream(url: String, type: String, label: String, referer: String?, active: Boolean) = StreamItem(
        url = url,
        type = type,
        quality = label,
        audio = null,
        referer = referer,
        isActive = active,
        width = null,
        height = null,
    )

    private fun skipTimes(root: JsonObject?): SkipTimes? {
        fun range(name: String): Pair<Double?, Double?> {
            val obj = root?.get(name) as? JsonObject
            return (obj?.number("start")) to (obj?.number("end"))
        }
        val intro = range("intro")
        val outro = range("outro")
        if (intro.first == null && intro.second == null && outro.first == null && outro.second == null) return null
        return SkipTimes(intro.first, intro.second, outro.first, outro.second)
    }

    /** Decode Astro's compact `[type, value]` serialization used in 2Dhive component props. */
    private fun language(label: String?): String {
        val text = label?.lowercase() ?: return "und"
        return when {
            text.contains("english") || text == "en" -> "en"
            text.contains("japanese") || text == "ja" -> "ja"
            text.contains("indonesian") || text == "id" -> "id"
            text.contains("thai") || text == "th" -> "th"
            text.contains("arabic") || text == "ar" -> "ar"
            text.contains("french") || text == "fr" -> "fr"
            text.contains("german") || text == "de" -> "de"
            text.contains("spanish") || text == "es" -> "es"
            text.contains("portuguese") || text == "pt" -> "pt"
            text.contains("italian") || text == "it" -> "it"
            text.contains("russian") || text == "ru" -> "ru"
            else -> "und"
        }
    }

    private fun origin(url: String): String = runCatching {
        URI(url).let { "${it.scheme}://${it.authority}" }
    }.getOrDefault(url.substringBefore('/', ""))

    private fun enc(value: String): String = URLEncoder.encode(value, StandardCharsets.UTF_8.name())

    private fun String.data(name: String): String? = Regex("""data-${Regex.escape(name)}=["']([^"']*)["']""", RegexOption.IGNORE_CASE)
        .find(this)?.groupValues?.get(1)?.let(NativeProviderParsers::decodeEntities)

    private fun JsonObject.string(name: String): String? = (this[name] as? JsonPrimitive)?.contentOrNull
    private fun JsonObject.number(name: String): Double? = (this[name] as? JsonPrimitive)?.doubleOrNull

    companion object {
        private const val CATALOG_TIMEOUT_MS = 15_000L

        /**
         * How long one lookup may hold a catalogue lane before it is handed to whoever is next.
         *
         * Deliberately a third of [CATALOG_TIMEOUT_MS]: slower than every provider that answered
         * on the measured cold pass, and short enough that three queued lookups can still run
         * inside one budget. See [withCatalogLane] for what was measured.
         */
        private const val LANE_HOLD_CAP_MS = 5_000L

        /**
         * anikoto reaches its own site as well as the MegaPlay API, and the two use different
         * slugs, so the site's identity is kept under its own name rather than colliding with the
         * provider's.
         */
        private const val ANIKOTO_SITE = "anikoto-site"

        /** The route MegaPlay served for years, kept as the answer when discovery finds nothing. */
        private const val MEGAPLAY_FALLBACK_ROUTE = "stream/getSources"

        /** How many same-origin scripts to open looking for the routes before giving up. */
        private const val MEGAPLAY_SCRIPT_LOOKUPS = 3

        /**
         * The referer a MegaPlay embed page is opened under, whichever provider found it.
         *
         * MegaPlay's `app.main.js` reads `document.referrer`, checks it against its partner list
         * (`/domains`, base64 JSON) and, for anyone else, injects `nekostream.site/mt/3p.js` — an
         * ad loader whose interstitial painted a full-screen "Confirm you're not a robot" QR code
         * over a playing TV episode. The embed used to go out under its own origin, which is not
         * a partner; neither is 2dhive.com. WebView turns a `Referer` handed to `loadUrl` into the
         * document's real referrer, so naming a partner is the whole fix. `hianimes.re` is the
         * one this client already fetches MegaPlay pages under.
         */
        private const val MEGAPLAY_EMBED_REFERER = "https://hianimes.re/"

        /** Routes change on MegaPlay's deploys, so re-reading them twice an hour is plenty. */
        private const val MEGAPLAY_ROUTE_TTL_MS = 30 * 60 * 1000L
        /**
         * Long enough that a binge and a rewatch the next evening cost one lookup between them,
         * short enough to stay well inside the tracks' own life. AniChan stamps a subtitle URL
         * with a fixed calendar expiry rather than a rolling one — every episode of a title
         * measured carried the same date, three weeks out — so a cache measured in weeks would
         * eventually hand the player a link that had already lapsed.
         */
        private const val BORROWED_SUBTITLE_TTL_MS = 3L * 24 * 60 * 60 * 1000

        private const val PROVIDER_HTTP_CALL_TIMEOUT_MS = 15_000L
        private const val PROVIDER_RESPONSE_MAX_BYTES = 8L * 1024L * 1024L
        private val REANIME_BAD_DUB_MUXES = setOf(113415 to 2)
        private const val USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"
    }
}

internal fun animeGgEmbedCanPlay(html: String, hasExtractedMedia: Boolean): Boolean {
    if (hasExtractedMedia) return true
    if (html.isBlank()) return false
    val explicitlyEmpty = Regex(
        """\b(?:var|let|const)\s+videoSources\s*=\s*\[\s*]\s*;?""",
        RegexOption.IGNORE_CASE,
    ).containsMatchIn(html)
    if (explicitlyEmpty) return false
    return html.contains("jwplayer", ignoreCase = true) ||
        Regex.cached("""<iframe\b[^>]*src=["'][^"']+["']""", RegexOption.IGNORE_CASE).containsMatchIn(html)
}
