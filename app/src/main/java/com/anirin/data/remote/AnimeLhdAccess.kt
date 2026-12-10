package com.anirin.data.remote

import com.anirin.data.AppGraph
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import okhttp3.CacheControl
import okhttp3.Request

/** Checks the HTTP catalogue using the session the viewer authorized in Settings. */
internal object AnimeLhdAccess {
    const val URL = "${AnimeLhdParser.BASE}/directorio"
    const val HOST = "www.animelatinohd.com"

    suspend fun verify() = runInterruptible(Dispatchers.IO) {
        val session = CloudflareClearanceStore.clearance(HOST)
        val request = Request.Builder()
            .url(URL)
            .cacheControl(CacheControl.FORCE_NETWORK)
            .header("Accept", "text/html,application/xhtml+xml,*/*")
            .header("Accept-Language", "es-ES,es;q=0.9,en;q=0.8")
            .header("Referer", AnimeLhdParser.BASE)
            .apply {
                (session?.userAgent ?: CloudflareClearanceStore.browserUserAgent())?.let {
                    header("User-Agent", it)
                }
                session?.let { header("Cookie", it.cookie) }
            }
            .build()
        val client = AppGraph.httpClient.newBuilder()
            .callTimeout(15, TimeUnit.SECONDS)
            .build()
        client.newCall(request).execute().use { response ->
            check(response.isSuccessful) {
                "AniRin sigue recibiendo HTTP ${response.code}. Completa la verificación del sitio y vuelve a comprobar."
            }
            check(AnimeLhdParser.search(response.body?.string().orEmpty()).isNotEmpty()) {
                "AniRin todavía no recibe el catálogo de AnimeLHD."
            }
        }
    }
}
