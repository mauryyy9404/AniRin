package com.anizen.security

import org.junit.Assert.*
import org.junit.Test

class RemoteWebSecurityTest {
    @Test fun `ordinary provider media and signed CDN URLs remain valid`() {
        listOf(
            "https://cdn.example.com/master.m3u8?token=abc%2F123&expires=1234567890",
            "https://megaplay.buzz/stream/ani/195604/4/sub?s=tcdn&k=1",
            "https://anime.craftervault.com/0:down/Series/Episode%20201.mkv",
            "http://emision.craftervault.com/0:down/Series/video.mkv",
            "https://[2606:4700:4700::1111]/master.m3u8",
            "https://104.16.1.1/master.m3u8",
        ).forEach { assertTrue(it, isRemoteMediaUrl(it)) }
    }

    @Test fun `remote frames cannot request local files or private network media`() {
        listOf(
            "file:///data/data/com.anizen/shared_prefs/auth.xml",
            "content://com.anizen.fileprovider/diagnostics/report.zip",
            "javascript:alert(1)", "data:text/html,video", "ftp://example.com/file",
            "http://localhost:8080/", "http://a.localhost/", "http://router.local/",
            "http://127.0.0.1/", "http://127.1/", "http://2130706433/",
            "http://0177.0.0.1/", "http://0x7f000001/", "http://0x7f.0.0.1/",
            "http://192.168.1.1/", "http://10.0.0.1/", "http://172.16.0.1/",
            "http://169.254.169.254/", "http://[::1]/", "http://[::ffff:127.0.0.1]/",
            "http://[fd00::1]/", "http://0.0.0.0/", "http://router/",
            "https://user:password@cdn.example.com/video.m3u8",
            "https://cdn.example.com/video\r\nInjected: header",
        ).forEach { assertFalse(it, isRemoteMediaUrl(it)) }
    }

    @Test fun `invalid bridge numbers cannot corrupt playback progress`() {
        assertTrue(validPlaybackTick(120.5, 1_440.0, 0.9))
        assertTrue(validPlaybackTick(0.0, 0.0, 1.0))
        assertTrue(validPlaybackTick(3_600.0, 28_800.0, 0.5))
        assertFalse(validPlaybackTick(Double.NaN, 1_440.0, 1.0))
        assertFalse(validPlaybackTick(1.0, Double.POSITIVE_INFINITY, 1.0))
        assertFalse(validPlaybackTick(1.0, 1_440.0, Double.NaN))
        assertFalse(validPlaybackTick(-1.0, 1_440.0, 1.0))
        assertFalse(validPlaybackTick(Double.MAX_VALUE, Double.MAX_VALUE, 1.0))
    }
}
