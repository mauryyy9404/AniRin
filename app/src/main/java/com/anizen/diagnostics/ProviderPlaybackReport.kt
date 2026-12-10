package com.anizen.diagnostics

import com.anizen.BuildConfig
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import android.os.SystemClock

/** Small, in-memory playback trace for diagnosing provider failures in debug builds. */
object ProviderPlaybackReport {
    private const val MAX_EVENTS = 96
    private val events = ArrayDeque<Entry>()
    // Keep the latest result of each catalogue stage when stream URLs fill the event ring.
    private val catalogResults = linkedMapOf<String, Entry>()
    private var activeAniListId: Int? = null
    private var activeEpisode: String? = null
    private var startedAt: Long = 0
    private var startedRealtimeMs: Long = 0
    private val resolvedAtByProviderMs = mutableMapOf<String, Long>()
    private val firstFrameRecorded = mutableSetOf<String>()
    /** Session-only measurements: actual rendered picture, retained while the Debug process lives. */
    private val firstFrameSamples = linkedMapOf<String, ArrayDeque<FirstFrameSample>>()

    private data class FirstFrameSample(
        val totalMs: Long,
        val afterResolveMs: Long?,
    )

    private data class Entry(
        val provider: String,
        val stage: String,
        val outcome: String,
        val detail: String,
        val elapsedMs: Long,
        /** Raw stream URLs are deliberately limited to this local Debug report. */
        val streamUrl: String? = null,
    )

    data class StreamUrl(
        val url: String,
        val type: String,
        val quality: String?,
        val active: Boolean,
    )

    @Synchronized
    fun begin(anilistId: Int, episode: String) {
        if (!BuildConfig.DEBUG) return
        events.clear()
        catalogResults.clear()
        activeAniListId = anilistId
        activeEpisode = episode
        startedAt = System.currentTimeMillis()
        startedRealtimeMs = SystemClock.elapsedRealtime()
        resolvedAtByProviderMs.clear()
        firstFrameRecorded.clear()
        add("AniZen", "reproducción", "iniciada", "AniList=$anilistId, episodio=$episode")
    }

    @Synchronized
    fun beginEpisodeIfChanged(anilistId: Int, episode: String) {
        if (!BuildConfig.DEBUG) return
        if (activeAniListId != anilistId || activeEpisode != episode) begin(anilistId, episode)
    }

    @Synchronized
    fun catalogReady(anilistId: Int, episode: String) {
        if (!BuildConfig.DEBUG || activeAniListId != anilistId || !sameEpisode(activeEpisode, episode)) return
        val elapsed = (SystemClock.elapsedRealtime() - startedRealtimeMs).coerceAtLeast(0L)
        DiagnosticsLog.event(
            category = "playback", name = "playback.catalog.ready",
            attributes = mapOf("anilistId" to anilistId, "episode" to episode, "totalMs" to elapsed),
        )
    }

    @Synchronized
    fun catalogStage(
        provider: String,
        anilistId: Int,
        stage: String,
        outcome: String,
        detail: String = "",
    ) {
        if (!BuildConfig.DEBUG || activeAniListId != anilistId) return
        add(provider, "catálogo/$stage", outcome, detail)
    }

    @Synchronized
    fun catalogAvailability(provider: String, anilistId: Int, sub: Set<Int>, dub: Set<Int>) {
        if (!BuildConfig.DEBUG || activeAniListId != anilistId) return
        val episode = activeEpisode?.toDoubleOrNull()
        val subHas = episode?.takeIf { it % 1.0 == 0.0 }?.toInt()?.let(sub::contains)
        val dubHas = episode?.takeIf { it % 1.0 == 0.0 }?.toInt()?.let(dub::contains)
        add(
            provider,
            "catálogo/episodio",
            if (subHas == true || dubHas == true) "disponible" else "sin coincidencia",
            "SUB=${subHas?.let { if (it) "sí" else "no" } ?: "?"}, " +
                "DUB=${dubHas?.let { if (it) "sí" else "no" } ?: "?"}; " +
                "episodios SUB=${sub.size}, DUB=${dub.size}",
        )
    }

    @Synchronized
    fun source(
        anilistId: Int,
        episode: String,
        provider: String,
        stage: String,
        outcome: String,
        detail: String = "",
    ) {
        if (!BuildConfig.DEBUG || activeAniListId != anilistId || !sameEpisode(activeEpisode, episode)) return
        if (outcome == "resuelto" && '/' !in stage) {
            val now = SystemClock.elapsedRealtime()
            resolvedAtByProviderMs[providerKey(provider)] = now
            DiagnosticsLog.event(
                category = "playback", name = "playback.source.ready",
                attributes = mapOf(
                    "anilistId" to anilistId, "episode" to episode, "provider" to providerKey(provider),
                    "stage" to stage, "totalMs" to (now - startedRealtimeMs).coerceAtLeast(0L),
                ),
            )
        }
        add(provider, "resolución/$stage", outcome, detail)
    }

    @Synchronized
    fun firstFrameRendered(anilistId: Int, episode: String, provider: String, mediaId: String) {
        if (!BuildConfig.DEBUG || activeAniListId != anilistId || !sameEpisode(activeEpisode, episode)) return
        val normalizedProvider = providerKey(provider)
        val sampleKey = "$normalizedProvider|${mediaId.hashCode()}"
        if (!firstFrameRecorded.add(sampleKey)) return

        val now = SystemClock.elapsedRealtime()
        val totalMs = (now - startedRealtimeMs).coerceAtLeast(0L)
        val afterResolveMs = resolvedAtByProviderMs[normalizedProvider]
            ?.let { (now - it).coerceAtLeast(0L) }
        DiagnosticsLog.event(
            category = "playback", name = "playback.first.frame",
            attributes = mapOf(
                "anilistId" to anilistId, "episode" to episode, "provider" to normalizedProvider,
                "totalMs" to totalMs, "afterResolveMs" to afterResolveMs,
            ),
        )
        val samples = firstFrameSamples.getOrPut(normalizedProvider) { ArrayDeque() }
        while (samples.size >= MAX_FIRST_FRAME_SAMPLES) samples.removeFirst()
        samples.addLast(FirstFrameSample(totalMs, afterResolveMs))
        add(
            provider,
            "reproductor/primer_fotograma",
            "mostrado",
            "desde inicio=${totalMs}ms" + (afterResolveMs?.let { ", desde enlace=${it}ms" } ?: ""),
        )
    }

    @Synchronized
    fun playerError(anilistId: Int, episode: String, provider: String, detail: String) {
        if (!BuildConfig.DEBUG || activeAniListId != anilistId || !sameEpisode(activeEpisode, episode)) return
        add(provider, "reproductor", "error", detail)
    }

    @Synchronized
    fun resolvedStreamUrls(
        anilistId: Int,
        episode: String,
        provider: String,
        variant: String,
        streams: List<StreamUrl>,
    ) {
        if (!BuildConfig.DEBUG || activeAniListId != anilistId || !sameEpisode(activeEpisode, episode)) return
        streams.sortedByDescending { it.active }.take(MAX_STREAM_URLS).forEachIndexed { index, stream ->
            if (stream.url.isBlank()) return@forEachIndexed
            val status = when {
                stream.active -> "activa"
                else -> "alternativa ${index + 1}"
            }
            add(
                provider,
                "resolución/$variant/url",
                status,
                "tipo=${stream.type}, calidad=${stream.quality ?: "s/d"}",
                streamUrl = DiagnosticRedactor.redactUrl(stream.url),
            )
        }
    }

    @Synchronized
    fun report(anilistId: Int, episode: String, currentProvider: String, options: List<String>): String {
        if (!BuildConfig.DEBUG) return ""
        val rows = (catalogResults.values + events.toList()).distinct().sortedBy { it.elapsedMs }
        val date = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(startedAt))
        val reportId = activeAniListId ?: anilistId
        val reportEpisode = activeEpisode ?: episode
        return buildString {
            appendLine("AniZen · diagnóstico de proveedores (Debug)")
            appendLine("AniList: $reportId · Episodio: $reportEpisode · Actual: $currentProvider")
            appendLine("Inicio: $date")
            appendLine()
            if (options.isNotEmpty()) appendLine("Proveedores mostrados: ${options.distinct().joinToString()}")
            appendLine("Velocidad real (Debug; muestras de esta sesión de app; menos ms = más rápido):")
            if (firstFrameSamples.isEmpty()) {
                appendLine("Aún no hay primeros fotogramas medidos.")
            } else {
                firstFrameSamples.entries
                    .map { (provider, samples) -> provider to samples.toList() }
                    .sortedBy { (_, samples) -> samples.map { it.totalMs }.median() }
                    .forEach { (provider, samples) ->
                        val totalMedian = samples.map { it.totalMs }.median()
                        val afterResolve = samples.mapNotNull { it.afterResolveMs }.medianOrNull()
                        appendLine(
                            "$provider: mediana=${totalMedian}ms, n=${samples.size}" +
                                (afterResolve?.let { "; enlace→imagen=${it}ms" } ?: ""),
                        )
                    }
            }
            appendLine("La mediana desde inicio mide la espera visible total; enlace→imagen separa la carga del reproductor.")
            if (rows.isEmpty()) appendLine("Aún no se registraron eventos.")
            rows.groupBy { it.provider }.forEach { (provider, providerRows) ->
                appendLine("[$provider]")
                providerRows.forEach { row ->
                    append("+${row.elapsedMs} ms · ${row.stage}: ${row.outcome}")
                    if (row.detail.isNotBlank()) append(" · ${row.detail}")
                    row.streamUrl?.let { append(" · URL=$it") }
                    appendLine()
                }
            }
        }.trimEnd()
    }

    private fun add(provider: String, stage: String, outcome: String, detail: String, streamUrl: String? = null) {
        val safeDetail = DiagnosticRedactor.redactText(detail).replace(Regex("\\s+"), " ").take(220)
        while (events.size >= MAX_EVENTS) events.removeFirst()
        val entry = Entry(
            provider = provider.take(48),
            stage = stage.take(48),
            outcome = outcome.take(48),
            detail = safeDetail,
            elapsedMs = (System.currentTimeMillis() - startedAt).coerceAtLeast(0),
            streamUrl = streamUrl,
        )
        events.addLast(entry)
        if (stage.startsWith("catálogo/")) {
            val key = "${entry.provider}/${entry.stage}"
            catalogResults.remove(key)
            catalogResults[key] = entry
            if (catalogResults.size > MAX_EVENTS) catalogResults.remove(catalogResults.keys.first())
        }
    }

    private fun sameEpisode(first: String?, second: String): Boolean {
        val a = first?.toDoubleOrNull()
        val b = second.toDoubleOrNull()
        return if (a != null && b != null) a == b else first == second
    }

    private fun providerKey(provider: String): String = provider.trim().lowercase(Locale.ROOT)

    private fun List<Long>.median(): Long = medianOrNull() ?: 0L

    private fun List<Long>.medianOrNull(): Long? {
        if (isEmpty()) return null
        val sorted = sorted()
        val middle = sorted.size / 2
        return if (sorted.size % 2 == 1) sorted[middle]
        else (sorted[middle - 1] + sorted[middle]) / 2
    }

    private const val MAX_STREAM_URLS = 8
    private const val MAX_FIRST_FRAME_SAMPLES = 30
}
