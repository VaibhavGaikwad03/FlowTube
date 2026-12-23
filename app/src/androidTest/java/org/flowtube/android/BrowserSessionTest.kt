package org.flowtube.android

import android.app.ActivityManager
import android.app.NotificationManager
import android.content.Intent
import android.os.SystemClock
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoSessionSettings
import org.mozilla.geckoview.WebRequestError

class BrowserSessionTest {
    @Test
    fun recreationReusesSessionAndOldCrashCallbacksCannotCloseTheReplacement() {
        lateinit var replacement: GeckoSession
        launch().use { scenario ->
            val original = awaitSession(scenario)
            scenario.recreate()
            scenario.onActivity { assertSame(original, browser(it).session) }
            lateinit var staleDelegate: GeckoSession.ContentDelegate
            scenario.onActivity {
                val browser = browser(it)
                staleDelegate = requireNotNull(original.contentDelegate)
                staleDelegate.onKill(original)
                assertFalse(original.isOpen)
                assertNull(browser.session)
                assertFalse(browser.startupLoading)
                assertTrue(browser.error.orEmpty().contains("stopped"))
                browser.retry()
                browser.retry()
            }
            replacement = awaitSession(scenario)
            assertNotSame(original, replacement)
            scenario.onActivity {
                staleDelegate.onCrash(original)
                assertSame(replacement, browser(it).session)
                assertTrue(replacement.isOpen)
            }
        }
        InstrumentationRegistry.getInstrumentation().runOnMainSync { assertFalse(replacement.isOpen) }
    }

    @Test
    fun networkErrorClearsSplashAndRetryKeepsTheSameSession() {
        launch().use { scenario ->
            val session = awaitSession(scenario)
            scenario.onActivity {
                val browser = browser(it)
                val failure = WebRequestError(WebRequestError.ERROR_OFFLINE, WebRequestError.ERROR_CATEGORY_NETWORK)
                requireNotNull(session.navigationDelegate).onLoadError(session, YOUTUBE, failure)
                assertFalse(browser.startupLoading)
                assertTrue(browser.error.orEmpty().contains("couldn’t load"))
                browser.retry()
                assertSame(session, browser.session)
                assertNull(browser.error)
            }
        }
    }

    @Test
    fun rapidSharedVideosUseOneOpenSessionAndSaveTheLatestPublicVideo() {
        val first = YouTubeVideo("aqz-KE-bpKQ", 90)
        val last = YouTubeVideo("eRsGyueVLvQ", 65, shorts = true)
        launch().use { scenario ->
            val original = awaitSession(scenario)
            scenario.onActivity {
                val browser = browser(it)
                simulateVideoLocation(original)
                browser.openSharedVideo(first)
                browser.openSharedVideo(last)
                assertSame(original, browser.session)
                assertEquals(last.playbackUrl, browser.savedVideoUrl)
            }
        }
    }

    @Test
    fun pausedVideoCanMinimizeAndExpandWithoutReplacingItsSession() {
        launch().use { scenario ->
            val original = awaitSession(scenario)
            scenario.onActivity {
                val browser = browser(it)
                simulateVideoLocation(original)
                assertTrue(browser.canMinimize)
                assertFalse(browser.canStartPictureInPicture)
                browser.navigateBack(allowMiniplayer = true)
                assertTrue(browser.miniplayerOpen)
                val browse = requireNotNull(browser.session)
                assertNotSame(original, browse)
                browser.expandMiniplayer()
                assertSame(original, browser.session)
                assertFalse(browser.miniplayerOpen)
                assertTrue(browse.isOpen)
                assertTrue(original.isOpen)
            }
        }
    }

    @Test
    fun authenticationIndicatorRequiresAnApprovedOriginAndSecurityState() {
        launch().use { scenario ->
            val session = awaitSession(scenario)
            scenario.onActivity {
                val browser = browser(it)
                val navigation = requireNotNull(session.navigationDelegate)
                navigation.onLocationChange(session, "https://accounts.google.com/ServiceLogin", emptyList(), true)
                assertEquals("https://accounts.google.com", browser.signInOrigin)
                assertFalse(browser.signInSecure)

                navigation.onLocationChange(session, "https://example.org/", emptyList(), false)
                assertNull(browser.signInOrigin)
                assertTrue(browser.error.orEmpty().contains("blocked"))
            }
        }
    }

    @Test
    fun aParkedPageCannotTakeAudioOwnershipAndACrashRevokesTheTransport() {
        launch().use { scenario ->
            val video = awaitSession(scenario)
            scenario.onActivity { activity ->
                val browser = browser(activity)
                val app = activity.application as FlowTubeApplication
                val previous = browser.backgroundPlayback
                try {
                    browser.selectBackgroundPlayback(BackgroundPlayback.AudioOnly)
                    simulateVideoLocation(video)
                    browser.navigateBack(allowMiniplayer = true)
                    assertTrue(browser.miniplayerOpen)
                    val browse = requireNotNull(browser.session)
                    val unwanted = RecordingMedia(browse)
                    browse.mediaSessionDelegate!!.onPlay(browse, unwanted)
                    assertEquals(1, unwanted.pauses)
                    assertNull(app.audioTarget)

                    browser.expandMiniplayer()
                    val playing = RecordingMedia(video)
                    video.mediaSessionDelegate!!.onPlay(video, playing)
                    assertSame(playing, app.audioTarget?.media)
                    browser.onBackground()
                    assertEquals(0, playing.pauses)
                    assertFalse(browser.canStartPictureInPicture)
                    val late = requireNotNull(video.mediaSessionDelegate)
                    video.contentDelegate!!.onCrash(video)
                    assertNull(app.audioTarget)
                    late.onPlay(video, playing)
                    assertNull(app.audioTarget)
                    assertNull(browser.session)
                    browser.onForeground()
                    browser.retry()
                } finally {
                    browser.selectBackgroundPlayback(previous)
                }
            }
            assertNotSame(video, awaitSession(scenario))
            awaitAudioServiceStopped(scenario)
        }
    }

    @Test
    fun changingModesWhilePlayingKeepsOneSourceAndPausedAudioCannotStartOnHome() {
        launch().use { scenario ->
            val video = awaitSession(scenario)
            scenario.onActivity { activity ->
                val browser = browser(activity)
                val app = activity.application as FlowTubeApplication
                val previous = browser.backgroundPlayback
                val media = RecordingMedia(video)
                try {
                    simulateVideoLocation(video)
                    browser.selectBackgroundPlayback(BackgroundPlayback.PictureInPicture)
                    val delegate = requireNotNull(video.mediaSessionDelegate)
                    delegate.onPlay(video, media)
                    assertTrue(browser.canStartPictureInPicture)
                    browser.selectBackgroundPlayback(BackgroundPlayback.AudioOnly)
                    assertEquals(GeckoSessionSettings.USER_AGENT_MODE_MOBILE, video.settings.userAgentMode)
                    assertEquals(GeckoSessionSettings.VIEWPORT_MODE_MOBILE, video.settings.viewportMode)
                    assertTrue(browser.playbackPlaying)
                    assertSame(video, browser.session)
                    assertSame(media, app.audioTarget?.media)
                    assertFalse(browser.canStartPictureInPicture)
                    browser.selectBackgroundPlayback(BackgroundPlayback.Off)
                    assertEquals(GeckoSessionSettings.USER_AGENT_MODE_MOBILE, video.settings.userAgentMode)
                    assertEquals(GeckoSessionSettings.VIEWPORT_MODE_MOBILE, video.settings.viewportMode)
                    assertNull(app.audioTarget)
                    assertFalse(browser.canStartPictureInPicture)
                    browser.selectBackgroundPlayback(BackgroundPlayback.AudioOnly)
                    delegate.onPlay(video, media)
                    delegate.onPause(video, media)
                    browser.onBackground()
                    assertNull(app.audioTarget)
                    val pauses = media.pauses
                    delegate.onPlay(video, media)
                    assertEquals(pauses + 1, media.pauses)
                    browser.onForeground()
                    assertEquals(0, media.plays)
                    assertSame(video, browser.session)
                    browser.selectBackgroundPlayback(BackgroundPlayback.PictureInPicture)
                    assertEquals(GeckoSessionSettings.USER_AGENT_MODE_MOBILE, video.settings.userAgentMode)
                } finally {
                    browser.selectBackgroundPlayback(previous)
                }
            }
            awaitAudioServiceStopped(scenario)
        }
    }

    @Suppress("DEPRECATION") // Android still reports running services owned by the calling app.
    private fun awaitAudioServiceStopped(scenario: ActivityScenario<MainActivity>) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val activityManager = context.getSystemService(ActivityManager::class.java)
        val notificationManager = context.getSystemService(NotificationManager::class.java)
        await(scenario) {
            val running = activityManager.getRunningServices(Int.MAX_VALUE)
                .any { it.service.className == AudioPlaybackService::class.java.name }
            !running && notificationManager.activeNotifications.none { it.notification.channelId == "playback" }
        }
    }

    private class RecordingMedia(session: GeckoSession) : org.mozilla.geckoview.MediaSession(session) {
        var plays = 0
        var pauses = 0
        override fun play() { plays++ }
        override fun pause() { pauses++ }
    }

    private fun simulateVideoLocation(session: GeckoSession) {
        requireNotNull(session.navigationDelegate).onLocationChange(
            session, "$YOUTUBE/watch?v=aqz-KE-bpKQ", emptyList(), false,
        )
    }

    private fun launch(): ActivityScenario<MainActivity> {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val intent = Intent(context, MainActivity::class.java).putExtra("phase1", "filters")
        return ActivityScenario.launch(intent)
    }

    private fun browser(activity: MainActivity) = activity.browser

    private fun awaitSession(scenario: ActivityScenario<MainActivity>): GeckoSession {
        var session: GeckoSession? = null
        await(scenario) {
            session = it.session
            session?.isOpen == true
        }
        return requireNotNull(session)
    }

    private fun await(scenario: ActivityScenario<MainActivity>, ready: (BrowserSession) -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 45_000
        do {
            var done = false
            scenario.onActivity { done = ready(browser(it)) }
            if (done) return
            SystemClock.sleep(50)
        } while (SystemClock.elapsedRealtime() < deadline)
        throw AssertionError("Browser session did not reach the expected state in 45 seconds")
    }
}
