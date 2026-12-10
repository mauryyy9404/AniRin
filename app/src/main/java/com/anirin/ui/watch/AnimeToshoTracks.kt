package com.anirin.ui.watch

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import com.anirin.playback.ANIMETOSHO_SCHEME
import com.anirin.ui.torrent.AnimeToshoSource
import java.util.Locale

private fun trackLanguage(format: Format): String =
    format.language.orEmpty().lowercase(Locale.ROOT).substringBefore('-')

@OptIn(UnstableApi::class)
internal fun animeToshoTrackName(format: Format, mediaId: String?, type: Int): String? {
    val uri = mediaId?.let(Uri::parse) ?: return null
    if (uri.scheme != ANIMETOSHO_SCHEME) return null
    val ids = uri.getQueryParameter(if (type == C.TRACK_TYPE_AUDIO) "audioIds" else "textIds")
        .orEmpty().split(',').filter(String::isNotBlank).toSet()
    return when {
        isLatinTrack(format, ids) -> "Español latino"
        castilian.containsMatchIn(format.label.orEmpty()) ||
            format.language.equals("es-ES", ignoreCase = true) -> "Español de España"
        trackLanguage(format) in setOf("es", "spa") -> "Español sin región confirmada"
        else -> null
    }
}

private val castilian = Regex("""(?i)\b(?:castellano|castilian|(?:spanish|español)[ (]+(?:spain|españa)|es[-_]es)\b""")

private fun isLatinTrack(format: Format, ids: Set<String>): Boolean {
    val label = format.label.orEmpty()
    val spanish = trackLanguage(format) in setOf("es", "spa")
    return AnimeToshoSource.isLatinSpanish(format.language.orEmpty()) ||
        AnimeToshoSource.isLatinSpanish(label) ||
        (spanish && (AnimeToshoSource.isLatinRegion(label) || format.id in ids))
}

@OptIn(UnstableApi::class)
internal fun applyAnimeToshoTracks(player: Player, tracks: Tracks, streamId: String): Boolean {
    val uri = Uri.parse(streamId)
    if (uri.scheme != ANIMETOSHO_SCHEME) return false
    val dubbed = uri.getQueryParameter("audio") == "dub"
    val builder = player.trackSelectionParameters.buildUpon()
    for ((type, idsParam) in listOf(C.TRACK_TYPE_AUDIO to "audioIds", C.TRACK_TYPE_TEXT to "textIds")) {
        val ids = uri.getQueryParameter(idsParam).orEmpty().split(',').filter(String::isNotBlank).toSet()
        val formats = tracks.groups.filter { it.type == type }.flatMap { group ->
            (0 until group.length).filter { group.isTrackSupported(it) }.map { group to it }
        }
        val selection = formats.firstOrNull { (group, index) ->
            val format = group.getTrackFormat(index)
            if (type == C.TRACK_TYPE_AUDIO && !dubbed) trackLanguage(format) in setOf("ja", "jpn")
            else isLatinTrack(format, ids)
        } ?: formats.firstOrNull { (group, index) ->
            type == C.TRACK_TYPE_TEXT && !dubbed && trackLanguage(group.getTrackFormat(index)) in setOf("es", "spa")
        }
        val (group, index) = selection ?: return false
        builder.clearOverridesOfType(type)
        builder.setTrackTypeDisabled(type, false)
        builder.setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, index))
    }
    player.trackSelectionParameters = builder.build()
    return true
}
