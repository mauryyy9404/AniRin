package com.anizen.data.settings

import org.junit.Assert.*
import org.junit.Test

class ProviderDefaultsTest {
    @Test fun `new installs and old empty settings disable Bingr`() {
        assertEquals(setOf("bingr"), disabledProvidersWithDefaults(null, false))
        assertEquals(setOf("bingr"), disabledProvidersWithDefaults("", false))
    }

    @Test fun `upgrade preserves other disabled providers`() {
        assertEquals(setOf("animeyt", "bingr"), disabledProvidersWithDefaults(" AnimeYT ", false))
    }

    @Test fun `explicit opt in can enable Bingr and subsequent disabling is respected`() {
        assertEquals(emptySet<String>(), disabledProvidersWithDefaults("", true))
        assertEquals(setOf("bingr"), disabledProvidersWithDefaults("bingr", true))
    }
}
