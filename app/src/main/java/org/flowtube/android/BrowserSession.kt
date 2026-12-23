package org.flowtube.android

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.util.Rational
import androidx.annotation.OptIn
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.json.JSONObject
import org.mozilla.geckoview.AllowOrDeny
import org.mozilla.geckoview.ExperimentalGeckoViewApi
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoSessionSettings
import org.mozilla.geckoview.MediaSession
import org.mozilla.geckoview.PictureInPictureController
import org.mozilla.geckoview.WebExtension
import org.mozilla.geckoview.WebRequestError
import java.lang.ref.WeakReference

private const val STARTUP_TIMEOUT_MS = 20_000L
private const val PAGE_TIMEOUT_MS = 25_000L
private const val PLAYBACK_TIMEOUT_MS = 10_000L
private const val BRIDGE_NAME = "youtubeControls"
private const val MAX_VIDEO_HISTORY = 32

@OptIn(ExperimentalGeckoViewApi::class)
internal class BrowserSession(private val flowTube: FlowTubeApplication) {
    private var blocker by mutableStateOf<WebExtension?>(null)
    private var startupAttempt: Any? = null
    private var startupTimeout: Runnable? = null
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
    private var androidPictureInPicture = false
    private var pictureInPictureTrackChange: Runnable? = null
    private var cloneTimeout: Runnable? = null
    private var cloneSource: BrowserPage? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private var foreground = false

    private val preferences = flowTube.getSharedPreferences("playback", Context.MODE_PRIVATE)
    var backgroundPlayback by mutableStateOf(BackgroundPlayback.entries.firstOrNull {
        it.name == preferences.getString("background", null)
    } ?: BackgroundPlayback.PictureInPicture)
        private set

    fun selectBackgroundPlayback(mode: BackgroundPlayback) {
        if (mode == backgroundPlayback) return
        backgroundPlayback = mode
        preferences.edit().putString("background", mode.name).apply()
        playbackPage?.let { page ->
            if (mode == BackgroundPlayback.AudioOnly) {
                page.playingMedia?.let { publishAudio(page, it) }
            } else {
                releaseAudio(page)
            }
        }
    }

    private fun publishAudio(page: BrowserPage, media: MediaSession) {
        if (backgroundPlayback != BackgroundPlayback.AudioOnly || privateControl || !isVideoPage(page.url)) return
        val current = flowTube.audioTarget
        if (current != null && current.media === media) {
            current.playing = true
            flowTube.audioService?.sync()
        } else if (foreground) {
            current?.media?.pause()
            flowTube.audioTarget = AudioTarget(page.session, media, page.title)
            flowTube.audioService?.let {
                it.sync()
                return
            }
            try {
                flowTube.startForegroundService(
                    Intent(flowTube, AudioPlaybackService::class.java).setAction(AudioPlaybackService.ACTION_START),
                )
            } catch (e: IllegalStateException) {
                releaseAudio(page)
                notice?.invoke("Android could not start background playback.")
            }
        }
    }

    private fun releaseAudio(page: BrowserPage) {
        if (flowTube.audioTarget?.source === page.session) {
            flowTube.audioTarget = null
            flowTube.audioService?.sync()
        }
    }

    fun onAudioTargetChanged(previous: GeckoSession?, current: GeckoSession?) {
        for (page in listOfNotNull(currentPage, minimizedPage, browseBeforeVideo)) {
            if (page.session === previous || page.session === current) updateBackgroundVisibility(page)
        }
    }

    private fun updateBackgroundVisibility(page: BrowserPage) {
        val port = page.controlsPort ?: return
        val enabled = flowTube.audioTarget?.source === page.session
        port.postMessage(JSONObject().put("action", "backgroundVisibility").put("enabled", enabled))
    }

    var pictureInPicture by mutableStateOf<PictureInPicturePlayback?>(null)
        private set
    var miniplayerPreview by mutableStateOf<Bitmap?>(null)
        private set
    var capturePlayerPreview: ((RectF) -> GeckoResult<Bitmap>?)? = null
    var launchSharesheet: ((text: String, title: String?) -> Boolean)? = null
    var openExternalLink: ((String) -> Boolean)? = null
    var notice: ((String) -> Unit)? = null
    var dismissAndroidPictureInPicture: (() -> Unit)? = null

    val session: GeckoSession?
        get() = currentPage?.session
    val miniplayerOpen: Boolean
        get() = minimizedPage != null
    val playbackPlaying: Boolean
        get() = playbackPage?.playingMedia != null
    val canControlPlayback: Boolean
        get() = playbackPage?.let { isVideoPage(it.url) && it.controlsPort != null } == true
    val signInOrigin: String?
        get() = authenticationHost(currentPage?.url)?.let { "https://$it" }
    val signInSecure: Boolean
        get() = currentPage?.secureHost == authenticationHost(currentPage?.url) && signInOrigin != null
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
    private var restoredVideo: YouTubeVideo? = null
    val savedVideoUrl: String?
        get() = if (privateControl) null else (if (currentPage == null) restoredVideo else playbackPage?.savedVideo())
            ?.playbackUrl

    private val playbackPage: BrowserPage?
        get() = minimizedPage ?: currentPage
    private val floatingPlaybackPage: BrowserPage?
        get() = minimizedPage ?: currentPage?.takeIf { androidPictureInPicture }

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
        get() = backgroundPlayback == BackgroundPlayback.PictureInPicture && playbackPlaying &&
            !privateControl && isVideoPage(playbackPage?.url)

    val canMinimize: Boolean
        get() = !privateControl && !miniplayerOpen && isVideoPage(currentPage?.url, includeShorts = false)

    val pendingSharedUrl: String?
        get() = if (privateControl) null else pendingSharedVideo?.playbackUrl

    fun start(initialTestPage: String?, restored: YouTubeVideo?, sharedVideo: YouTubeVideo? = null) {
        if (startupAttempt != null || session != null || cleared) return
        startupLoading = true
        error = null
        testPage = initialTestPage
        privateControl = initialTestPage == "control"
        restoredVideo = restored?.takeUnless { privateControl }
        if (sharedVideo != null) pendingSharedVideo = sharedVideo
        blocker = null
        val attempt = Any()
        startupAttempt = attempt
        armStartupTimeout(attempt)
        val owner = WeakReference(this)
        try {
            flowTube.prepareBlocker().accept(
                { owner.get()?.blockerReady(attempt, it) },
                { owner.get()?.takeIf { it.startupAttempt === attempt }?.failStartup("uBlock Origin could not start.") },
            )
        } catch (failure: RuntimeException) {
            Log.e(LOG_TAG, "Browser initialization failed (${failure.javaClass.simpleName})")
            failStartup("The browser could not start.")
        }
    }

    private fun blockerReady(attempt: Any, extension: WebExtension?) {
        if (startupAttempt !== attempt) return
        if (extension == null) {
            failStartup("uBlock Origin could not start.")
            return
        }
        blocker = extension
        if (privateControl) {
            finishStarting(null)
            return
        }
        val owner = WeakReference(this)
        val result = try {
            flowTube.prepareControls()
        } catch (failure: RuntimeException) {
            Log.w(LOG_TAG, "YouTube controls initialization failed (${failure.javaClass.simpleName})")
            failStartup("YouTube controls could not start.")
            return
        }
        result.accept(
            { controls ->
                owner.get()?.takeIf { it.startupAttempt === attempt }?.let {
                    if (controls == null) it.failStartup("YouTube controls could not start.")
                    else it.finishStarting(controls)
                }
            },
            { owner.get()?.takeIf { it.startupAttempt === attempt }?.failStartup("YouTube controls could not start.") },
        )
    }

    private fun armStartupTimeout(attempt: Any) {
        startupTimeout?.let(mainHandler::removeCallbacks)
        val timeout = Runnable {
            if (startupAttempt === attempt) {
                // The runtime still owns the installation. A late result can finish this attempt.
                startupTimeout = null
                error = "Browser extensions took too long to start."
                startupLoading = false
                Log.w(LOG_TAG, "Browser extensions took too long to start")
            }
        }
        startupTimeout = timeout
        mainHandler.postDelayed(timeout, STARTUP_TIMEOUT_MS)
    }

    private fun cancelStartup() {
        startupTimeout?.let(mainHandler::removeCallbacks)
        startupTimeout = null
        startupAttempt = null
    }

    private fun failStartup(message: String) {
        cancelStartup()
        startupLoading = false
        error = message
        Log.w(LOG_TAG, message)
    }

    private fun finishStarting(controls: WebExtension?) {
        cancelStartup()
        error = null
        startupLoading = true
        youtubeControls = controls
        try {
            openSession()
        } catch (failure: IllegalStateException) {
            val page = currentPage
            currentPage = null
            page?.let(::closePage)
            Log.w(LOG_TAG, "Gecko session could not open (${failure.javaClass.simpleName})")
            failStartup("The browser could not open a page.")
        }
    }

    private fun openSession() {
        val page = createBrowserPage()
        currentPage = page
        page.session.open(flowTube.runtime)
        if (BuildConfig.DEBUG) Log.i(LOG_TAG, "Opened Gecko session (private=$privateControl)")
        val sharedVideo = pendingSharedVideo
        page.pendingVideo = sharedVideo ?: restoredVideo
        val destination = sharedVideo?.playbackUrl ?: testDestination(testPage) ?: restoredVideo?.playbackUrl ?: YOUTUBE
        if (isVideoPage(destination)) page.url = destination
        armPageTimeout(page)
        page.session.loadUri(destination)
        pendingSharedVideo = null
    }

    private fun createBrowserPage(): BrowserPage {
        val settings = GeckoSessionSettings.Builder().usePrivateMode(privateControl).suspendMediaWhenInactive(false).build()
        val newSession = GeckoSession(settings)
        val page = BrowserPage(newSession)
        youtubeControls?.let { controls ->
            newSession.webExtensionController.setMessageDelegate(
                controls,
                object : WebExtension.MessageDelegate {
                    override fun onConnect(port: WebExtension.Port) {
                        if (!owns(page) || page.closed || !port.sender.isTopLevel ||
                            port.sender.session !== newSession || controlsUri(port.sender.url) == null
                        ) {
                            port.disconnect()
                            return
                        }
                        disconnectControls(page)
                        page.controlsPort = port
                        port.setDelegate(object : WebExtension.PortDelegate {
                            override fun onDisconnect(port: WebExtension.Port) {
                                if (page.controlsPort !== port) return
                                page.controlsPort = null
                                if (page.commandId != null) commandFailed(page, "YouTube controls disconnected.")
                            }

                            override fun onPortMessage(message: Any, port: WebExtension.Port) {
                                if (!owns(page) || page.controlsPort !== port || message !is JSONObject) return
                                handleCommandResult(page, message)
                            }
                        })
                        updateBackgroundVisibility(page)
                    }

                    override fun onMessage(
                        nativeApp: String,
                        message: Any,
                        sender: WebExtension.MessageSender,
                    ): GeckoResult<Any>? {
                        if (nativeApp != BRIDGE_NAME || !owns(page) || page.closed || sender.session !== newSession ||
                            !sender.isTopLevel || controlsUri(sender.url) == null || message !is JSONObject
                        ) return GeckoResult.fromValue(false)

                        val handled = when (message.optString("action")) {
                            "openVideo" -> {
                                val url = message.optString("url")
                                val timeRemaining = message.optLong("deadline") - System.currentTimeMillis()
                                if (!foreground || currentPage !== page || !isBrowsePage(page.url) ||
                                    timeRemaining !in 1L..1500L || !isCurrentDocument(page, message) || !isVideoPage(url)
                                ) false
                                else {
                                    openVideo(url, preserveBrowsePage = true, startPlayback = true)
                                    true
                                }
                            }
                            "startPlayback" -> foreground && playbackPage === page &&
                                isVideoPage(sender.url) && videoKey(sender.url) == videoKey(page.url) &&
                                page.shouldStartPlayback
                            "minimize" -> {
                                isCurrentDocument(page, message) && requestMinimize(page, message)
                            }
                            else -> false
                        }
                        return GeckoResult.fromValue(handled)
                    }
                },
                BRIDGE_NAME,
            )
        }
        newSession.promptDelegate = object : GeckoSession.PromptDelegate {
            override fun onSharePrompt(
                session: GeckoSession,
                prompt: GeckoSession.PromptDelegate.SharePrompt,
            ): GeckoResult<GeckoSession.PromptDelegate.PromptResponse> {
                if (currentPage !== page || controlsUri(page.url) == null) return GeckoResult.fromValue(prompt.dismiss())
                val video = prompt.uri?.let(YouTubeVideo::fromLink)
                    ?: prompt.text?.let(YouTubeVideo::fromSharedText)
                val launched = video != null && launchSharesheet?.invoke(video.playbackUrl, prompt.title?.take(512)) == true
                val result = if (launched) GeckoSession.PromptDelegate.SharePrompt.Result.SUCCESS
                else GeckoSession.PromptDelegate.SharePrompt.Result.FAILURE
                return GeckoResult.fromValue(prompt.confirm(result))
            }
        }
        newSession.permissionDelegate = object : GeckoSession.PermissionDelegate {
            override fun onContentPermissionRequest(
                session: GeckoSession,
                perm: GeckoSession.PermissionDelegate.ContentPermission,
            ): GeckoResult<Int>? = if (foreground && playbackPage === page && page.shouldStartPlayback &&
                perm.permission == GeckoSession.PermissionDelegate.PERMISSION_AUTOPLAY_AUDIBLE &&
                controlsUri(perm.uri) != null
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
            override fun onPageStart(session: GeckoSession, url: String) {
                if (!owns(page) || url == "about:blank") return
                if (!foreground && flowTube.audioTarget?.source === session) page.playingMedia?.pause()
                releaseAudio(page)
                page.title = "FlowTube playback"
                clearMinimize(page)
                page.secureHost = null
                disconnectControls(page)
                if (currentPage === page) {
                    error = null
                    armPageTimeout(page)
                    page.loading = true
                }
            }

            override fun onPageStop(session: GeckoSession, success: Boolean) {
                if (currentPage !== page || !page.loading || !success) return
                cancelPageTimeout(page)
                startupLoading = false
            }

            override fun onSecurityChange(session: GeckoSession, securityInfo: GeckoSession.ProgressDelegate.SecurityInformation) {
                if (!owns(page)) return
                val host: String? = securityInfo.host
                page.secureHost = if (securityInfo.isSecure && !securityInfo.isException) host?.lowercase() else null
            }
        }
        newSession.mediaSessionDelegate = object : MediaSession.Delegate {
            override fun onPlay(session: GeckoSession, mediaSession: MediaSession) {
                val authorized = flowTube.audioTarget?.let { it.source === session && it.media === mediaSession } == true
                if ((!foreground && !authorized) || playbackPage !== page || page.closed) {
                    if (!page.closed) mediaSession.pause()
                    return
                }
                page.startPlaybackUntil = 0
                if (page.commandAction == "play") clearCommand(page)
                page.hasPlayedVideo = true
                page.playingMedia = mediaSession
                publishAudio(page, mediaSession)
                if (foreground && floatingPlaybackPage === page && dismissPictureInPicture == null) {
                    startVideoClone(onReady = { miniplayerPreview = null }, onFailed = {})
                }
            }

            override fun onPause(session: GeckoSession, mediaSession: MediaSession) {
                if (page.playingMedia === mediaSession) page.playingMedia = null
                val target = flowTube.audioTarget ?: return
                if (target.source === session && target.media === mediaSession) {
                    target.playing = false
                    flowTube.audioService?.sync()
                }
            }

            override fun onStop(session: GeckoSession, mediaSession: MediaSession) {
                if (flowTube.audioTarget?.media === mediaSession) releaseAudio(page)
                if (page.playingMedia === mediaSession) page.playingMedia = null
            }

            override fun onMetadata(session: GeckoSession, mediaSession: MediaSession, meta: MediaSession.Metadata) {
                if (!owns(page) || page.closed) return
                page.title = meta.title.orEmpty().take(256).ifBlank { "FlowTube playback" }
                val target = flowTube.audioTarget ?: return
                if (target.source === session && target.media === mediaSession && target.title != page.title) {
                    target.title = page.title
                    flowTube.audioService?.sync()
                }
            }

            override fun onDeactivated(session: GeckoSession, mediaSession: MediaSession) = onStop(session, mediaSession)

            override fun onPositionState(session: GeckoSession, mediaSession: MediaSession, state: MediaSession.PositionState) {
                if (page.playingMedia === mediaSession && playbackPage === page) {
                    page.position = positionSeconds(state.duration, state.position)
                }
                val target = flowTube.audioTarget ?: return
                if (target.media === mediaSession && target.source === session) {
                    target.positionMs = if (state.position.isFinite() && state.position >= 0) {
                        (state.position * 1000).toLong()
                    } else android.media.session.PlaybackState.PLAYBACK_POSITION_UNKNOWN
                    target.rate = state.playbackRate.toFloat().takeIf { it.isFinite() } ?: 1f
                    target.measuredAt = SystemClock.elapsedRealtime()
                    flowTube.audioService?.publishState(target)
                }
            }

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
                if (page === cloneSource && page === playbackPage && placementToken.isNotEmpty()) {
                    pendingPictureInPicture?.invoke(placementToken, videoDetails)
                }
            }

            override fun onExitPictureInPicture(session: GeckoSession) {
                if (page === cloneSource && page === playbackPage) dismissPictureInPicture?.invoke()
            }
        })
        newSession.navigationDelegate = object : GeckoSession.NavigationDelegate {
            override fun onLoadRequest(
                session: GeckoSession,
                request: GeckoSession.NavigationDelegate.LoadRequest,
            ): GeckoResult<AllowOrDeny>? {
                if (!owns(page) || page.closed) return GeckoResult.deny()
                val url = request.uri
                if (!canEmbed(url)) {
                    if (currentPage === page && foreground && request.hasUserGesture && !request.isRedirect &&
                        authenticationHost(page.url) == null
                    ) {
                        val opened = webUri(url)?.let { openExternalLink?.invoke(url) } == true
                        if (!opened) notice?.invoke("FlowTube can only open secure YouTube pages here.")
                    }
                    return GeckoResult.deny()
                }
                if (!privateControl && currentPage === page && request.hasUserGesture && isBrowsePage(page.url) && isVideoPage(url)) {
                    openVideo(url, preserveBrowsePage = true, startPlayback = true)
                    return GeckoResult.deny()
                }
                if (currentPage === page && request.target == GeckoSession.NavigationDelegate.TARGET_WINDOW_NEW &&
                    (authenticationHost(url) != null || request.hasUserGesture)
                ) {
                    newSession.loadUri(url)
                    return GeckoResult.deny()
                }
                return null
            }

            override fun onLoadError(session: GeckoSession, uri: String?, error: WebRequestError): GeckoResult<String>? {
                if (!owns(page) || uri == null || !canEmbed(uri)) return null
                if (currentPage === page) {
                    page.failedUrl = uri
                    showPageError(page, "The page couldn’t load. Check your connection and try again.")
                } else if (minimizedPage === page) {
                    val wasInAndroidPip = androidPictureInPicture
                    closeMiniplayer()
                    notice?.invoke("The video couldn’t load.")
                    if (wasInAndroidPip) dismissAndroidPictureInPicture?.invoke()
                }
                return null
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
                if (!owns(page)) return
                if (url != null && url != "about:blank" && !canEmbed(url)) {
                    if (currentPage === page) {
                        page.url = null
                        page.failedUrl = YOUTUBE
                        showPageError(page, "FlowTube blocked a page outside YouTube.")
                        session.stop()
                    }
                    return
                }
                val previous = page.url
                if (previous != url) {
                    clearMinimize(page)
                    if (videoKey(previous) != videoKey(url)) {
                        page.position = null
                        page.requestedStartSeconds = null
                    }
                    if (isVideoPage(previous) && isVideoPage(url) && videoKey(previous) != videoKey(url)) {
                        if (videoKey(url) != videoKey(page.returningToVideo)) {
                            if (page.previousVideos.size == MAX_VIDEO_HISTORY) page.previousVideos.removeFirst()
                            page.previousVideos.addLast(requireNotNull(previous))
                        }
                        page.returningToVideo = null
                        page.hasPlayedVideo = false
                        if (minimizedPage === page) miniplayerPreview = null
                        if (page.commandAction != "play") clearCommand(page)
                    }
                }
                if (flowTube.audioTarget?.source === session &&
                    (!isVideoPage(url) || (!foreground && videoKey(previous) != videoKey(url)))
                ) {
                    if (!foreground) page.playingMedia?.pause()
                    releaseAudio(page)
                }
                page.url = url
                val pending = page.pendingVideo
                if (pending != null && pending.id == videoKey(url) &&
                    pending.shorts == (controlsUri(url)?.rawPath?.startsWith("/shorts/") == true)
                ) {
                    page.requestedStartSeconds = pending.startSeconds
                    page.pendingVideo = null
                } else if (hasUserGesture) {
                    page.pendingVideo = null
                }
                if (floatingPlaybackPage === page && isVideoPage(url)) {
                    page.session.setActive(true)
                }
                if (currentPage !== page) return
                if (isVideoPage(url)) {
                    closeMiniplayer()
                } else if (isBrowsePage(url)) {
                    page.startPlaybackUntil = 0
                    browseBeforeVideo?.let(::closePage)
                    browseBeforeVideo = null
                }
            }
        }
        return page
    }

    private fun owns(page: BrowserPage): Boolean =
        page === currentPage || page === minimizedPage || page === browseBeforeVideo

    private fun canEmbed(url: String): Boolean =
        embeddedWebUri(url) != null || blocker?.metaData?.baseUrl?.let { url.startsWith(it) } == true ||
            (BuildConfig.DEBUG && url == testDestination("cosmetic"))

    private fun armPageTimeout(page: BrowserPage) {
        cancelPageTimeout(page)
        val timeout = Runnable {
            if (currentPage === page) {
                showPageError(page, "The page took too long to load.")
                page.session.stop()
            }
        }
        page.loadTimeout = timeout
        mainHandler.postDelayed(timeout, PAGE_TIMEOUT_MS)
    }

    private fun cancelPageTimeout(page: BrowserPage) {
        page.loadTimeout?.let(mainHandler::removeCallbacks)
        page.loadTimeout = null
        page.loading = false
    }

    private fun showPageError(page: BrowserPage, message: String) {
        if (flowTube.audioTarget?.source === page.session) {
            page.playingMedia?.pause()
            releaseAudio(page)
        }
        cancelPageTimeout(page)
        clearMinimize(page)
        clearCommand(page)
        page.startPlaybackUntil = 0
        startupLoading = false
        error = message
        Log.w(LOG_TAG, message)
    }

    fun retry() {
        val page = currentPage
        if (page == null) {
            val attempt = startupAttempt
            if (attempt == null) {
                start(testPage, restoredVideo)
            } else if (startupTimeout == null) {
                error = null
                startupLoading = true
                armStartupTimeout(attempt)
            }
            return
        }
        val retryUrl = page.failedUrl
        page.failedUrl = null
        error = null
        armPageTimeout(page)
        if (retryUrl != null) page.session.loadUri(retryUrl) else page.session.reload()
    }

    fun onForeground() {
        foreground = true
        session?.setActive(true)
    }

    fun startPictureInPicture() {
        androidPictureInPicture = true
        if (dismissPictureInPicture == null) startVideoClone(onReady = {}, onFailed = {})
    }

    private fun startVideoClone(onReady: () -> Unit, onFailed: () -> Unit) {
        val page = playbackPage
        if (page == null || page.closed || page.cloneRequest != null || privateControl || !foreground) {
            val wasInAndroidPip = androidPictureInPicture
            androidPictureInPicture = false
            onFailed()
            if (wasInAndroidPip) dismissAndroidPictureInPicture?.invoke()
            return
        }
        val pip = page.session.sessionPictureInPicture
        cloneSource = page
        // Keep the original page active while its video is shown by the clone.
        pip.setKeepActive(true)
        val dismiss = dismiss@{
            val wasInAndroidPip = androidPictureInPicture
            if (wasInAndroidPip && pictureInPictureTrackChange != null) {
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
                miniplayerOpen && wasInAndroidPip -> closeMiniplayer()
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
                    stopVideoClone(pauseSource = wasInAndroidPip, sourceVisible = !wasInAndroidPip)
                    if (!wasInAndroidPip) onFailed()
                }
            }
            if (wasInAndroidPip) dismissAndroidPictureInPicture?.invoke()
            Unit
        }
        dismissPictureInPicture = dismiss
        val acceptToken: (String, PictureInPictureController.VideoDetails) -> Unit = { token, video ->
            pendingPictureInPicture = null
            cancelCloneTimeout()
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
            if (page.commandId == null) clearPictureInPictureTrackChange()
            onReady()
        }
        pendingPictureInPicture = acceptToken
        val timeout = Runnable {
            if (pendingPictureInPicture === acceptToken) {
                Log.w(LOG_TAG, "Gecko picture-in-picture timed out")
                dismiss()
            }
        }
        cloneTimeout = timeout
        mainHandler.postDelayed(timeout, 2_500)
        val request = pip.request()
        page.cloneRequest = request
        request.accept(
            {
                if (page.cloneRequest === request) page.cloneRequest = null
                if (pendingPictureInPicture === acceptToken) dismiss()
            },
            {
                if (page.cloneRequest === request) page.cloneRequest = null
                if (dismissPictureInPicture === dismiss) {
                    Log.w(LOG_TAG, "Gecko could not start picture-in-picture")
                    dismiss()
                }
            },
        )
    }

    fun leavePictureInPicture() {
        if (miniplayerOpen) {
            androidPictureInPicture = false
            clearPictureInPictureTrackChange()
        } else {
            stopVideoClone(pauseSource = false, sourceVisible = true)
        }
    }

    fun onBackground() {
        foreground = false
        listOfNotNull(currentPage, minimizedPage).forEach {
            clearMinimize(it)
            clearCommand(it)
            it.startPlaybackUntil = 0
        }
        val page = playbackPage
        if (!cleared && backgroundPlayback == BackgroundPlayback.AudioOnly && !privateControl && page != null) {
            val continuing = flowTube.audioTarget?.source === page.session && page.playingMedia != null
            if (miniplayerOpen) expandMiniplayer()
            if (!continuing) releaseAudio(page)
            stopVideoClone(pauseSource = !continuing, sourceVisible = false)
            return
        }
        page?.let(::releaseAudio)
        if (miniplayerOpen) {
            closeMiniplayer()
        } else {
            stopVideoClone(pauseSource = true, sourceVisible = false)
        }
    }

    private fun minimizeVideo(preview: Bitmap? = null) {
        val source = currentPage ?: return
        if (!foreground || !canMinimize || fullscreen || dismissPictureInPicture != null) return
        val sourceUrl = source.url
        val showMiniplayer = show@{
            if (!foreground || currentPage !== source || sourceUrl != source.url || !canMinimize || fullscreen) {
                if (!androidPictureInPicture) {
                    stopVideoClone(pauseSource = false, sourceVisible = true)
                }
                return@show
            }
            val retainedBrowse = browseBeforeVideo
            val browse = retainedBrowse ?: createBrowserPage()
            browseBeforeVideo = null
            miniplayerPreview = if (pictureInPicture == null) preview else null
            source.session.sessionPictureInPicture.setKeepActive(true)
            minimizedPage = source
            cancelPageTimeout(source)
            currentPage = browse
            error = null
            if (retainedBrowse == null) {
                browse.session.open(flowTube.runtime)
                armPageTimeout(browse)
                browse.session.loadUri(YOUTUBE)
            }
        }
        if (source.hasPlayedVideo || source.playingMedia != null) {
            startVideoClone(onReady = showMiniplayer, onFailed = showMiniplayer)
        } else {
            showMiniplayer()
        }
    }

    fun expandMiniplayer() {
        val source = minimizedPage ?: return
        val browse = currentPage
        stopVideoClone(pauseSource = false, sourceVisible = true)
        minimizedPage = null
        miniplayerPreview = null
        browseBeforeVideo = browse
        currentPage = source
        error = null
    }

    fun closeMiniplayer() {
        val source = minimizedPage ?: return
        stopVideoClone(pauseSource = true, sourceVisible = false)
        minimizedPage = null
        miniplayerPreview = null
        closePage(source)
    }

    fun toggleFloatingPlayback() {
        val page = floatingPlaybackPage ?: return
        val playing = page.playingMedia
        if (playing != null) {
            playing.pause()
        } else if (page.commandId == null) {
            page.startPlaybackUntil = SystemClock.elapsedRealtime() + PLAYBACK_TIMEOUT_MS
            page.session.setActive(true)
            if (pictureInPicture != null || page.hasPlayedVideo) {
                sendCommand(page, "play")
            } else {
                // The original document may already have been denied autoplay. A fresh load
                // can use the permission scoped to this explicit Play tap.
                beginCommand(page, "play")
                page.session.reload()
            }
        }
    }

    fun changeFloatingVideo(action: String) {
        val page = floatingPlaybackPage ?: return
        if (page.controlsPort == null || page.commandId != null || action !in setOf("next", "previous")) return
        if (androidPictureInPicture) {
            clearPictureInPictureTrackChange()
            val timeout = Runnable {
                if (pictureInPicture == null) {
                    val wasInAndroidPip = androidPictureInPicture
                    stopVideoClone(pauseSource = true, sourceVisible = false)
                    if (wasInAndroidPip) dismissAndroidPictureInPicture?.invoke()
                } else {
                    pictureInPictureTrackChange = null
                }
            }
            pictureInPictureTrackChange = timeout
            mainHandler.postDelayed(timeout, 10_000)
        }
        page.startPlaybackUntil = SystemClock.elapsedRealtime() + PLAYBACK_TIMEOUT_MS
        page.session.setActive(true)
        // For ordinary watch links, the prior video in this session takes precedence over YouTube's controls.
        if (action == "previous" && watchVideoId(page.url) != null && page.previousVideos.isNotEmpty()) {
            beginCommand(page, action)
            loadPreviousVideo(page)
        } else {
            sendCommand(page, action)
        }
    }

    private fun beginCommand(page: BrowserPage, action: String): Int {
        val id = ++page.nextRequest
        page.commandId = id
        page.commandAction = action
        val timeout = Runnable {
            if (page.commandId == id) commandFailed(page, "YouTube didn’t respond to the playback control.")
        }
        page.commandTimeout = timeout
        mainHandler.postDelayed(timeout, PLAYBACK_TIMEOUT_MS)
        return id
    }

    private fun sendCommand(page: BrowserPage, action: String) {
        val port = page.controlsPort
        if (port == null) {
            commandFailed(page, "YouTube controls are disconnected.")
            return
        }
        val id = beginCommand(page, action)
        port.postMessage(JSONObject().put("action", action).put("request", id))
    }

    private fun handleCommandResult(page: BrowserPage, message: JSONObject) {
        val id = message.opt("request") as? Int ?: return
        if (page.commandId != id || floatingPlaybackPage !== page || !isCurrentDocument(page, message)) return
        val action = page.commandAction
        val next = message.optString("nextUrl")
        when {
            message.opt("handled") == true -> Unit // Release on playback or a different video, whichever applies.
            action == "next" && isVideoPage(next) && videoKey(next) != videoKey(page.url) -> page.session.loadUri(next)
            action == "previous" && loadPreviousVideo(page) -> Unit
            else -> commandFailed(page, "That playback control is unavailable for this video.")
        }
    }

    private fun commandFailed(page: BrowserPage, message: String) {
        clearCommand(page)
        page.startPlaybackUntil = 0
        notice?.invoke(message)
    }

    private fun clearCommand(page: BrowserPage) {
        page.commandTimeout?.let(mainHandler::removeCallbacks)
        page.commandTimeout = null
        page.commandId = null
        page.commandAction = null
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
        cloneSource = null
        cancelCloneTimeout()
        val playback = pictureInPicture
        pictureInPicture = null
        playback?.player?.apply {
            contentDelegate = null
            if (isOpen) close()
        }
    }

    private fun cancelCloneTimeout() {
        cloneTimeout?.let(mainHandler::removeCallbacks)
        cloneTimeout = null
    }

    private fun stopVideoClone(pauseSource: Boolean, sourceVisible: Boolean) {
        androidPictureInPicture = false
        val changingTrack = pictureInPictureTrackChange != null
        clearPictureInPictureTrackChange()
        val page = cloneSource ?: playbackPage
        val hadClone = dismissPictureInPicture != null || miniplayerOpen || changingTrack
        releaseVideoClone()
        val source = page?.session
        if (source?.isOpen == true) {
            if (pauseSource) {
                page.playingMedia?.pause()
                page.playingMedia = null
                if (fullscreen && !miniplayerOpen) source.exitFullScreen()
            }
            val pip = source.sessionPictureInPicture
            if (hadClone) {
                pip.exit().accept({}, { Log.w(LOG_TAG, "Gecko could not release picture-in-picture") })
                pip.setKeepActive(false)
            }
            if (!sourceVisible) source.setActive(false)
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
                val video = currentPage ?: return
                stopVideoClone(pauseSource = true, sourceVisible = false)
                browseBeforeVideo = null
                currentPage = browse
                error = null
                closePage(video)
            }
            canGoBack -> session?.goBack()
            miniplayerOpen -> closeMiniplayer()
        }
    }

    private fun minimizeFromBack() {
        val page = currentPage ?: return
        if (page.minimizeTimeout != null || dismissPictureInPicture != null) return
        val port = page.controlsPort
        if (port == null || page.playingMedia != null) {
            minimizeVideo()
            return
        }
        val request = ++page.nextRequest
        page.minimizeRequest = request
        scheduleMinimize(page, 300)
        port.postMessage(JSONObject().put("action", "minimize").put("request", request))
    }

    private fun isCurrentDocument(page: BrowserPage, message: JSONObject): Boolean {
        val url = controlsUri(message.optString("pageUrl")) ?: return false
        return controlsUri(page.url) == url
    }

    private fun requestMinimize(page: BrowserPage, message: JSONObject): Boolean {
        if (!foreground || currentPage !== page || fullscreen || !canMinimize || dismissPictureInPicture != null) return false
        if (message.has("request")) {
            if (message.opt("request") != page.minimizeRequest) return false
        } else if (page.minimizeTimeout != null) {
            return false
        }
        clearMinimize(page)
        val capture = message.optJSONObject("preview")?.let(::previewBounds)?.let { capturePlayerPreview?.invoke(it) }
        if (capture == null) {
            minimizeVideo()
        } else {
            val timeout = scheduleMinimize(page, 500)
            val owner = WeakReference(this)
            capture.accept(
                { owner.get()?.finishMinimize(page, timeout, it) },
                { owner.get()?.finishMinimize(page, timeout, null) },
            )
        }
        return true
    }

    private fun scheduleMinimize(page: BrowserPage, delayMs: Long): Runnable {
        val timeout = Runnable { page.minimizeTimeout?.let { finishMinimize(page, it, null) } }
        page.minimizeTimeout = timeout
        mainHandler.postDelayed(timeout, delayMs)
        return timeout
    }

    private fun finishMinimize(page: BrowserPage, timeout: Runnable, preview: Bitmap?) {
        if (page.minimizeTimeout !== timeout) return
        clearMinimize(page)
        if (currentPage === page) minimizeVideo(preview)
    }

    private fun clearMinimize(page: BrowserPage) {
        page.minimizeTimeout?.let(mainHandler::removeCallbacks)
        page.minimizeTimeout = null
        page.minimizeRequest = null
    }

    fun openFilterLists() {
        filterListsUrl()?.let(::navigateCurrent)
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
        resetNavigation(from)
        if (preserveBrowsePage) {
            val video = createBrowserPage()
            video.url = url
            if (!startPlayback) video.pendingVideo = YouTubeVideo.fromLink(url)
            if (startPlayback) video.startPlaybackUntil = SystemClock.elapsedRealtime() + PLAYBACK_TIMEOUT_MS
            browseBeforeVideo?.let(::closePage)
            from.playingMedia?.pause()
            from.session.setActive(false)
            browseBeforeVideo = from
            currentPage = video
            fullscreen = false
            fullscreenVideoIsLandscape = false
            video.session.open(flowTube.runtime)
            armPageTimeout(video)
            video.session.load(GeckoSession.Loader().uri(url).referrer(from.session))
        } else {
            from.pendingVideo = YouTubeVideo.fromLink(url)
            from.playingMedia?.pause()
            from.playingMedia = null
            armPageTimeout(from)
            from.session.loadUri(url)
        }
    }

    fun openTestPage(page: String) {
        // A warm launch can navigate the current profile. The control itself requires a cold start.
        testDestination(page)?.let(::navigateCurrent)
    }

    private fun navigateCurrent(url: String) {
        val page = currentPage ?: return
        closeMiniplayer()
        stopVideoClone(pauseSource = false, sourceVisible = true)
        if (fullscreen) page.session.exitFullScreen()
        browseBeforeVideo?.let(::closePage)
        browseBeforeVideo = null
        resetNavigation(page)
        armPageTimeout(page)
        page.session.loadUri(url)
    }

    private fun resetNavigation(page: BrowserPage) {
        releaseAudio(page)
        clearMinimize(page)
        clearCommand(page)
        disconnectControls(page)
        cancelPageTimeout(page)
        page.failedUrl = null
        page.pendingVideo = null
        page.requestedStartSeconds = null
        page.startPlaybackUntil = 0
        error = null
    }

    private fun disconnectControls(page: BrowserPage) {
        val port = page.controlsPort ?: return
        page.controlsPort = null
        port.setDelegate(null)
        port.disconnect()
    }

    private fun closePage(page: BrowserPage) {
        releaseAudio(page)
        page.closed = true
        clearMinimize(page)
        clearCommand(page)
        cancelPageTimeout(page)
        disconnectControls(page)
        page.playingMedia = null
        page.cloneRequest = null
        page.session.apply {
            navigationDelegate = null
            progressDelegate = null
            mediaSessionDelegate = null
            contentDelegate = null
            promptDelegate = null
            permissionDelegate = null
            setPictureInPictureDelegate(null)
            youtubeControls?.let { webExtensionController.setMessageDelegate(it, null, BRIDGE_NAME) }
            if (isOpen) close()
        }
    }

    private fun filterListsUrl(): String? =
        blocker?.metaData?.baseUrl?.plus("dashboard.html#3p-filters.html")

    private fun testDestination(page: String?): String? = if (BuildConfig.DEBUG) {
        when (page) {
            "filters" -> filterListsUrl()
            "cosmetic" -> "https://raymondhill.net/ublock/adbox.html"
            "playback" -> "$YOUTUBE/watch?v=aqz-KE-bpKQ"
            "background" -> "$YOUTUBE/watch?v=nLRL_NcnK-4"
            "control" -> YOUTUBE
            else -> null
        }
    } else {
        null
    }

    private fun handleContentExit(deadSession: GeckoSession, reason: String) {
        if (deadSession === browseBeforeVideo?.session) {
            Log.w(LOG_TAG, reason)
            browseBeforeVideo?.let(::closePage)
            browseBeforeVideo = null
            return
        }
        if (deadSession === minimizedPage?.session) {
            Log.w(LOG_TAG, reason)
            val wasInAndroidPip = androidPictureInPicture
            closeMiniplayer()
            notice?.invoke("The miniplayer stopped.")
            if (wasInAndroidPip) dismissAndroidPictureInPicture?.invoke()
            return
        }
        val page = currentPage ?: return
        if (deadSession !== page.session) return
        Log.w(LOG_TAG, reason)
        restoredVideo = if (privateControl) null else playbackPage?.savedVideo()
        val wasInAndroidPip = androidPictureInPicture
        closeMiniplayer()
        stopVideoClone(pauseSource = false, sourceVisible = false)
        browseBeforeVideo?.let(::closePage)
        browseBeforeVideo = null
        currentPage = null
        fullscreen = false
        fullscreenVideoIsLandscape = false
        closePage(page)
        startupLoading = false
        error = "The page stopped. You can reopen it."
        if (wasInAndroidPip) dismissAndroidPictureInPicture?.invoke()
    }

    fun close() {
        if (cleared) return
        cleared = true
        cancelStartup()
        onBackground()
        browseBeforeVideo?.let(::closePage)
        browseBeforeVideo = null
        val page = currentPage
        currentPage = null
        page?.let(::closePage)
        mainHandler.removeCallbacksAndMessages(null)
        capturePlayerPreview = null
        launchSharesheet = null
        openExternalLink = null
        notice = null
        dismissAndroidPictureInPicture = null
    }
}

private class BrowserPage(val session: GeckoSession) {
    var url by mutableStateOf<String?>(null)
    var playingMedia by mutableStateOf<MediaSession?>(null)
    var canGoBack by mutableStateOf(false)
    var startPlaybackUntil = 0L
    var title = "FlowTube playback"
    var hasPlayedVideo = false
    var position: Int? = null
    var pendingVideo: YouTubeVideo? = null
    var requestedStartSeconds: Int? = null
    var secureHost by mutableStateOf<String?>(null)
    var closed = false
    var loading = false
    var loadTimeout: Runnable? = null
    var failedUrl: String? = null
    var controlsPort by mutableStateOf<WebExtension.Port?>(null)
    var minimizeRequest: Int? = null
    var minimizeTimeout: Runnable? = null
    var nextRequest = 0
    var commandId: Int? = null
    var commandAction: String? = null
    var commandTimeout: Runnable? = null
    var cloneRequest: GeckoResult<Void>? = null
    val previousVideos = ArrayDeque<String>()
    var returningToVideo: String? = null
    val shouldStartPlayback: Boolean
        get() = SystemClock.elapsedRealtime() < startPlaybackUntil

    fun savedVideo(): YouTubeVideo? {
        pendingVideo?.let { return it }
        val location = url ?: return null
        if (!isVideoPage(location)) return null
        val video = YouTubeVideo.fromLink(location) ?: return null
        return if (controlsUri(location)?.rawPath?.startsWith("/live/") == true) video
        else video.copy(startSeconds = position ?: video.startSeconds ?: requestedStartSeconds)
    }
}

private fun watchVideoId(url: String?): String? = controlsUri(url)?.takeIf { it.rawPath == "/watch" }
    ?.let { YouTubeVideo.fromLink(it.toString())?.id }

private fun videoKey(url: String?): String? = if (isVideoPage(url)) url?.let(YouTubeVideo::fromLink)?.id else null

private fun isVideoPage(url: String?, includeShorts: Boolean = true): Boolean {
    val path = controlsUri(url)?.rawPath ?: return false
    return when {
        path == "/watch" -> watchVideoId(url) != null
        !includeShorts && path.startsWith("/shorts/") -> false
        else -> shortOrLivePath.matches(path)
    }
}

private val shortOrLivePath = Regex("/(?:shorts|live)/${videoIdPattern.pattern}/?")

private fun isBrowsePage(url: String?): Boolean = controlsUri(url) != null && !isVideoPage(url)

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
