package com.anirin.data

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OfflineDownloadEligibilityTest {
    @Test
    fun eligiblePlaybackProviderCanBeSaved() {
        assertTrue(ProviderCatalog.supportsOfflineDownload("animeav1"))
        assertFalse(ProviderCatalog.isSupportedProvider("twin"))
    }
}