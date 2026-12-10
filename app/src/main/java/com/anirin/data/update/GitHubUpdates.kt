package com.anirin.data.update

import android.os.Build
import android.os.SystemClock
import com.anirin.BuildConfig
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject

internal object GitHubUpdates {
    sealed interface Status {
        data object Idle : Status
        data object Checking : Status
        data object UpToDate : Status
        data object NoRelease : Status
        data object NoCompatibleApk : Status
        data object Failed : Status
        data class Available(val tag: String, val apkUrl: String) : Status
    }

    private val _status = MutableStateFlow<Status>(Status.Idle)
    val status = _status.asStateFlow()
    val configured: Boolean get() = BuildConfig.RELEASES_REPOSITORY.isNotBlank()
    private val gate = Mutex()
    private var lastCheckMs: Long? = null
    private val client by lazy {
        OkHttpClient.Builder().callTimeout(12, TimeUnit.SECONDS).build()
    }

    suspend fun check(force: Boolean = false) {
        if (!configured) return
        gate.withLock {
            val now = SystemClock.elapsedRealtime()
            if (!force && lastCheckMs?.let { now - it < TimeUnit.HOURS.toMillis(6) } == true) return
            val previous = _status.value
            _status.value = Status.Checking
            try {
                _status.value = withContext(Dispatchers.IO) {
                    val repo = BuildConfig.RELEASES_REPOSITORY
                    val request = Request.Builder()
                        .url("https://api.github.com/repos/$repo/releases/latest")
                        .header("Accept", "application/vnd.github+json")
                        .header("User-Agent", "AniRin/${BuildConfig.VERSION_NAME}")
                        .build()
                    client.newCall(request).execute().use { response ->
                        if (response.code == 404) return@use Status.NoRelease
                        if (!response.isSuccessful) throw IOException("GitHub release HTTP ${response.code}")
                        val source = checkNotNull(response.body).source()
                        if (source.request(MAX_JSON_BYTES + 1)) throw IOException("GitHub release metadata is too large")
                        parseGitHubRelease(
                            source.readUtf8(), repo, BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE,
                            BuildConfig.FLAVOR, Build.SUPPORTED_ABIS.toList(),
                        )
                    }
                }
            } catch (cancelled: CancellationException) {
                _status.value = previous
                throw cancelled
            } catch (_: Exception) {
                _status.value = Status.Failed
            }
            lastCheckMs = now
        }
    }

    private const val MAX_JSON_BYTES = 512L * 1024
}

private val stableVersion = Regex("""v?(\d+)\.(\d+)\.(\d+)(?:\+(\d+))?""")

internal fun parseGitHubRelease(
    body: String,
    repo: String,
    installedVersion: String,
    installedCode: Int,
    flavor: String,
    abis: List<String>,
): GitHubUpdates.Status {
    val release = JSONObject(body)
    if (release.optBoolean("draft") || release.optBoolean("prerelease")) return GitHubUpdates.Status.NoRelease
    val tag = release.getString("tag_name")
    val remote = stableVersion.matchEntire(tag) ?: return GitHubUpdates.Status.NoRelease
    val local = checkNotNull(stableVersion.matchEntire(installedVersion.removeSuffix("-debug")))
    val versionOrder = (1..3).firstNotNullOfOrNull { part ->
        remote.groupValues[part].toLong().compareTo(local.groupValues[part].toLong()).takeIf { it != 0 }
    } ?: 0
    val remoteCode = remote.groupValues[4].toLongOrNull()
    val newer = if (remoteCode != null) {
        remoteCode > installedCode && versionOrder >= 0
    } else {
        versionOrder > 0
    }
    if (!newer) return GitHubUpdates.Status.UpToDate

    val base = if (flavor == "tv") "AniRin_tv" else "AniRin"
    val expectedNames = abis.filter { it in setOf("arm64-v8a", "armeabi-v7a") }
        .map { "${base}_$it.apk" } + "$base.apk"
    val assets = release.getJSONArray("assets")
    val trusted = buildMap {
        for (index in 0 until assets.length()) {
            val asset = assets.getJSONObject(index)
            val name = asset.optString("name")
            if (name !in expectedNames || asset.optString("state") != "uploaded" || asset.optLong("size") <= 0) continue
            val url = asset.optString("browser_download_url").toHttpUrlOrNull() ?: continue
            val path = repo.split('/') + listOf("releases", "download", tag, name)
            if (url.isHttps && url.host == "github.com" && url.port == 443 &&
                url.username.isEmpty() && url.password.isEmpty() && url.pathSegments == path &&
                url.query == null && url.fragment == null
            ) put(name, url.toString())
        }
    }
    val apk = expectedNames.firstNotNullOfOrNull { trusted[it] }
        ?: return GitHubUpdates.Status.NoCompatibleApk
    return GitHubUpdates.Status.Available(tag, apk)
}
