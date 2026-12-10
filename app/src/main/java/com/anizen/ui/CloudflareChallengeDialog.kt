package com.anizen.ui

import android.annotation.SuppressLint
import android.graphics.Color
import android.os.Build
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.anizen.data.remote.CloudflareChallengeCoordinator
import com.anizen.data.remote.CloudflareClearance
import com.anizen.data.remote.CloudflareClearanceStore
import com.anizen.diagnostics.DiagnosticsLog
import com.anizen.diagnostics.WebViewProcessController
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Runs managed Cloudflare checks without exposing provider infrastructure in the viewing UI.
 * The WebView stays attached so the site's automatic check can execute and its clearance can be
 * harvested, but it is reduced to an invisible, non-accessible one-pixel view. Human challenges
 * time out in the provider request and the source resolver moves on to the next server.
 */
@Composable
fun CloudflareChallengeHost() {
    val challenge by CloudflareChallengeCoordinator.challenge.collectAsState()
    challenge?.let { current ->
        CloudflareWebView(
            host = current.host,
            url = current.url,
            keepOpenOnUnknownPage = current.keepOpenOnUnknownPage,
            onSolved = { CloudflareChallengeCoordinator.submit(current.id, it) },
            onBrowserPage = { url, html -> CloudflareChallengeCoordinator.submitBrowserPage(current.id, url, html) },
            onCancel = { CloudflareChallengeCoordinator.cancel(current.id) },
            modifier = Modifier
                .size(1.dp)
                .alpha(0f)
                .clearAndSetSemantics {},
        )
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun CloudflareWebView(
    host: String,
    url: String,
    keepOpenOnUnknownPage: Boolean,
    onSolved: (CloudflareClearance) -> Unit,
    onBrowserPage: (String, String) -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier.fillMaxSize(),
) {
    val currentOnCancel by rememberUpdatedState(onCancel)
    val currentOnSolved by rememberUpdatedState(onSolved)
    val currentOnBrowserPage by rememberUpdatedState(onBrowserPage)
    AndroidView(
        modifier = modifier.focusProperties { canFocus = false },
        factory = { context ->
            WebView(context).apply {
                setBackgroundColor(Color.rgb(245, 245, 245))
                isFocusable = false
                isFocusableInTouchMode = false
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                )
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                com.anizen.security.configureRemoteWebSettings(settings)
                settings.allowContentAccess = false
                settings.setSupportMultipleWindows(false)
                // Deliberately NOT overridden. Cloudflare issues clearance against the agent that
                // solved the challenge, and CloudflareInterceptor replays requests under the
                // WebView's default agent — so spoofing one here would earn a cookie the app can
                // never present. This is the same reason CloudStream passes `userAgent = null`.
                settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                CookieManager.getInstance().setAcceptCookie(true)
                CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)

                val completed = AtomicBoolean(false)
                fun harvest(from: String) {
                    if (completed.get()) return
                    val clearance = CloudflareClearanceStore.harvest(url, host) ?: return
                    if (completed.compareAndSet(false, true)) {
                        DiagnosticsLog.event(
                            category = "cloudflare",
                            name = "cloudflare.challenge.cleared",
                            attributes = mapOf("host" to host, "at" to from),
                        )
                        currentOnSolved(clearance)
                    }
                }

                fun captureBrowserPage() {
                    if (completed.get()) return
                    val javascript = "(function(){try{" +
                        "var u=location.href||'',h=document.documentElement&&document.documentElement.outerHTML||'';" +
                        "var t=((document.title||'')+' '+((document.body&&document.body.innerText)||'')).toLowerCase();" +
                        "var blocked=/verificaci[oó]n de seguridad|security check|just a moment|checking your browser|" +
                        "verifying you are human/.test(t)||!!document.querySelector('#challenge-form,#challenge-stage,#cf-wrapper,.cf-turnstile,iframe[src*=\\\"challenges.cloudflare.com\\\"]');" +
                        "if(blocked||location.hostname.toLowerCase()!=='" + host.lowercase() + "'||!h.includes('self.__next_f.push'))return '';" +
                        "return JSON.stringify({url:u,html:h})" +
                        "}catch(e){return ''}})()"
                    evaluateJavascript(javascript) { result ->
                        val encoded = runCatching {
                            Json.parseToJsonElement(result ?: "null").jsonPrimitive.contentOrNull
                        }.getOrNull()?.takeIf(String::isNotBlank) ?: return@evaluateJavascript
                        val payload = runCatching { Json.parseToJsonElement(encoded).jsonObject }.getOrNull()
                            ?: return@evaluateJavascript
                        val pageUrl = payload["url"]?.jsonPrimitive?.contentOrNull ?: return@evaluateJavascript
                        val html = payload["html"]?.jsonPrimitive?.contentOrNull ?: return@evaluateJavascript
                        if (completed.compareAndSet(false, true)) currentOnBrowserPage(pageUrl, html)
                    }
                }

                webChromeClient = object : WebChromeClient() {
                    // A managed challenge clears itself without a navigation: the page stays put and
                    // the cookie simply appears. Progress is the only signal that fires for it, so
                    // the cookie jar is checked on the way up as well as at onPageFinished.
                    override fun onProgressChanged(view: WebView?, newProgress: Int) {
                        super.onProgressChanged(view, newProgress)
                        if (newProgress >= PROGRESS_HARVEST_AT) harvest("progress")
                    }
                }
                webViewClient = object : WebViewClient() {
                    override fun onPageFinished(view: WebView?, finishedUrl: String?) {
                        super.onPageFinished(view, finishedUrl)
                        harvest("pageFinished")
                        // Not immediately: Cloudflare injects its widget with script that runs
                        // after the load event, so probing the DOM the instant the page finishes
                        // finds no challenge on a page that is about to show one, and would cancel
                        // the very challenge the viewer is meant to solve.
                        view?.postDelayed({
                            if (!completed.get()) {
                                if (keepOpenOnUnknownPage) {
                                    captureBrowserPage()
                                } else {
                                    view.giveUpUnlessChallenged(host, currentOnCancel)
                                }
                            }
                        }, CHALLENGE_SETTLE_MS)
                    }

                    // Without this the platform takes the whole app down when the shared Chromium
                    // renderer dies, which a constrained TV does routinely.
                    @android.annotation.TargetApi(Build.VERSION_CODES.O)
                    override fun onRenderProcessGone(
                        view: WebView?,
                        detail: RenderProcessGoneDetail?,
                    ): Boolean {
                        DiagnosticsLog.event(
                            "Cloudflare challenge render process gone didCrash=${detail?.didCrash()}",
                        )
                        currentOnCancel()
                        return true
                    }
                }
                WebViewProcessController.register(this, "cloudflare-challenge")
                loadUrl(url)
            }
        },
        onRelease = { view ->
            val web = view as WebView
            DiagnosticsLog.event("Cloudflare challenge WebView release")
            web.stopLoading()
            web.webChromeClient = null
            web.webViewClient = WebViewClient()
            web.settings.javaScriptEnabled = false
            web.clearHistory()
            WebViewProcessController.release(web, "cloudflare-challenge")
            web.destroy()
        },
    )
}

/**
 * Closes the dialog when the loaded page is the real site rather than a challenge.
 *
 * Some Cloudflare zones admit a WebView on its TLS fingerprint alone and set no cookie at all —
 * measured against miruro.to, which served its full homepage with an empty cookie jar. There is
 * nothing to solve and nothing to harvest there, so leaving the dialog up strands the viewer
 * looking at somebody's website with no checkbox anywhere on it, which is exactly what happened.
 *
 * The page's challenge selectors and visible security-check copy distinguish that case from a
 * Turnstile that is still running. Include the translated interstitial text because some zones
 * render their managed check without exposing a selector in the outer document.
 */
private fun WebView.giveUpUnlessChallenged(host: String, onCancel: () -> Unit) {
    val probe = CHALLENGE_SELECTORS.joinToString(",") { "'$it'" }
    evaluateJavascript(
        "(function(){try{" +
            "var text=((document.title||'')+' '+((document.body&&document.body.innerText)||'')).toLowerCase();" +
            "var copy=/verificaci[oó]n de seguridad|security check|just a moment|checking your browser|" +
                "verifying you are human|checking if the site connection is secure/.test(text);" +
            "return copy||[$probe].some(function(s){return !!document.querySelector(s)})}" +
            "catch(e){return true}})()",
    ) { result ->
        if (result == "true") return@evaluateJavascript
        DiagnosticsLog.event(
            category = "cloudflare",
            name = "cloudflare.challenge.nothing-to-solve",
            attributes = mapOf("host" to host),
        )
        onCancel()
    }
}

private val CHALLENGE_SELECTORS = listOf(
    "#challenge-form",
    "#challenge-running",
    "#challenge-stage",
    "#cf-challenge-running",
    "#cf-wrapper",
    "#cf-error-details",
    "#cf-please-wait",
    ".cf-browser-verification",
    ".cf-challenge",
    ".cf-turnstile",
    "iframe[src*='challenges.cloudflare.com']",
)

private const val PROGRESS_HARVEST_AT = 90
private const val CHALLENGE_SETTLE_MS = 6_000L
