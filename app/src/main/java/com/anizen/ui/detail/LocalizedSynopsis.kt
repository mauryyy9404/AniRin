package com.anizen.ui.detail

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.anizen.data.AppGraph
import com.anizen.data.model.Media
import com.anizen.ui.localization.LocalMenuLanguage

/** Use TMDB's Spanish text when available; otherwise preserve the catalogue's own synopsis. */
@Composable
internal fun rememberLocalizedSynopsis(media: Media): String {
    val useSpanish = LocalMenuLanguage.current.usesSpanish()
    var synopsis by remember(media.id, media.description, useSpanish) {
        mutableStateOf(media.description.orEmpty())
    }

    LaunchedEffect(media.id, media.description, useSpanish) {
        synopsis = media.description.orEmpty()
        if (useSpanish) {
            AppGraph.repository.spanishSynopsis(media)?.let { synopsis = it }
        }
    }

    return synopsis
}
