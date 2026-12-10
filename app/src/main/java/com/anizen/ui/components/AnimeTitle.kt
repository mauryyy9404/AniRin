package com.anizen.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import com.anizen.data.model.MediaTitle
import com.anizen.data.settings.AnimeTitleLanguage
import com.anizen.data.settings.SettingsStore

/** Uses the viewer's title preference while preserving Romaji as the missing-English fallback. */
@Composable
internal fun MediaTitle.displayTitle(): String {
    val language by SettingsStore.animeTitleLanguage.collectAsState()
    return when (language) {
        AnimeTitleLanguage.ROMAJI -> romajiPreferred
        AnimeTitleLanguage.ENGLISH -> english?.takeIf(String::isNotBlank) ?: romajiPreferred
    }
}
