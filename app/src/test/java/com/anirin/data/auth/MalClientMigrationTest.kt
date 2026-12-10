package com.anirin.data.auth

import kotlinx.serialization.json.Json
import okhttp3.FormBody
import org.junit.Assert.assertEquals
import org.junit.Test

class MalClientMigrationTest {
    private val json = Json { ignoreUnknownKeys = true }
    private fun FormBody.fields() = (0 until size).associate { name(it) to value(it) }

    @Test fun `old encrypted payload format refreshes with its original client`() {
        val oldPayload = """{"accessToken":"old-access","refreshToken":"old-refresh","expiresAtMs":1234}"""
        val restored = json.decodeFromString(MalTokens.serializer(), oldPayload)
        assertEquals(LEGACY_MAL_CLIENT_ID, restored.clientId)
        assertEquals(mapOf(
            "client_id" to LEGACY_MAL_CLIENT_ID,
            "grant_type" to "refresh_token",
            "refresh_token" to "old-refresh",
        ), malRefreshForm(restored).fields())
    }

    @Test fun `new session retains the configured client across saves and reloads`() {
        val session = MalTokens("access", "refresh", 1234, MalAuthManager.CLIENT_ID)
        val restored = json.decodeFromString(
            MalTokens.serializer(), json.encodeToString(MalTokens.serializer(), session),
        )
        assertEquals(session, restored)
        assertEquals(MalAuthManager.CLIENT_ID, malRefreshForm(restored).fields()["client_id"])
    }

    @Test fun `rotating a legacy refresh token does not move it to a different client`() {
        val session = MalTokens("old-access", "old-refresh", 1234)
        val rotated = session.copy(accessToken = "rotated-access", refreshToken = "rotated-refresh")
        val restored = json.decodeFromString(
            MalTokens.serializer(), json.encodeToString(MalTokens.serializer(), rotated),
        )
        assertEquals(LEGACY_MAL_CLIENT_ID, malRefreshForm(restored).fields()["client_id"])
        assertEquals("rotated-refresh", malRefreshForm(restored).fields()["refresh_token"])
    }
}
