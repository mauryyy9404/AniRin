package com.anirin.data

import com.anirin.data.model.Category
import com.anirin.data.model.SourceVariant

/** Provider allowlist and playback policies for the currently enabled Spanish source. */
object ProviderCatalog {
    enum class Source { ANIVEXA }

    fun isTorrentProvider(provider: String?): Boolean = provider == "animetosho" || provider == "tsukihime"

    /*
     * Add providers to this allowlist only after verifying Spanish audio or subtitles.
     */
    private val supportedProviders = setOf("animeav1", "jkanime", "animeyt", "tioanime", "animed23", "japanpaw", "animelhd", "cineanime", "bingr", "animetosho", "tsukihime")

    private val embedProviders = setOf("bingr")

    // Only verified Spanish providers are queried and exposed.
    val anivexaProviders = listOf("animeav1", "jkanime", "animeyt", "tioanime", "animed23", "japanpaw", "animelhd", "cineanime", "bingr", "animetosho", "tsukihime")

    /** The declared language is used for source filtering and automatic preference. */
    private val declaredLanguages = mapOf(
        "animeav1" to "Spanish",
        "jkanime" to "Spanish",
        "animeyt" to "Spanish",
        "tioanime" to "Spanish",
        "animetosho" to "Spanish",
        "tsukihime" to "Spanish",
        "animed23" to "Spanish",
        "japanpaw" to "Spanish",
        "animelhd" to "Spanish",
        "cineanime" to "Spanish",
        "bingr" to "Spanish",
    )

    fun isSpanishProvider(provider: String): Boolean = provider.trim().lowercase() in supportedProviders

    /**
     * Servers whose stream URLs expire soon after being minted.
     *
     * A failure on one of these is first answered by resolving the same server again, rather than
     * by moving to a different one — which would trade the audio the viewer chose for whatever the
     * next server speaks. That holds for a paused or long-queued download, whose stored playlist URL
     * has lapsed ([com.anirin.playback.EpisodeDownloads]), and for playback resumed after a long
     * pause ([com.anirin.ui.watch.WatchViewModel.onPlaybackError]).
     *
     * kartoons: each `/links` call mints new proxy ids, and two minted at 03:41 on 2026-10-03 both
     * answered 404 by 04:13 while the account token stayed good.
     */
    private val shortLivedStreamUrls = setOf("kartoons", "jkanime", "animelhd", "cineanime")

    fun hasShortLivedStreamUrls(provider: String): Boolean = provider.lowercase() in shortLivedStreamUrls

    fun declaredLanguage(provider: String): String? = declaredLanguages[provider.lowercase()]

    /** The unique server that is in [language], if there is exactly one; see [declaredLanguage]. */
    fun providerForLanguage(language: String?): String? {
        val matches = declaredLanguages.filterValues { it.equals(language, ignoreCase = true) }.keys
        return matches.singleOrNull()
    }

    /**
     * Providers whose catalogue only ever covers one country of origin, and the country it covers.
     *
     * Animekhor is a donghua site and nothing else: searching it for "Solo Leveling" returns "Not
     * Found" while "Battle Through the Heavens" returns nine entries. Without this gate it would
     * take a lane in the sixteen-provider fan-out on every Japanese title in the app — a
     * guaranteed miss, competing for the semaphore with servers that can actually answer.
     *
     * Keyed on AniList's `countryOfOrigin`, which is the only field that separates donghua from
     * anime; genre and studio do not.
     */
    private val countryLockedProviders = mapOf("animekhor" to "CN")

    /**
     * [providers] narrowed to those that can serve a title from [countryOfOrigin].
     *
     * An unknown country lets everything through. `countryOfOrigin` is absent from every [Media]
     * cached before the field was requested, so gating on it strictly would hide Animekhor from
     * donghua for the life of the 24h media cache; letting the unknowns through costs at most one
     * wasted search per title, which the provider's own negative cache then remembers.
     */
    fun providersForCountry(providers: List<String>, countryOfOrigin: String?): List<String> {
        if (countryOfOrigin.isNullOrBlank()) return providers
        return providers.filter { provider ->
            val required = countryLockedProviders[provider] ?: return@filter true
            required.equals(countryOfOrigin, ignoreCase = true)
        }
    }

    /**
     * Providers that only ever carry adult material. They are dropped from every catalog and from
     * the server picker while "Hide adult content" is on, so a viewer who has not opted in is
     * never offered one — even on a title that happens to match by name.
     */
    val adultProviders = emptySet<String>()

    fun isAdultOnly(provider: String): Boolean = provider in adultProviders

    /** The providers to query for [hideAdult]; the adult-only ones drop out when it is set. */
    fun anivexaProvidersFor(hideAdult: Boolean): List<String> =
        if (hideAdult) anivexaProviders.filterNot(::isAdultOnly) else anivexaProviders

    /**
     * [providers] without the servers the viewer switched off in Settings.
     *
     * [disabled] is passed in rather than read from the settings store so this file keeps deciding
     * only what a provider *is*, and so a caller has to name the set it is filtering against —
     * the same shape as [providersForCountry] and [anivexaProvidersFor] above.
     */
    fun enabledProviders(providers: List<String>, disabled: Set<String>): List<String> =
        if (disabled.isEmpty()) providers else providers.filterNot { it.lowercase() in disabled }

    /**
     * A short, order-independent stamp of a provider list, for cache keys that are only valid for
     * the list that produced them. Names are what identifies a provider here, so renaming one is
     * meant to invalidate too; the digest keeps the key short rather than carrying all sixteen.
     */
    fun fingerprint(providers: List<String>): String =
        providers.sorted().joinToString(",").hashCode().toUInt().toString(36)

    // Providers whose resolution can require browser state rather than plain HTTP, and which
    // therefore need a browser's budget rather than a scraper's — and no speculative background
    // resolves, because the engine each needs is a single shared one.
    //
    // They land here for different reasons. ReAnime drives a hidden player, which must not compete
    // with playback for the decoder. AnimePahe never plays anything, but its whole resolver is a
    // WebView (see PaheBridge: the zone binds its clearance to the engine that earned it), and
    // leaving it out of this set was worth an 8-second scraper budget for a chain that has to fetch
    // a play page and then *navigate* to a kwik embed. Measured 2026-09-10 on a Galaxy S25: the
    // catalogue answered in 2.0s and the stream resolve was cut off at 8.0s in the same run.
    //
    // hanime is the same case as AnimePahe and was missing here for the same reason — it was only
    // ever reached through its own bridge, so nothing made the omission visible until its stream
    // resolution was fixed and started being cut off instead of failing outright. Its page has to
    // hydrate before the WASM handshake it exists to observe will even run; measured on a Galaxy
    // S25 the resolve was cut off at exactly 8.0s having loaded the page and installed its hook.
    val webViewResolverProviders = emptySet<String>()

    /**
     * Servers whose one stream carries several audio tracks rather than a stream per category.
     *
     * Sub and dub are the same file here, so choosing between them is a track change the player
     * makes — see `PlayerSurface.applyCategoryAudioPreference`, which reads the category and picks
     * the matching track once the stream's tracks are published.
     */
    val multiAudioProviders = setOf("reanime", "kaa", "japanpaw", "cineanime", "bingr")

    /**
     * The [multiAudioProviders] whose *catalog* cannot express a dub either, so a dub request has
     * to be looked up under sub.
     *
     * This is not the same question as carrying several audio tracks, and conflating the two was
     * wrong for ReAnime. Its catalog does distinguish: `api/v1/search` reports `dubbed` separately
     * from `subbed` — Solo Leveling 12/12, Gintama 200/0 — and `api/flix` returns
     * `dataType:"dub"` rows only when that count is non-zero (verified live 2026-09-03, Gintama
     * and Bakemonogatari return sub rows only). Redirecting it therefore did two kinds of harm:
     * the dub request lost the one thing that marks a dub, the `a=1` audio-track index the site
     * appends, and a fallback could land on a title ReAnime has no dub for at all and play
     * Japanese under a DUB label — the exact outcome the redirect was written to avoid.
     *
     * KickAssAnime keeps it: that is the server the original report came from, where an English
     * track sat in the player's audio menu on an episode the catalog listed only under sub.
     */
    private val dubUncatalogedProviders = setOf("kaa", "bingr")

    /**
     * Which catalog category to search for [category] on [provider].
     *
     * Everything resolves under the category asked for, except a dub request on a server that
     * cannot list one, which resolves its sub entry — the same file — and lets the player select
     * the English track.
     */
    fun dubCapableCategory(provider: String, category: Category): Category =
        if (category == Category.DUB && provider.lowercase() in dubUncatalogedProviders) Category.SUB else category

    /** Any source lookup that must create a hidden browser, regardless of returned stream type. */
    fun requiresResolverWebView(provider: String): Boolean =
        provider in webViewResolverProviders

    // Only measured quick sources receive the speed badge and speed-first playback ordering.
    val fastAnivexaProviders = listOf("animeav1")

    /**
     * Providers queried alongside the first-playback path so their episode rows can arrive early.
     * This is deliberately separate from [fastAnivexaProviders]: early catalog discovery does
     * not claim that resolving or streaming from a provider is fast. Quota-limited providers are
     * discovered by the supplemental pass or when explicitly selected.
     */
    val earlyCatalogAnivexaProviders = listOf("animeav1", "cineanime", "bingr")

    /** Quota-limited hosts remain selectable, but automatic playback tries them as a last resort. */
    val automaticFallbackProviders = setOf("japanpaw")

    /** Number of Anivexa providers allowed into the first catalog wave. */
    const val EARLY_CATALOG_PROVIDER_LIMIT = 5

    /**
     * Fast providers that are currently unreliable. They stay selectable and keep their place in
     * the catalogue; they just lose the ⚡ badge and the speed-first sort, so nothing puts them
     * ahead of a server that works.
     *
     * Empty right now. hop was demoted 2026-08-04 — pinned resolves failed on all three titles
     * measured (Grand Blue S3, One Piece, Skeleton Knight) in 176-316ms, failing fast enough that
     * it never showed up as a timeout — and restored 2026-09-09, when pinned resolves succeeded on
     * three titles including One Piece from that same set: Daemons of the Shadow Realm ep22
     * (hls=2, 14 subtitle tracks), Attack on Titan ep1, One Piece ep1. Every one chose a native HLS
     * stream from `hls.krussdomi.com` rather than falling back to an embed, which is more than the
     * demotion asked for.
     *
     * Leaving the mechanism in place deliberately: it is how a provider gets held back without
     * being taken away from anyone who has pinned it, and Miruro's own ordering (see
     * [miruroOrder]) cannot express "ranked second but currently broken".
     *
     * zoko, 2026-09-26, on viewer reports of heavy buffering on TV and phone. Its catalogue is as
     * quick as ever; its video is not. Segments Cloudflare has cached arrive at 6-88 Mbit/s, but a
     * segment it has not (cf-cache-status MISS) comes from the origin at 0.3-1.1 Mbit/s — 0.3-0.7x
     * realtime for a stream declaring 5.3 Mbit/s. An episode's opening is usually cached because
     * everyone starts there, so it starts well and then stalls a few minutes in. Measured from a
     * desktop over six titles (Frieren 3, One Piece 1100, Cowboy Bebop 7 and 9, 6702/13-14): every
     * MISS below realtime. Fetching 8 segments at once only reached 1.05-1.85x, so parallelism is
     * not a dependable fix, and most titles publish a single 1080p rendition, so there is no lower
     * one to fall back to. Restore it when a MISS segment comes in faster than its own duration.
     */
    private val degradedFastProviders = setOf("zoko")

    // Providers that consistently resolve and start quickly: the Miruro pipe's native HLS set
    // (one pipe call away) and the API-backed Anivexa lookups. Embeds and full-page scrapers
    // are excluded. Drives the ⚡ badge and the speed-first sort below.
    // An embed the app can resolve natively is no longer paying an embed's cost, so it belongs
    // here with the rest: `twin` is one pipe call plus a single ~1.0s HTTP GET, the same shape as
    // the native Miruro set beside it, and the WebView it used to need was the whole reason embeds
    // were excluded. Its parent bonk is already in this set on exactly that reasoning.
    val fastProviders: Set<String> = fastAnivexaProviders.toSet()

    fun isFast(provider: String): Boolean = provider in fastProviders

    fun supportsOfflineDownload(provider: String): Boolean =
        isSpanishProvider(provider) && !isTorrentProvider(provider) && provider !in setOf("animeyt", "tioanime", "animed23", "animelhd", "cineanime") &&
            isNative(provider)

    /** Default source order when no server has been pinned. */
    val defaultPriority = listOf("animeav1", "bingr", "jkanime", "tioanime", "animeyt", "animed23", "japanpaw", "animelhd", "cineanime", "animetosho", "tsukihime")

    /** Position in [defaultPriority], or [Int.MAX_VALUE] for a server it does not name. */
    fun defaultPriorityRank(provider: String): Int =
        defaultPriority.indexOf(provider.lowercase()).let { if (it >= 0) it else Int.MAX_VALUE }

    // The picker contains the active Spanish-language sources only.
    private val leaders = defaultPriority
    private val order = leaders +
        anivexaProviders.filterNot { it in leaders }
            .sortedByDescending { it in fastProviders }

    /**
     * Native servers that belong to one catalogue-native title and nothing else. They resolve like
     * any Anivexa provider but stay out of [anivexaProviders], because that list is the fan-out
     * asked about every title in the app — a lane spent on each of them for a guaranteed miss.
     */

    /** Guards persisted watch routes and preferences against providers removed in app updates. */
    fun isSupportedProvider(provider: String): Boolean {
        val normalized = provider.trim().lowercase()
        return normalized in anivexaProviders
    }

    fun sourceOf(@Suppress("UNUSED_PARAMETER") provider: String): Source = Source.ANIVEXA

    /** Exact source choices for one audio category, in the provider's preferred order. */
    fun sourceVariants(@Suppress("UNUSED_PARAMETER") provider: String, category: Category): List<SourceVariant> = when (category) {
        Category.DUB -> listOf(SourceVariant.DUB)
        Category.SUB -> listOf(SourceVariant.GENERIC_SUB)
    }

    fun isEmbed(provider: String): Boolean = provider in embedProviders
    fun isNative(provider: String): Boolean = !isEmbed(provider)

    fun sortKey(provider: String): Int =
        order.indexOf(provider).let { if (it >= 0) it else Int.MAX_VALUE }

    /** Every server a user can pin in Settings, in the same order the player's picker shows. */
    fun selectableProviders(hideAdult: Boolean): List<String> =
        order.filter(::isSpanishProvider)

    fun label(provider: String): String = when (provider) {
        // Gone as a server (2026-10-03), kept so a download made from it still names its source.
        "anibd" -> "AniBD"
        "anidbapp" -> "AniDB App"
        "2dhive" -> "2Dhive"
        "allanime" -> "MKissa (AllAnime)"
        "animepahe" -> "AnimePahe"
        "animeheaven" -> "AnimeHeaven"
        // The only provider here whose own name is in a script most of this app's viewers cannot
        // read, and "稀饭动漫 (XFDM)" tells them nothing about what they are choosing. Named in the
        // style of the pipe servers instead — bee, hop, kiwi, nun — which reach the same fallthrough
        // below. The *id* stays `xfdm`, so diagnostics, cache keys and the catalogue log still name
        // the site being scraped.
        "xfdm" -> "Lili"
        "anichan" -> "AniChan"
        "animeav1" -> "AnimeAV1 (Español)"
        "jkanime" -> "JKAnime (Español)"
        "animeyt" -> "AnimeYT (Sub Español)"
        "tioanime" -> "TioAnime (Sub Español)"
        "animetosho" -> "AnimeTosho"
        "tsukihime" -> "TsukiHime"
        "animed23" -> "AnimeD23 (Latino/Sub)"
        "japanpaw" -> "JapanPaw (Latino/Sub)"
        "animelhd" -> "AnimeLHD (Latino/Sub)"
        "cineanime" -> "CineAnime (Latino/Sub)"
        "bingr" -> "Bingr (Multi-Audio/Subs)"
        // Named in the AnimeAV1 style, because "AnimeRift" alone says nothing about the one thing
        // that makes it worth a picker row.
        "rift" -> "AnimeRift (Arabic)"
        "anipm" -> "Ani.pm"
        "animeonsen" -> "AnimeOnsen"
        "animekai" -> "AnimeKai"
        "kaa" -> "KickAssAnime"
        "animedekho" -> "AnimeDekho"
        // Named in the AnimeAV1 style: the site's own name says nothing about what makes it worth
        // a picker row, and here that is the Hindi audio every stream carries.
        "kartoons" -> "Kartoons (Hindi)"
        "animekhor" -> "AnimeKhor"
        "toonhub" -> "ToonHub4u"
        "rareanimes" -> "RareAnimes"
        "uniquestream" -> "UniqueStream"
        else -> provider.replaceFirstChar { it.uppercase() }
    }
}
