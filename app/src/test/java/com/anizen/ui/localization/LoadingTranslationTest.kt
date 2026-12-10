package com.anizen.ui.localization

import com.anizen.data.settings.MenuLanguage
import org.junit.Assert.*
import org.junit.Test

class LoadingTranslationTest {
    private val messages = listOf(
        "Finding a source for this episode.\nThe first playable server starts now; more options are checked after playback begins.",
        "The main source looks down right now. Trying other sources…",
        "Still looking — checking the remaining servers…",
        "Opening in external video player…",
        "Loading episodes…",
        "Checking what this server offers…",
        "Checking servers for languages…",
    )

    @Test fun `loading messages follow explicit Spanish even on an English device`() {
        messages.forEach { assertNotEquals(it, translateUiText(it, MenuLanguage.SPANISH.usesSpanish("en"))) }
    }

    @Test fun `English remains English and system setting follows the device`() {
        messages.forEach { assertEquals(it, translateUiText(it, MenuLanguage.ENGLISH.usesSpanish("es"))) }
        assertFalse(MenuLanguage.SYSTEM.usesSpanish("en"))
        assertTrue(MenuLanguage.SYSTEM.usesSpanish("es"))
    }
}
