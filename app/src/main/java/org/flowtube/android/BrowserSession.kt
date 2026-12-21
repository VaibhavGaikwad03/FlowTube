package org.flowtube.android

import android.app.Application
import android.graphics.Bitmap
import android.graphics.RectF
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.util.Rational
import androidx.annotation.OptIn
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import org.json.JSONObject
import org.mozilla.geckoview.AllowOrDeny
import org.mozilla.geckoview.ExperimentalGeckoViewApi
import org.mozilla.geckoview.GeckoResult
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
    private var youtubeControls: WebExtension? = null
    private var currentPage by mutableStateOf<BrowserPage?>(null)
    private var browseBeforeVideo by mutableStateOf<BrowserPage?>(null)
    private var minimizedPage by mutableStateOf<BrowserPage?>(null)
    private var pendingPictureInPicture: ((String, PictureInPictureController.VideoDetails) -> Unit)? = null
    private var dismissPictureInPicture: (() -> Unit)? = null
    private var pictureInPictureUnavailable: (() -> Unit)? = null
    private var pictureInPictureTrackChange: Runnable? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    var pictureInPicture by mutableStateOf<PictureInPicturePlayback?>(null)
        private set
    var miniplayerPreview by mutableStateOf<Bitmap?>(null)
        private set
    var capturePlayerPreview: ((RectF) -> GeckoResult<Bitmap>?)? = null
    var launchSharesheet: ((text: String, title: String?) -> Boolean)? = null

    val session: GeckoSession?
        get() = currentPage?.session
    val miniplayerOpen: Boolean
        get() = minimizedPage != null
    val playbackPlaying: Boolean
        get() = playbackPage?.playingMedia != null
    val canControlPlayback: Boolean
        get() = playbackPage?.let { isVideoPage(it.url) && it.controlsPort != null } == true
    var error by mutableStateOf<String?>(null)
        private set
    var startupLoading by mutableStateOf(true)
        private set
    var fullscreen by mutableStateOf(false)
        private set
    var fullscreenVideoIsLandscape by mutableStateOf(false)
        private set
    val canGoBack: Boolean
        get() = browseBeforeVideo != null || currentPage?.canGoBack == true
    private var restoredVideoId: String? = null
    val videoId: String?
        get() = if (currentPage == null) restoredVideoId else playbackPage?.url?.let(::watchVideoId)

    private val playbackPage: BrowserPage?
        get() = minimizedPage ?: currentPage
    private val floatingPlaybackPage: BrowserPage?
        get() = minimizedPage ?: currentPage?.takeIf { pictureInPictureUnavailable != null }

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
        get() = playbackPlaying && !privateControl

    val canMinimize: Boolean
        get() = !privateControl && !miniplayerOpen && isVideoPage(currentPage?.url, includeShorts = false)

    val pendingSharedUrl: String?
        get() = if (privateControl) null else pendingSharedVideo?.playbackUrl

    fun start(initialTestPage: String?, restoredVideoId: String?, sharedVideo: YouTubeVideo? = null) {
        if (starting || session != null || cleared) return
        starting = true
        startupLoading = true
        error = null
        testPage = initialTestPage
        privateControl = initialTestPage == "control"
        this.restoredVideoId = restoredVideoId?.takeIf { !privateControl && videoIdPattern.matches(it) }
        if (sharedVideo != null) pendingSharedVideo = sharedVideo
        flowTube.prepareBlocker().accept(
            { extension ->
                if (!cleared && extension != null) {
                    blocker = extension
                    if (privateControl) {
                        finishStarting(null)
                    } else {
                        flowTube.youtubeControls.accept(::finishStarting) {
                            Log.w(LOG_TAG, "YouTube controls could not start", it)
                            finishStarting(null)
                        }
                    }
                }
            },
            {
                starting = false
                if (!cleared) error = "uBlock Origin could not start."
            },
        )
    }

    private fun finishStarting(controls: WebExtension?) {
        starting = false
        if (cleared) return
        youtubeControls = controls
        openSession()
    }

    private fun openSession() {
        val page = createBrowserPage()
        currentPage = page
        page.session.open(flowTube.runtime)
        if (BuildConfig.DEBUG) Log.i(LOG_TAG, "Opened Gecko session (private=$privateControl)")
        val sharedVideo = pendingSharedVideo
        if (sharedVideo != null) {
            openSharedVideo(sharedVideo)
        } else {
            page.session.loadUri(testDestination(testPage) ?: restoredVideoId?.let { "$YOUTUBE/watch?v=$it" } ?: YOUTUBE)
        }
    }

    private fun createBrowserPage(): BrowserPage {
        val settings = GeckoSessionSettings.Builder().usePrivateMode(privateControl).build()
        val newSession = GeckoSession(settings)
        val page = BrowserPage(newSession)
        youtubeControls?.let { controls ->
            newSession.webExtensionController.setMessageDelegate(
                controls,
                object : WebExtension.MessageDelegate {
                    override fun onConnect(port: WebExtension.Port) {
                        if (!port.sender.isTopLevel || port.sender.session !== newSession ||
                            youtubeUri(port.sender.url) == null
                        ) {
                            port.disconnect()
                            return
                        }
                        page.controlsPort = port
                        port.setDelegate(object : WebExtension.PortDelegate {
                            override fun onDisconnect(port: WebExtension.Port) {
                                if (page.controlsPort === port) page.controlsPort = null
                            }
                        })
                    }

                    override fun onMessage(
                        nativeApp: String,
                        message: Any,
                        sender: WebExtension.MessageSender,
                    ): GeckoResult<Any>? {
                        if ((currentPage !== page && minimizedPage !== page) || sender.session !== newSession ||
                            !sender.isTopLevel || youtubeUri(sender.url) == null || message !is JSONObject
                        ) return GeckoResult.fromValue(false)

                        val handled = when (message.optString("action")) {
                            "openVideo" -> {
                                val url = message.optString("url")
                                if (currentPage !== page || isVideoPage(sender.url) || !isVideoPage(url)) false
                                else {
                                    openVideo(url, preserveBrowsePage = true, startPlayback = true)
                                    true
                                }
                            }
                            "startPlayback" -> isVideoPage(sender.url) && page.shouldStartPlayback
                            "minimize" -> {
                                if (currentPage !== page || fullscreen || !canMinimize) false
                                else {
                                    if (message.has("request") && message.optInt("request") != page.minimizeRequest) {
                                        return GeckoResult.fromValue(false)
                                    }
                                    page.minimizeRequest = null
                                    val capture = message.optJSONObject("preview")?.let(::previewBounds)
                                        ?.let { capturePlayerPreview?.invoke(it) }
                                    if (capture == null) {
                                        minimizeVideo()
                                    } else {
                                        capture.accept(
                                            { if (currentPage === page) minimizeVideo(it) },
                                            { if (currentPage === page) minimizeVideo() },
                                        )
                                    }
                                    true
                                }
                            }
                            "nextVideo" -> {
                                val url = message.optString("url")
                                if (floatingPlaybackPage !== page || !page.shouldStartPlayback || !isVideoPage(url)) false
                                else {
                                    newSession.loadUri(url)
                                    true
                                }
                            }
                            "previousVideo" -> {
                                // The page has no previous-track control, so return to the last video played here.
                                if (floatingPlaybackPage !== page || !page.shouldStartPlayback) false
                                else loadPreviousVideo(page)
                            }
                            else -> false
                        }
                        return GeckoResult.fromValue(handled)
                    }
                },
                "youtubeControls",
            )
        }
        newSession.promptDelegate = object : GeckoSession.PromptDelegate {
            override fun onSharePrompt(
                session: GeckoSession,
                prompt: GeckoSession.PromptDelegate.SharePrompt,
            ): GeckoResult<GeckoSession.PromptDelegate.PromptResponse> {
                if (currentPage !== page) return GeckoResult.fromValue(prompt.dismiss())

                val text = listOfNotNull(prompt.text, prompt.uri).filter(String::isNotBlank)
                    .distinct().joinToString("\n")
                val launched = launchSharesheet?.invoke(text, prompt.title) == true
                val result = if (launched) GeckoSession.PromptDelegate.SharePrompt.Result.SUCCESS
                else GeckoSession.PromptDelegate.SharePrompt.Result.FAILURE
                return GeckoResult.fromValue(prompt.confirm(result))
            }
        }
        newSession.permissionDelegate = object : GeckoSession.PermissionDelegate {
            override fun onContentPermissionRequest(
                session: GeckoSession,
                perm: GeckoSession.PermissionDelegate.ContentPermission,
            ): GeckoResult<Int>? = if ((currentPage === page || minimizedPage === page) && page.shouldStartPlayback &&
                perm.permission == GeckoSession.PermissionDelegate.PERMISSION_AUTOPLAY_AUDIBLE &&
                youtubeUri(perm.uri) != null
            ) {
                GeckoResult.fromValue(GeckoSession.PermissionDelegate.ContentPermission.VALUE_ALLOW)
            } else {
                super.onContentPermissionRequest(session, perm)
            }
        }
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
        newSession.progressDelegate = object : GeckoSession.ProgressDelegate {
            private var startedPageLoad = false

            override fun onPageStart(session: GeckoSession, url: String) {
                startedPageLoad = url != "about:blank"
            }

            override fun onPageStop(session: GeckoSession, success: Boolean) {
                if (startupLoading && currentPage === page && startedPageLoad) {
                    startupLoading = false
                }
            }
        }
        newSession.mediaSessionDelegate = object : MediaSession.Delegate {
            override fun onPlay(session: GeckoSession, mediaSession: MediaSession) {
                page.startPlaybackUntil = 0
                page.hasPlayedVideo = true
                page.playingMedia = mediaSession
                if (floatingPlaybackPage === page && dismissPictureInPicture == null) {
                    startVideoClone(onReady = { miniplayerPreview = null }, onFailed = {})
                }
            }

            override fun onPause(session: GeckoSession, mediaSession: MediaSession) {
                if (page.playingMedia === mediaSession) page.playingMedia = null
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
                if (page === playbackPage && placementToken.isNotEmpty()) {
                    pendingPictureInPicture?.invoke(placementToken, videoDetails)
                }
            }

            override fun onExitPictureInPicture(session: GeckoSession) {
                if (page === playbackPage) dismissPictureInPicture?.invoke()
            }
        })
        newSession.navigationDelegate = object : GeckoSession.NavigationDelegate {
            override fun onLoadRequest(
                session: GeckoSession,
                request: GeckoSession.NavigationDelegate.LoadRequest,
            ): GeckoResult<AllowOrDeny>? {
                if (currentPage !== page || !request.hasUserGesture ||
                    !isBrowsePage(page.url) || !isVideoPage(request.uri)
                ) return null
                openVideo(request.uri, preserveBrowsePage = true, startPlayback = true)
                return GeckoResult.deny()
            }

            override fun onCanGoBack(session: GeckoSession, canGoBack: Boolean) {
                page.canGoBack = canGoBack
            }

            override fun onLocationChange(
                session: GeckoSession,
                url: String?,
                perms: List<GeckoSession.PermissionDelegate.ContentPermission>,
                hasUserGesture: Boolean,
            ) {
                if (privateControl) return
                val previous = page.url
                if (previous != url) {
                    page.minimizeRequest = null
                    if (isVideoPage(previous) && isVideoPage(url) && videoKey(previous) != videoKey(url)) {
                        if (videoKey(url) != videoKey(page.returningToVideo)) {
                            page.previousVideos.addLast(requireNotNull(previous))
                        }
                        page.returningToVideo = null
                        page.hasPlayedVideo = false
                        if (minimizedPage === page) miniplayerPreview = null
                    }
                }
                page.url = url
                if (floatingPlaybackPage === page && isVideoPage(url)) {
                    page.session.setActive(true)
                }
                if (currentPage !== page) return
                if (isVideoPage(url)) {
                    closeMiniplayer()
                } else if (isBrowsePage(url)) {
                    page.startPlaybackUntil = 0
                    browseBeforeVideo?.close()
                    browseBeforeVideo = null
                }
            }
        }
        return page
    }

    fun retry() {
        start(testPage, videoId)
    }

    fun startPictureInPicture(onUnavailable: () -> Unit) {
        pictureInPictureUnavailable = onUnavailable
        if (dismissPictureInPicture == null) startVideoClone(onReady = {}, onFailed = {})
    }

    private fun startVideoClone(onReady: () -> Unit, onFailed: () -> Unit) {
        val page = playbackPage
        if (page == null || privateControl) {
            val onUnavailable = pictureInPictureUnavailable
            pictureInPictureUnavailable = null
            onFailed()
            onUnavailable?.invoke()
            return
        }
        val pip = page.session.sessionPictureInPicture
        // Keep the original page active while its video is shown by the clone.
        pip.setKeepActive(true)
        val dismiss = dismiss@{
            val onUnavailable = pictureInPictureUnavailable
            if (onUnavailable != null && pictureInPictureTrackChange != null) {
                // Selecting another video can destroy Gecko's cloned element while Android's window stays open.
                val hadClone = pictureInPicture != null
                releaseVideoClone()
                if (hadClone) mainHandler.post {
                    if (pictureInPictureTrackChange != null && floatingPlaybackPage === page &&
                        page.playingMedia != null && dismissPictureInPicture == null
                    ) {
                        startVideoClone(onReady = { miniplayerPreview = null }, onFailed = {})
                    }
                }
                return@dismiss
            }
            when {
                miniplayerOpen && onUnavailable != null -> closeMiniplayer()
                miniplayerOpen -> {
                    val hadClone = pictureInPicture != null
                    stopVideoClone(pauseSource = false, sourceVisible = true)
                    page.session.sessionPictureInPicture.setKeepActive(true)
                    if (hadClone) mainHandler.post {
                        if (minimizedPage === page && page.playingMedia != null && dismissPictureInPicture == null) {
                            startVideoClone(onReady = { miniplayerPreview = null }, onFailed = {})
                        }
                    }
                }
                else -> {
                    stopVideoClone(pauseSource = onUnavailable != null, sourceVisible = onUnavailable == null)
                    if (onUnavailable == null) onFailed()
                }
            }
            onUnavailable?.invoke()
            Unit
        }
        dismissPictureInPicture = dismiss
        val acceptToken: (String, PictureInPictureController.VideoDetails) -> Unit = { token, video ->
            pendingPictureInPicture = null
            val player = GeckoSession(GeckoSessionSettings.Builder().pictureInPictureToken(token).build())
            player.contentDelegate = object : GeckoSession.ContentDelegate {
                override fun onCrash(session: GeckoSession) {
                    if (pictureInPicture?.player === session) dismiss()
                }

                override fun onKill(session: GeckoSession) = onCrash(session)
            }
            pictureInPicture = PictureInPicturePlayback(player, windowAspectRatio(video))
            player.open(flowTube.runtime)
            // Gecko's clone needs a paintable document in the player session.
            player.loadUri("about:blank")
            onReady()
        }
        pendingPictureInPicture = acceptToken
        pip.request().accept(
            { if (pendingPictureInPicture === acceptToken) dismiss() },
            {
                if (dismissPictureInPicture === dismiss) {
                    Log.w(LOG_TAG, "Gecko could not start picture-in-picture", it)
                    dismiss()
                }
            },
        )
    }

    fun leavePictureInPicture() {
        if (miniplayerOpen) {
            pictureInPictureUnavailable = null
            clearPictureInPictureTrackChange()
        } else {
            stopVideoClone(pauseSource = false, sourceVisible = true)
        }
    }

    fun stopBackgroundPlayback() {
        currentPage?.minimizeRequest = null
        if (miniplayerOpen) {
            closeMiniplayer()
        } else {
            stopVideoClone(pauseSource = true, sourceVisible = false)
        }
    }

    private fun minimizeVideo(preview: Bitmap? = null) {
        val source = currentPage ?: return
        if (!canMinimize || fullscreen || dismissPictureInPicture != null) return
        val showMiniplayer = show@{
            if (currentPage !== source || !canMinimize || fullscreen) {
                if (pictureInPictureUnavailable == null) {
                    stopVideoClone(pauseSource = false, sourceVisible = true)
                }
                return@show
            }
            val browse = browseBeforeVideo ?: createBrowserPage().apply {
                session.open(flowTube.runtime)
                session.loadUri(YOUTUBE)
            }
            browseBeforeVideo = null
            miniplayerPreview = if (pictureInPicture == null) preview else null
            source.session.sessionPictureInPicture.setKeepActive(true)
            minimizedPage = source
            currentPage = browse
        }
        startVideoClone(onReady = showMiniplayer, onFailed = showMiniplayer)
    }

    fun expandMiniplayer() {
        val source = minimizedPage ?: return
        val browse = currentPage
        stopVideoClone(pauseSource = false, sourceVisible = true)
        minimizedPage = null
        miniplayerPreview = null
        browseBeforeVideo = browse
        currentPage = source
    }

    fun closeMiniplayer() {
        val source = minimizedPage ?: return
        stopVideoClone(pauseSource = true, sourceVisible = false)
        minimizedPage = null
        miniplayerPreview = null
        source.close()
    }

    fun toggleFloatingPlayback() {
        val page = floatingPlaybackPage ?: return
        val playing = page.playingMedia
        if (playing != null) {
            playing.pause()
        } else {
            page.startPlaybackUntil = SystemClock.elapsedRealtime() + 10_000
            page.session.setActive(true)
            if (pictureInPicture != null || page.hasPlayedVideo) {
                page.controlsPort?.postMessage(JSONObject().put("action", "play"))
            } else {
                // The original document may already have been denied autoplay. A fresh load
                // can use the permission scoped to this explicit Play tap.
                page.session.reload()
            }
        }
    }

    fun changeFloatingVideo(action: String) {
        val page = floatingPlaybackPage ?: return
        val port = page.controlsPort ?: return
        if (pictureInPictureUnavailable != null) {
            clearPictureInPictureTrackChange()
            val timeout = Runnable {
                if (pictureInPicture == null) {
                    val onUnavailable = pictureInPictureUnavailable
                    stopVideoClone(pauseSource = true, sourceVisible = false)
                    onUnavailable?.invoke()
                } else {
                    pictureInPictureTrackChange = null
                }
            }
            pictureInPictureTrackChange = timeout
            mainHandler.postDelayed(timeout, 10_000)
        }
        page.startPlaybackUntil = SystemClock.elapsedRealtime() + 10_000
        page.session.setActive(true)
        // For ordinary watch links, the prior video in this session takes precedence over YouTube's controls.
        if (action != "previous" || watchVideoId(page.url) == null || !loadPreviousVideo(page)) {
            port.postMessage(JSONObject().put("action", action))
        }
    }

    private fun loadPreviousVideo(page: BrowserPage): Boolean {
        val previous = page.previousVideos.removeLastOrNull() ?: return false
        page.returningToVideo = previous
        page.session.loadUri(previous)
        return true
    }

    private fun clearPictureInPictureTrackChange() {
        pictureInPictureTrackChange?.let(mainHandler::removeCallbacks)
        pictureInPictureTrackChange = null
    }

    private fun releaseVideoClone() {
        dismissPictureInPicture = null
        pendingPictureInPicture = null
        val playback = pictureInPicture
        pictureInPicture = null
        playback?.player?.takeIf { it.isOpen }?.close()
    }

    private fun stopVideoClone(pauseSource: Boolean, sourceVisible: Boolean) {
        pictureInPictureUnavailable = null
        val changingTrack = pictureInPictureTrackChange != null
        clearPictureInPictureTrackChange()
        if (dismissPictureInPicture == null && !miniplayerOpen && !changingTrack) return
        releaseVideoClone()
        val page = playbackPage
        val source = page?.session
        if (source?.isOpen == true) {
            if (pauseSource) {
                page.playingMedia?.pause()
                if (fullscreen && !miniplayerOpen) source.exitFullScreen()
            }
            val pip = source.sessionPictureInPicture
            pip.exit()
            if (pip.setKeepActive(false) && !sourceVisible) source.setActive(false)
        }
    }

    private fun windowAspectRatio(video: PictureInPictureController.VideoDetails): Rational =
        Rational(video.videoWidth, video.videoHeight).takeIf { it.toFloat() in (1f / 2.39f)..2.39f }
            ?: Rational(16, 9)

    fun navigateBack(allowMiniplayer: Boolean) {
        val browse = browseBeforeVideo
        when {
            fullscreen -> session?.exitFullScreen()
            allowMiniplayer && canMinimize -> minimizeFromBack()
            browse != null -> {
                val video = currentPage
                stopVideoClone(pauseSource = true, sourceVisible = false)
                browseBeforeVideo = null
                currentPage = browse
                video?.close()
            }
            canGoBack -> session?.goBack()
            miniplayerOpen -> closeMiniplayer()
        }
    }

    private fun minimizeFromBack() {
        val page = currentPage ?: return
        if (page.minimizeRequest != null || dismissPictureInPicture != null) return
        val port = page.controlsPort
        if (port == null || page.playingMedia != null) {
            minimizeVideo()
            return
        }
        val request = ++page.nextMinimizeRequest
        page.minimizeRequest = request
        port.postMessage(JSONObject().put("action", "minimize").put("request", request))
        mainHandler.postDelayed({
            if (page.minimizeRequest == request) {
                page.minimizeRequest = null
                if (currentPage === page) minimizeVideo()
            }
        }, 300)
    }

    fun openFilterLists() {
        filterListsUrl()?.let {
            closeMiniplayer()
            stopVideoClone(pauseSource = false, sourceVisible = true)
            browseBeforeVideo?.close()
            browseBeforeVideo = null
            session?.loadUri(it)
        }
    }

    fun openSharedVideo(video: YouTubeVideo) {
        if (session == null) {
            pendingSharedVideo = video
            return
        }
        pendingSharedVideo = null
        openVideo(video.playbackUrl, preserveBrowsePage = isBrowsePage(currentPage?.url))
    }

    private fun openVideo(url: String, preserveBrowsePage: Boolean, startPlayback: Boolean = false) {
        val from = currentPage ?: return
        closeMiniplayer()
        stopVideoClone(pauseSource = false, sourceVisible = true)
        if (fullscreen) from.session.exitFullScreen()
        if (preserveBrowsePage) {
            val video = createBrowserPage()
            video.url = url
            if (startPlayback) video.startPlaybackUntil = SystemClock.elapsedRealtime() + 10_000
            browseBeforeVideo = from
            currentPage = video
            video.session.open(flowTube.runtime)
            video.session.load(GeckoSession.Loader().uri(url).referrer(from.session))
        } else {
            from.session.loadUri(url)
        }
    }

    fun openTestPage(page: String) {
        // A warm launch can navigate the current profile. The control itself requires a cold start.
        testDestination(page)?.let {
            closeMiniplayer()
            stopVideoClone(pauseSource = false, sourceVisible = true)
            browseBeforeVideo?.close()
            browseBeforeVideo = null
            session?.loadUri(it)
        }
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
        if (deadSession === browseBeforeVideo?.session) {
            Log.w(LOG_TAG, reason)
            browseBeforeVideo?.close()
            browseBeforeVideo = null
            return
        }
        if (deadSession === minimizedPage?.session) {
            Log.w(LOG_TAG, reason)
            closeMiniplayer()
            return
        }
        val page = currentPage ?: return
        if (deadSession !== page.session) return
        Log.w(LOG_TAG, reason)
        restoredVideoId = videoId
        closeMiniplayer()
        stopVideoClone(pauseSource = false, sourceVisible = false)
        browseBeforeVideo?.close()
        browseBeforeVideo = null
        currentPage = null
        fullscreen = false
        fullscreenVideoIsLandscape = false
        page.close()
        error = "The page stopped. You can reopen it."
    }

    override fun onCleared() {
        cleared = true
        stopBackgroundPlayback()
        browseBeforeVideo?.close()
        browseBeforeVideo = null
        val page = currentPage
        currentPage = null
        page?.close()
    }
}

private class BrowserPage(val session: GeckoSession) {
    var url by mutableStateOf<String?>(null)
    var playingMedia by mutableStateOf<MediaSession?>(null)
    var canGoBack by mutableStateOf(false)
    var startPlaybackUntil = 0L
    var hasPlayedVideo = false
    var controlsPort by mutableStateOf<WebExtension.Port?>(null)
    var minimizeRequest: Int? = null
    var nextMinimizeRequest = 0
    val previousVideos = ArrayDeque<String>()
    var returningToVideo: String? = null
    val shouldStartPlayback: Boolean
        get() = SystemClock.elapsedRealtime() < startPlaybackUntil

    fun close() {
        if (session.isOpen) session.close()
    }
}

private fun youtubeUri(url: String?): Uri? = url?.let(Uri::parse)?.takeIf {
    it.scheme == "https" && it.port == -1 && it.userInfo == null &&
        (it.host == "m.youtube.com" || it.host == "www.youtube.com")
}

// Save only a public watch ID in Android task state, never Gecko form or history data.
private fun watchVideoId(url: String?): String? = youtubeUri(url)?.takeIf { it.encodedPath == "/watch" }
    ?.getQueryParameter("v")?.takeIf(videoIdPattern::matches)

private fun videoKey(url: String?): String? = watchVideoId(url) ?: youtubeUri(url)?.lastPathSegment

private fun isVideoPage(url: String?, includeShorts: Boolean = true): Boolean {
    val path = youtubeUri(url)?.encodedPath ?: return false
    return when {
        path == "/watch" -> watchVideoId(url) != null
        !includeShorts && path.startsWith("/shorts/") -> false
        else -> shortOrLivePath.matches(path)
    }
}

private val shortOrLivePath = Regex("/(?:shorts|live)/${videoIdPattern.pattern}/?")

private fun isBrowsePage(url: String?): Boolean = youtubeUri(url) != null && !isVideoPage(url)

private fun previewBounds(preview: JSONObject): RectF? {
    val bounds = RectF(
        preview.optDouble("left").toFloat().coerceIn(0f, 1f),
        preview.optDouble("top").toFloat().coerceIn(0f, 1f),
        preview.optDouble("right").toFloat().coerceIn(0f, 1f),
        preview.optDouble("bottom").toFloat().coerceIn(0f, 1f),
    )
    return bounds.takeIf { it.width() > 0.01f && it.height() > 0.01f }
}

internal class PictureInPicturePlayback(
    val player: GeckoSession,
    val aspectRatio: Rational,
)
