package com.anirin.diagnostics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProviderPlaybackReportTest {
    @Test
    fun copiedReportOmitsPlaybackCredentialsAndTorrentIdentifiers() {
        ProviderPlaybackReport.begin(195604, "3")
        ProviderPlaybackReport.resolvedStreamUrls(
            195604, "3", "other", "sub",
            listOf(
                ProviderPlaybackReport.StreamUrl(
                    "https://user:password@example.invalid/private-title/master.m3u8?t=signed-value",
                    "hls", "1080p", true,
                ),
                ProviderPlaybackReport.StreamUrl(
                    "magnet:?xt=urn:btih:private-hash&dn=private-title",
                    "torrent", null, false,
                ),
            ),
        )

        val report = ProviderPlaybackReport.report(195604, "3", "other", emptyList())
        assertTrue(report.contains("URL=https://example.invalid/<redacted>"))
        assertTrue(report.contains("URL=<redacted-url>"))
        assertFalse(report.contains("user:password"))
        assertFalse(report.contains("private-title"))
        assertFalse(report.contains("signed-value"))
        assertFalse(report.contains("private-hash"))
    }

    @Test
    fun catalogFailureSurvivesManyResolvedStreamUrls() {
        ProviderPlaybackReport.begin(195604, "3")
        ProviderPlaybackReport.catalogStage("animelhd", 195604, "catalog_access", "verification_required")
        ProviderPlaybackReport.catalogStage("animelhd", 195604, "provider_lookup", "error", "CloudflareChallengeNotSolvedException")
        repeat(120) {
            ProviderPlaybackReport.resolvedStreamUrls(
                195604, "3", "other", "sub",
                listOf(ProviderPlaybackReport.StreamUrl("https://example.invalid/$it", "embed", null, true)),
            )
        }
        val report = ProviderPlaybackReport.report(195604, "3", "other", emptyList())
        assertTrue(report.contains("catálogo/catalog_access: verification_required"))
        assertTrue(report.contains("catálogo/provider_lookup: error"))
        ProviderPlaybackReport.begin(195604, "4")
        assertFalse(ProviderPlaybackReport.report(195604, "4", "other", emptyList()).contains("verification_required"))
    }

    @Test
    fun retainedCatalogEventIsPrintedOnceAndUsesLatestResultAfterEviction() {
        ProviderPlaybackReport.begin(195604, "3")
        ProviderPlaybackReport.catalogStage("animelhd", 195604, "provider_lookup", "error")
        ProviderPlaybackReport.catalogStage("animelhd", 195604, "provider_lookup", "recovered")
        repeat(120) { ProviderPlaybackReport.source(195604, "3", "other", "sub", "resuelto") }
        val report = ProviderPlaybackReport.report(195604, "3", "other", emptyList())
        assertFalse(report.contains("catálogo/provider_lookup: error"))
        assertEquals(1, Regex("catálogo/provider_lookup: recovered").findAll(report).count())
    }
}
