package com.anirin.data.update

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

class GitHubUpdatesTest {
    private val repo = "publisher/AniRin"
    private val tag = "v1.0.1+98"

    private fun asset(name: String, url: String = "https://github.com/$repo/releases/download/$tag/$name") =
        JSONObject().put("name", name).put("browser_download_url", url)
            .put("state", "uploaded").put("size", 10_000)

    private fun release(vararg assets: JSONObject, prerelease: Boolean = false) =
        JSONObject().put("tag_name", tag).put("prerelease", prerelease)
            .put("assets", JSONArray(assets.toList())).toString()

    @Test
    fun selectsCompatibleTvSplitBeforeUniversal() {
        val body = release(asset("AniRin_tv.apk"), asset("AniRin_arm64-v8a.apk"), asset("AniRin_tv_armeabi-v7a.apk"))
        val status = parseGitHubRelease(body, repo, "1.0.0", 97, "tv", listOf("armeabi-v7a"))
        assertEquals(GitHubUpdates.Status.Available(tag, "https://github.com/$repo/releases/download/$tag/AniRin_tv_armeabi-v7a.apk"), status)
    }

    @Test
    fun fallsBackToMatchingUniversalApkAndRejectsForeignUrls() {
        val body = release(asset("AniRin.apk"), asset("AniRin_arm64-v8a.apk", "https://example.org/AniRin.apk"))
        val status = parseGitHubRelease(body, repo, "1.0.0-debug", 97, "mobile", listOf("arm64-v8a"))
        assertEquals(GitHubUpdates.Status.Available(tag, "https://github.com/$repo/releases/download/$tag/AniRin.apk"), status)
    }

    @Test
    fun doesNotOfferAnotherFlavorOrAnInstalledVersion() {
        val body = release(asset("AniRin_tv.apk"))
        assertEquals(GitHubUpdates.Status.NoCompatibleApk, parseGitHubRelease(body, repo, "1.0.0", 97, "mobile", emptyList()))
        assertEquals(GitHubUpdates.Status.UpToDate, parseGitHubRelease(body, repo, "1.0.1", 98, "tv", emptyList()))
        assertEquals(GitHubUpdates.Status.NoRelease, parseGitHubRelease(release(prerelease = true), repo, "1.0.0", 97, "tv", emptyList()))
    }
}
