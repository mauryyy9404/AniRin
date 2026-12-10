package com.anizen.data.remote

import com.anizen.diagnostics.DiagnosticsLog
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody

/** Optional per-request allowance for a provider whose Cloudflare challenge can take longer. */
internal data class CloudflareSolveAllowance(val timeoutMs: Long)

/** Avoid opening an app-wide challenge dialog for speculative/background catalogue probes. */
internal data object SuppressCloudflareChallenge

/** Keep an explicitly opened AnimeLHD verification visible if DOM probing cannot classify it. */
internal data object KeepCloudflareChallengeOpen

internal class CloudflareChallengeNotSolvedException(host: String) : java.io.IOException(
    "Cloudflare verification was not completed for $host",
)

/**
 * Replays a Cloudflare clearance on every provider request, and earns one when a host starts
 * challenging.
 *
 * Modelled on CloudStream's `CloudflareKiller`, with two deliberate differences. It only treats a
 * response as a challenge when the body or the `cf-mitigated` header says so — a 403 from a
 * Cloudflare-fronted origin is far more often a hotlink or geo block, and popping a dialog at
 * someone for one of those asks them to solve a puzzle that cannot help. And the clearance it earns
 * is persisted by [CloudflareClearanceStore] rather than being thrown away with the process, so the
 * challenge appears once rather than once per launch.
 *
 * **Bounded wait.** Requests normally wait [SOLVE_WAIT_MS] for an answer. A provider may attach a
 * [CloudflareSolveAllowance] when its route commonly needs a slower managed check; its HTTP call
 * and catalogue lane must provide at least the same budget. The challenge remains visible after a
 * request gives up, and the clearance it earns is stored for later requests.
 */
internal class CloudflareInterceptor : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val host = request.url.host

        val stored = CloudflareClearanceStore.clearance(host)
        val first = chain.proceed(if (stored != null) request.withClearance(stored) else request)
        if (!isCloudflareChallengeResponse(first)) return first

        // Catalogue fan-out runs while the viewer is browsing unrelated screens. Do not let an
        // opportunistic provider probe take over the UI with a browser challenge; the provider
        // can be retried interactively when the viewer actually selects it.
        if (request.tag(SuppressCloudflareChallenge::class.java) != null) {
            DiagnosticsLog.event(
                category = "cloudflare",
                name = "cloudflare.challenge.suppressed",
                attributes = mapOf("host" to host, "reason" to "background-provider-lookup"),
            )
            return first
        }

        // A challenge on a request that already carried a clearance means the clearance is dead —
        // bound to an IP or a User-Agent that no longer matches, or simply expired. Keeping it
        // would make every future request re-challenge with no way for the retry to differ.
        if (stored != null) {
            CloudflareClearanceStore.forget(host)
        }

        // begin() returns a deferred that outlives this call on purpose. Cancelling the wait must
        // not cancel the challenge — see CloudflareChallengeCoordinator.begin.
        val pending = CloudflareChallengeCoordinator.begin(
            host = host,
            url = request.url.toString(),
            keepOpenOnUnknownPage = request.tag(KeepCloudflareChallengeOpen::class.java) != null,
        )
        val allowance = request.tag(CloudflareSolveAllowance::class.java)?.timeoutMs
            ?.coerceIn(SOLVE_WAIT_MS, MAX_SOLVE_WAIT_MS)
            ?: SOLVE_WAIT_MS
        val outcome = runBlocking { withTimeoutOrNull(allowance) { pending.await() } }
        if (outcome == null) {
            DiagnosticsLog.event(
                category = "cloudflare",
                name = "cloudflare.challenge.unresolved",
                attributes = mapOf(
                    "host" to host,
                    "code" to first.code,
                    // Distinguishes "they dismissed it" from "this request ran out of budget while
                    // the challenge is still up", which are opposite problems.
                    "stillOpen" to !pending.isCompleted,
                ),
            )
            return first
        }

        return when (outcome) {
            is CloudflareChallengeOutcome.Cleared -> {
                first.close()
                chain.proceed(request.withClearance(outcome.clearance))
            }
            is CloudflareChallengeOutcome.BrowserPage -> {
                first.close()
                request.let {
                    Response.Builder()
                        .request(it)
                        .protocol(first.protocol)
                        .code(200)
                        .message("OK (browser-rendered page)")
                        .header("Content-Type", "text/html; charset=utf-8")
                        .body(outcome.html.toResponseBody("text/html; charset=utf-8".toMediaType()))
                        .build()
                }
            }
        }
    }

    /**
     * Attaches the clearance and the User-Agent that earned it.
     *
     * The User-Agent is overwritten rather than merged: providers set their own, and Cloudflare
     * checks the cookie against the client presenting it, so sending a provider's spoofed agent
     * alongside a browser's clearance is a guaranteed re-challenge. Any Cookie header the provider
     * set is preserved ahead of the clearance, since some providers carry session state of their own.
     */
    private fun Request.withClearance(clearance: CloudflareClearance): Request {
        val existing = header("Cookie")?.takeIf { it.isNotBlank() }
        val merged = if (existing == null) clearance.cookie else "$existing; ${clearance.cookie}"
        return newBuilder()
            .header("Cookie", merged)
            .header("User-Agent", clearance.userAgent)
            .build()
    }

    private companion object {
        /** Long enough for a JS interstitial to clear itself and for one deliberate tap. */
        const val SOLVE_WAIT_MS = 12_000L
        const val MAX_SOLVE_WAIT_MS = 120_000L
    }
}

/** Detect a Cloudflare interstitial without treating every Cloudflare-hosted 403 as solvable. */
internal fun isCloudflareChallengeResponse(response: Response): Boolean {
    if (response.code !in setOf(403, 503)) return false
    val server = response.header("Server").orEmpty().lowercase()
    if (listOf("cloudflare", "cloudflare-nginx").none { server.contains(it) }) return false
    if (!response.header("cf-mitigated").isNullOrBlank()) return true
    val body = runCatching { response.peekBody(64L * 1024L).string() }.getOrNull().orEmpty()
    return listOf("challenge-platform", "cf_chl_opt", "cf-challenge", "Just a moment", "__cf_chl")
        .any { body.contains(it, ignoreCase = true) }
}
