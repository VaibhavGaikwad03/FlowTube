package org.flowtube.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class YouTubeVideoTest {
    @Test
    fun sharedLinksKeepTheirVideoTypeAndTimestamp() {
        val short = YouTubeVideo.fromSharedText("See (https://youtu.be/aqz-KE-bpKQ?t=1m5s).")
        assertEquals("$YOUTUBE/watch?v=aqz-KE-bpKQ&t=65s", short?.playbackUrl)
        val shorts = YouTubeVideo.fromSharedText("https://www.youtube.com/shorts/aqz-KE-bpKQ?t=20")
        assertEquals("$YOUTUBE/shorts/aqz-KE-bpKQ?t=20s", shorts?.playbackUrl)
        val live = YouTubeVideo.fromLink("https://www.youtube.com/live/aqz-KE-bpKQ")
        assertEquals("$YOUTUBE/watch?v=aqz-KE-bpKQ", live?.playbackUrl)
    }

    @Test
    fun timestampsUseAllowedParametersAndRejectOverflow() {
        fun seconds(query: String) = YouTubeVideo.fromLink("$YOUTUBE/watch?v=aqz-KE-bpKQ&$query")?.startSeconds
        assertEquals(3723, seconds("t=1h2m3s&start=99#t=100"))
        assertEquals(90, seconds("t=invalid&start=%39%30"))
        assertEquals(2, seconds("t=2147483648#t=2"))
        assertEquals(Int.MAX_VALUE, seconds("t=2147483647"))
        assertNull(seconds("t=999999999999999999999h"))
        assertNull(seconds("t=-1"))
        assertNull(seconds("t=5s2m"))
        assertNull(seconds("t=1.5"))
        assertNull(YouTubeVideo.fromLink("$YOUTUBE/watch?v=aqz-KE-bpKQ&t=%xx"))
    }

    @Test
    fun exportedLinksRejectAmbiguousAuthoritiesAndMalformedInput() {
        for (url in listOf(
            "intent://m.youtube.com/watch?v=aqz-KE-bpKQ",
            "https://m.youtube.com.evil.test/watch?v=aqz-KE-bpKQ",
            "https://m.youtube.com@evil.test/watch?v=aqz-KE-bpKQ",
            "https://anything@m.youtube.com/watch?v=aqz-KE-bpKQ",
            "https://m.youtube.com:443/watch?v=aqz-KE-bpKQ",
            "https://m.youtube.com:/watch?v=aqz-KE-bpKQ",
            "https://m.youtube.com./watch?v=aqz-KE-bpKQ",
            "https://m.youtube.com%2e/watch?v=aqz-KE-bpKQ",
            "https://m.youtube.com/watch?v=bad",
            "https://m.youtube.com/watch?v=aqz-KE-bpKQ&extra=${"a".repeat(8192)}",
        )) {
            assertNull(url.take(100), YouTubeVideo.fromLink(url))
        }
        assertEquals("$YOUTUBE/watch?v=aqz-KE-bpKQ", YouTubeVideo.fromLink("http://youtu.be/aqz-KE-bpKQ")?.playbackUrl)
    }

    @Test
    fun embeddedNavigationAndExtensionHaveSeparateOriginPolicies() {
        assertEquals("accounts.google.com", authenticationHost("https://accounts.google.com/ServiceLogin"))
        assertNotNull(embeddedWebUri("https://consent.youtube.com/"))
        assertNotNull(controlsUri("$YOUTUBE/watch?v=aqz-KE-bpKQ"))
        assertNull(controlsUri("https://accounts.google.com/"))
        assertNull(controlsUri("http://m.youtube.com/"))
        assertNull(embeddedWebUri("https://accounts.google.com.evil.test/"))
        assertNull(embeddedWebUri("https://google.com/"))
        assertNull(embeddedWebUri("blob:https://m.youtube.com/fake"))
    }

    @Test
    fun restorationUsesFinitePositionsBeforeMediaEnds() {
        assertEquals(92, positionSeconds(120.0, 92.9))
        assertNull(positionSeconds(Double.POSITIVE_INFINITY, 92.9))
        assertNull(positionSeconds(120.0, 120.0))
        assertNull(positionSeconds(120.0, Double.NaN))
        assertNull(positionSeconds(120.0, -1.0))
    }
}
