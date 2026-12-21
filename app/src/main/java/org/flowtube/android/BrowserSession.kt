package org.flowtube.android

import android.app.Application
import android.net.Uri
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoSessionSettings
import org.mozilla.geckoview.WebExtension

private const val YOUTUBE = "https://m.youtube.com"
private val videoIdPattern = Regex("[A-Za-z0-9_-]{11}")

internal class BrowserSession(application: Application) : AndroidViewModel(application) {
    private val flowTube = application as FlowTubeApplication
    private var blocker by mutableStateOf<WebExtension?>(null)
    private var starting = false
    private var cleared = false
    private var testPage: String? = null
    private var privateControl = false

    var session by mutableStateOf<GeckoSession?>(null)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    var fullscreen by mutableStateOf(false)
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

    fun start(initialTestPage: String?, restoredVideoId: String?) {
        if (starting || session != null || cleared) return
        starting = true
        error = null
        testPage = initialTestPage
        privateControl = initialTestPage == "control"
        videoId = restoredVideoId?.takeIf { !privateControl && videoIdPattern.matches(it) }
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
        newSession.loadUri(testDestination(testPage) ?: videoId?.let { "$YOUTUBE/watch?v=$it" } ?: YOUTUBE)
    }

    fun retry() {
        start(testPage, videoId)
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
        session = null
        fullscreen = false
        canGoBack = false
        if (deadSession.isOpen) deadSession.close()
        error = "The page stopped. You can reopen it."
    }

    override fun onCleared() {
        cleared = true
        val oldSession = session
        session = null
        if (oldSession?.isOpen == true) oldSession.close()
    }
}
