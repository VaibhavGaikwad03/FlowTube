package org.flowtube.android

import android.app.Notification
import android.app.NotificationManager
import android.content.Intent
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.SystemClock
import android.provider.Settings
import android.util.Base64
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoSession
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sin

class BackgroundAudioTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext.applicationContext as FlowTubeApplication

    // A real, looping HTML media element isolates Gecko/Android lifecycle behavior from network and site policy.
    // The test substitutes the page and its navigation delegate only in the instrumentation process.
    @Test fun mediaControlsFollowTheOriginalGeckoSessionAcrossHomeAndRecreation() {
        val scenario = ActivityScenario.launch<MainActivity>(
            Intent(app, MainActivity::class.java).putExtra("phase1", "filters")
        )
        lateinit var browser: BrowserSession
        lateinit var original: GeckoSession
        lateinit var previousMode: BackgroundPlayback
        scenario.use {
            scenario.onActivity {
                browser = it.browser
                previousMode = browser.backgroundPlayback
            }
            try {
                await { browser.session?.isOpen == true }
                scenario.onActivity {
                    original = requireNotNull(browser.session)
                    val navigation = requireNotNull(original.navigationDelegate)
                    browser.selectBackgroundPlayback(BackgroundPlayback.AudioOnly)
                    navigation.onLocationChange(original, "$YOUTUBE/watch?v=aqz-KE-bpKQ", emptyList(), false)
                    original.stop()
                    original.navigationDelegate = null
                    original.permissionDelegate = object : GeckoSession.PermissionDelegate {
                        override fun onContentPermissionRequest(
                            session: GeckoSession, perm: GeckoSession.PermissionDelegate.ContentPermission,
                        ): GeckoResult<Int>? = if (perm.permission == GeckoSession.PermissionDelegate.PERMISSION_AUTOPLAY_AUDIBLE)
                            GeckoResult.fromValue(GeckoSession.PermissionDelegate.ContentPermission.VALUE_ALLOW)
                        else super.onContentPermissionRequest(session, perm)
                    }
                    original.load(GeckoSession.Loader().data(fixture().toByteArray(), "text/html").flags(GeckoSession.LOAD_FLAGS_FORCE_ALLOW_DATA_URI))
                }
                await { controller()?.playbackState?.state == PlaybackState.STATE_PLAYING }
                val token = requireNotNull(controller()).sessionToken
                lateinit var recreated: MainActivity
                scenario.recreate()
                scenario.onActivity {
                    assertSame(original, browser.session)
                    assertEquals(BackgroundPlayback.AudioOnly, browser.backgroundPlayback)
                    assertFalse(browser.canStartPictureInPicture)
                    recreated = it
                    it.startActivity(Intent(Settings.ACTION_SETTINGS))
                }
                await { recreated.lifecycle.currentState == androidx.lifecycle.Lifecycle.State.CREATED }
                val duration = InstrumentationRegistry.getArguments().getString("backgroundMs")?.toLong() ?: 1500L
                val until = SystemClock.elapsedRealtime() + duration
                do {
                    SystemClock.sleep(minOf(5000L, duration))
                    val active = requireNotNull(controller())
                    assertEquals(token, active.sessionToken)
                    assertEquals(PlaybackState.STATE_PLAYING, active.playbackState?.state)
                } while (SystemClock.elapsedRealtime() < until)
                val audio = app.getSystemService(AudioManager::class.java)
                val competingRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                    .setOnAudioFocusChangeListener { }.build()
                try {
                    assertEquals(AudioManager.AUDIOFOCUS_REQUEST_GRANTED, audio.requestAudioFocus(competingRequest))
                    await { controller()?.playbackState?.state == PlaybackState.STATE_PAUSED }
                } finally {
                    audio.abandonAudioFocusRequest(competingRequest)
                }
                await { controller()?.playbackState?.state == PlaybackState.STATE_PLAYING }
                controller()!!.transportControls.pause()
                await { controller()?.playbackState?.state == PlaybackState.STATE_PAUSED }
                app.startActivity(Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                scenario.onActivity {
                    assertSame(original, browser.session)
                    assertFalse(browser.playbackPlaying)
                }
                controller()!!.transportControls.play()
                await { controller()?.playbackState?.state == PlaybackState.STATE_PLAYING }
                controller()!!.transportControls.stop()
                await { app.audioService == null && controller() == null && !browser.playbackPlaying }
                scenario.onActivity {
                    browser.selectBackgroundPlayback(BackgroundPlayback.Off)
                    browser.onBackground()
                    browser.onForeground()
                    assertFalse(browser.playbackPlaying)
                    browser.selectBackgroundPlayback(BackgroundPlayback.PictureInPicture)
                    assertNull(app.audioTarget)
                }
            } finally {
                instrumentation.runOnMainSync { browser.selectBackgroundPlayback(previousMode) }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun controller(): MediaController? {
        val notices = app.getSystemService(NotificationManager::class.java).activeNotifications
        val token = notices.singleOrNull { it.notification.channelId == "playback" }
            ?.notification?.extras?.getParcelable<MediaSession.Token>(Notification.EXTRA_MEDIA_SESSION)
        return token?.let { MediaController(app, it) }
    }

    private fun await(condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 45_000
        do {
            var ready = false
            instrumentation.runOnMainSync { ready = condition() }
            if (ready) return
            SystemClock.sleep(80)
        } while (SystemClock.elapsedRealtime() < deadline)
        throw AssertionError("Timed out waiting for Gecko or Android playback state")
    }

    private fun fixture(): String {
        val samples = 64000
        val wav = ByteBuffer.allocate(44 + samples).order(ByteOrder.LITTLE_ENDIAN)
        wav.put("RIFF".toByteArray()).putInt(36 + samples).put("WAVEfmt ".toByteArray()).putInt(16)
            .putShort(1).putShort(1).putInt(8000).putInt(8000).putShort(1).putShort(8)
            .put("data".toByteArray()).putInt(samples)
        repeat(samples) { wav.put((128 + 5 * sin(it * 2 * Math.PI * 220 / 8000)).toInt().toByte()) }
        val data = Base64.encodeToString(wav.array(), Base64.NO_WRAP)
        return """<title>FlowTube test audio</title><audio controls autoplay loop src="data:audio/wav;base64,$data"></audio>"""
    }
}
