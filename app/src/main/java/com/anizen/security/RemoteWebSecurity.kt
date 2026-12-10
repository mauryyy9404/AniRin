package com.anizen.security

import android.webkit.WebSettings
import android.webkit.WebView
import com.anizen.BuildConfig
import java.net.InetAddress
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Restrict device access without changing remote cookies, JavaScript or media support. */
@Suppress("DEPRECATION")
internal fun configureRemoteWebSettings(settings: WebSettings) {
    settings.allowFileAccess = false
    settings.allowContentAccess = false
    settings.allowFileAccessFromFileURLs = false
    settings.allowUniversalAccessFromFileURLs = false
    settings.setGeolocationEnabled(false)
    // Only called after a WebView exists; do not initialize Chromium during app startup.
    if (!BuildConfig.DEBUG) WebView.setWebContentsDebuggingEnabled(false)
}

/** Reject local endpoints or credentials injected by a remote frame into native media playback. */
internal fun isRemoteMediaUrl(raw: String): Boolean {
    if (raw.length !in 1..8_192 || raw.any { it <= '\u0020' || it == '\u007f' }) return false
    val url = raw.toHttpUrlOrNull() ?: return false
    if (url.username.isNotEmpty() || url.password.isNotEmpty()) return false
    val host = url.host.lowercase().trimEnd('.')
    if (host == "localhost" || host.endsWith(".localhost") || host.endsWith(".local")) return false
    // Never perform DNS here. Only parse literal addresses, on the JavaScript bridge thread.
    if (':' !in host && '.' !in host) return false
    val parts = host.split('.')
    val numericParts = parts.all { it.matches(Regex("(?i)(?:0x[0-9a-f]+|[0-9]+)")) }
    if (numericParts && (parts.size != 4 || parts.any { it.startsWith("0x", true) ||
            (it.length > 1 && it.startsWith('0')) })) return false
    val literal = when {
        ':' in host -> runCatching { InetAddress.getByName(host) }.getOrNull() ?: return false
        host.split('.').size == 4 && host.split('.').all { part -> part.all(Char::isDigit) } -> {
            val octets = host.split('.').map { it.toIntOrNull() ?: return false }
            if (octets.any { it !in 0..255 }) return false
            InetAddress.getByAddress(octets.map { it.toByte() }.toByteArray())
        }
        else -> return true
    }
    val first = literal.address[0].toInt() and 0xff
    return !literal.isAnyLocalAddress && !literal.isLoopbackAddress &&
        !literal.isLinkLocalAddress && !literal.isSiteLocalAddress && !literal.isMulticastAddress &&
        !(literal.address.size == 16 && (first and 0xfe) == 0xfc) &&
        !(literal.address.size == 4 && first == 0)
}

internal fun validPlaybackTick(positionSec: Double, durationSec: Double, volume: Double): Boolean =
    positionSec.isFinite() && durationSec.isFinite() && volume.isFinite() &&
        positionSec in 0.0..604_800.0 && durationSec in 0.0..604_800.0
