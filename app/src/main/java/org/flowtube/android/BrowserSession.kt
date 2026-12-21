package org.flowtube.android

import android.app.Application
import android.net.Uri
import android.util.Log
import android.util.Rational
import android.widget.Toast
import androidx.annotation.OptIn
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import org.mozilla.geckoview.ExperimentalGeckoViewApi
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoSessionSettings
import org.mozilla.geckoview.MediaSession
import org.mozilla.geckoview.PictureInPictureController
import org.mozilla.geckoview.WebExtension

@OptIn(ExperimentalGeckoViewApi::class)
internal class BrowserSession(application: Application) : AndroidViewModel(application) {
    private val flowTube = application as FlowTubeApplication
    private var blocker by mutableStateOf<WebExtension?>(null)
    private var starting = false
    private var cleared = false
    private var testPage: String? = null
    private var privateControl = false
    private var pendingSharedVideo: YouTubeVideo? = null
    private var playingMedia by mutableStateOf<MediaSession?>(null)
    private var pendingPictureInPicture: ((String, PictureInPictureController.VideoDetails) -> Unit)? = null

    var session by mutableStateOf<GeckoSession?>(null)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    var fullscreen by mutableStateOf(false)
        private set
    var fullscreenVideoIsLandscape by mutableStateOf(false)
        private set
    var canGoBack by mutableStateOf(false)
        private set
    var videoId: String? = null
        private set

    val blockerStatus: String
        get() = when {
            privateControl && blocker != null -> "Disabled in the debug control"
            blocker != null -> "uBlock Origin ${blocker?.metaData?.version} enabled"
            error != null -> "uBlock Origin unavailable"
            else -> "Starting uBlock Origin"
        }

    val canOpenFilterLists: Boolean
        get() = session != null && !privateControl && filterListsUrl() != null

    val canStartPictureInPicture: Boolean
        get() = fullscreen && playingMedia != null && !privateControl

    val pendingSharedUrl: String?
        get() = if (privateControl) null else pendingSharedVideo?.watchUrl

    fun start(initialTestPage: String?, restoredVideoId: String?, sharedVideo: YouTubeVideo? = null) {
        if (starting || session != null || cleared) return
        starting = true
        error = null
        testPage = initialTestPage
        privateControl = initialTestPage == "control"
        videoId = restoredVideoId?.takeIf { !privateControl && videoIdPattern.matches(it) }
        if (sharedVideo != null) pendingSharedVideo = sharedVideo
        flowTube.prepareBlocker().accept(
            { extension ->
                starting = false
                if (!cleared && extension != null) {
                    blocker = extension
                    openSession()
                }
            },
            {
                starting = false
                if (!cleared) error = "uBlock Origin could not start."
            },
        )
    }

    private fun openSession() {
        val settings = GeckoSessionSettings.Builder().usePrivateMode(privateControl).build()
        val newSession = GeckoSession(settings)
        newSession.contentDelegate = object : GeckoSession.ContentDelegate {
            override fun onFullScreen(session: GeckoSession, fullScreen: Boolean) {
                if (session !== this@BrowserSession.session) return
                fullscreen = fullScreen
                if (BuildConfig.DEBUG) Log.i(LOG_TAG, "Fullscreen active=$fullScreen")
            }

            override fun onCrash(session: GeckoSession) {
                handleContentExit(session, "Gecko content process crashed")
            }

            override fun onKill(session: GeckoSession) {
                handleContentExit(session, "Gecko content process was killed")
            }
        }
        newSession.mediaSessionDelegate = object : MediaSession.Delegate {
            override fun onPlay(session: GeckoSession, mediaSession: MediaSession) {
                if (session === this@BrowserSession.session) playingMedia = mediaSession
            }

            override fun onPause(session: GeckoSession, mediaSession: MediaSession) {
                if (session === this@BrowserSession.session && playingMedia === mediaSession) playingMedia = null
            }

            override fun onStop(session: GeckoSession, mediaSession: MediaSession) = onPause(session, mediaSession)

            override fun onDeactivated(session: GeckoSession, mediaSession: MediaSession) = onPause(session, mediaSession)

            override fun onFullscreen(
                session: GeckoSession,
                mediaSession: MediaSession,
                enabled: Boolean,
                metadata: MediaSession.ElementMetadata?,
            ) {
                if (session !== this@BrowserSession.session) return
                fullscreenVideoIsLandscape = enabled && metadata != null &&
                    metadata.height > 0 && metadata.width > metadata.height
            }
        }
        newSession.setPictureInPictureDelegate(object : PictureInPictureController.SessionPictureInPicture.Delegate {
            override fun onEnterPictureInPicture(
                session: GeckoSession,
                placementToken: String,
                videoDetails: PictureInPictureController.VideoDetails,
            ) {
                if (session === this@BrowserSession.session && placementToken.isNotEmpty()) {
                    pendingPictureInPicture?.invoke(placementToken, videoDetails)
                }
            }

            override fun onExitPictureInPicture(session: GeckoSession) {
                flowTube.pictureInPicture?.takeIf { it.source === session }?.close(pauseSource = false)
            }
        })
        newSession.navigationDelegate = object : GeckoSession.NavigationDelegate {
            override fun onCanGoBack(session: GeckoSession, canGoBack: Boolean) {
                if (session === this@BrowserSession.session) this@BrowserSession.canGoBack = canGoBack
            }

            override fun onLocationChange(
                session: GeckoSession,
                url: String?,
                perms: List<GeckoSession.PermissionDelegate.ContentPermission>,
                hasUserGesture: Boolean,
            ) {
                if (session !== this@BrowserSession.session || privateControl) return
                // Save only a public watch ID in Android task state, never Gecko form or history data.
                val uri = url?.let(Uri::parse)
                videoId = if (uri != null && uri.scheme == "https" &&
                    uri.host in setOf("m.youtube.com", "www.youtube.com") && uri.encodedPath == "/watch"
                ) {
                    uri.getQueryParameter("v")?.takeIf(videoIdPattern::matches)
                } else {
                    null
                }
            }
        }
        session = newSession
        newSession.open(flowTube.runtime)
        if (BuildConfig.DEBUG) Log.i(LOG_TAG, "Opened Gecko session (private=$privateControl)")
        val sharedVideo = pendingSharedVideo
        if (sharedVideo != null) {
            openSharedVideo(sharedVideo)
        } else {
            newSession.loadUri(testDestination(testPage) ?: videoId?.let { "$YOUTUBE/watch?v=$it" } ?: YOUTUBE)
        }
    }

    fun retry() {
        start(testPage, videoId)
    }

    fun startPictureInPicture(openWindow: () -> Unit) {
        val source = session ?: return
        val media = playingMedia ?: return
        if (!canStartPictureInPicture || pendingPictureInPicture != null || flowTube.pictureInPicture != null) return

        var requestedPlayback: PictureInPicturePlayback? = null
        val acceptToken: (String, PictureInPictureController.VideoDetails) -> Unit = { token, video ->
            pendingPictureInPicture = null
            val ratio = Rational(video.videoWidth, video.videoHeight)
            val windowRatio = ratio.takeIf { it.toFloat() in (1f / 2.39f)..2.39f } ?: Rational(16, 9)
            val playback = PictureInPicturePlayback(flowTube, source, media, token, windowRatio)
            requestedPlayback = playback
            flowTube.pictureInPicture = playback
            openWindow()
        }
        pendingPictureInPicture = acceptToken
        fun onRequestFinished() {
            if (pendingPictureInPicture !== acceptToken) return
            pendingPictureInPicture = null
            Toast.makeText(flowTube, "Picture-in-picture is unavailable for this video", Toast.LENGTH_SHORT).show()
        }
        source.sessionPictureInPicture.request().accept(
            { onRequestFinished() },
            {
                requestedPlayback?.close(pauseSource = false)
                onRequestFinished()
            },
        )
    }

    fun cancelPendingPictureInPicture() {
        if (pendingPictureInPicture == null) return
        pendingPictureInPicture = null
        session?.sessionPictureInPicture?.exit()
    }

    fun navigateBack() {
        if (fullscreen) {
            session?.exitFullScreen()
        } else if (canGoBack) {
            session?.goBack()
        }
    }

    fun openFilterLists() {
        filterListsUrl()?.let { session?.loadUri(it) }
    }

    fun openSharedVideo(video: YouTubeVideo) {
        val current = session
        if (current == null) {
            pendingSharedVideo = video
            return
        }
        pendingSharedVideo = null
        cancelPendingPictureInPicture()
        flowTube.pictureInPicture?.takeIf { it.source === current }
            ?.close(pauseSource = false, sourceVisible = true)
        if (fullscreen) current.exitFullScreen()
        current.loadUri(video.watchUrl)
    }

    fun openTestPage(page: String) {
        // A warm launch can navigate the current profile. The control itself requires a cold start.
        testDestination(page)?.let { session?.loadUri(it) }
    }

    private fun filterListsUrl(): String? =
        blocker?.metaData?.baseUrl?.plus("dashboard.html#3p-filters.html")

    private fun testDestination(page: String?): String? = if (BuildConfig.DEBUG) {
        when (page) {
            "filters" -> filterListsUrl()
            "cosmetic" -> "https://raymondhill.net/ublock/adbox.html"
            "playback" -> "$YOUTUBE/watch?v=aqz-KE-bpKQ"
            "control" -> YOUTUBE
            else -> null
        }
    } else {
        null
    }

    private fun handleContentExit(deadSession: GeckoSession, reason: String) {
        if (deadSession !== session) return
        Log.w(LOG_TAG, reason)
        cancelPendingPictureInPicture()
        flowTube.pictureInPicture?.takeIf { it.source === deadSession }?.close(pauseSource = false)
        playingMedia = null
        session = null
        fullscreen = false
        fullscreenVideoIsLandscape = false
        canGoBack = false
        if (deadSession.isOpen) deadSession.close()
        error = "The page stopped. You can reopen it."
    }

    override fun onCleared() {
        cleared = true
        cancelPendingPictureInPicture()
        val oldSession = session
        flowTube.pictureInPicture?.takeIf { it.source === oldSession }?.close(pauseSource = false)
        session = null
        if (oldSession?.isOpen == true) oldSession.close()
    }
}
