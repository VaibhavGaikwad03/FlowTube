package org.flowtube.android

import android.app.Application
import android.os.Handler
import android.os.Looper
import android.util.Log
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoRuntimeSettings
import org.mozilla.geckoview.WebExtension
import org.mozilla.geckoview.WebExtensionController

private const val UBLOCK_ID = "uBlock0@raymondhill.net"
private const val UBLOCK_VERSION = "1.78.0"
private const val UBLOCK_XPI = "resource://android/assets/ublock-origin.xpi"
private const val YOUTUBE_CONTROLS_ID = "youtube-controls@flowtube.android"
private const val YOUTUBE_CONTROLS_ASSET = "resource://android/assets/youtube-controls/"
internal const val LOG_TAG = "FlowTube"

class FlowTubeApplication : Application() {
    private var browser: BrowserSession? = null
    private var retainedForAudio = false
    private val mainHandler = Handler(Looper.getMainLooper())

    internal fun attachBrowser(): BrowserSession {
        retainedForAudio = false
        return browser ?: BrowserSession(this).also { browser = it }
    }

    internal fun detachBrowser(changingConfiguration: Boolean, finishing: Boolean) {
        if (changingConfiguration) return
        retainedForAudio = !finishing && audioTarget != null
        if (!retainedForAudio) closeBrowser()
    }

    private fun closeBrowser() {
        retainedForAudio = false
        val detached = browser
        browser = null
        detached?.close()
    }

    internal var audioTarget: AudioTarget? = null
        set(value) {
            if (field === value) return
            val previous = field?.source
            previous?.setPriorityHint(GeckoSession.PRIORITY_DEFAULT)
            field = value
            value?.source?.setPriorityHint(GeckoSession.PRIORITY_HIGH)
            browser?.onAudioTargetChanged(previous, value?.source)
            if (value == null && retainedForAudio) mainHandler.post {
                // Let the Gecko callback finish before closing its session.
                if (retainedForAudio && audioTarget == null) closeBrowser()
            }
        }
    internal var audioService: AudioPlaybackService? = null

    internal val runtime by lazy {
        val settings = GeckoRuntimeSettings.Builder()
            .allowInsecureConnections(GeckoRuntimeSettings.HTTPS_ONLY)
            .remoteDebuggingEnabled(false)
            .aboutConfigEnabled(false)
            .build()
        GeckoRuntime.create(this, settings)
    }

    private var pending: GeckoResult<WebExtension>? = null

    private var controls: GeckoResult<WebExtension>? = null

    internal fun prepareControls(): GeckoResult<WebExtension> {
        controls?.let { return it }
        val result = runtime.webExtensionController.ensureBuiltIn(YOUTUBE_CONTROLS_ASSET, YOUTUBE_CONTROLS_ID)
        controls = result
        result.accept(
            { if (it == null) controls = null },
            { controls = null },
        )
        return result
    }

    internal fun prepareBlocker(): GeckoResult<WebExtension> {
        pending?.let { return it }

        val controller = runtime.webExtensionController
        controller.setPromptDelegate(object : WebExtensionController.PromptDelegate {
            override fun onInstallPromptRequest(
                extension: WebExtension,
                permissions: Array<String>,
                origins: Array<String>,
                dataCollectionPermissions: Array<String>,
            ): GeckoResult<WebExtension.PermissionPromptResponse> {
                val allow = extension.id == UBLOCK_ID &&
                    extension.metaData.version == UBLOCK_VERSION &&
                    dataCollectionPermissions.all { it == "none" }
                Log.i(LOG_TAG, "uBlock Origin install prompt accepted=$allow")
                return GeckoResult.fromValue(WebExtension.PermissionPromptResponse(allow, false, false))
            }
        })

        val result = controller.list().then { installed ->
            val existing = installed?.singleOrNull { it.id == UBLOCK_ID }
            if (existing != null && !isOlderThanBundled(existing.metaData.version)) {
                Log.i(LOG_TAG, "Reusing installed uBlock Origin")
                GeckoResult.fromValue(existing)
            } else {
                if (existing != null) {
                    Log.i(LOG_TAG, "Updating uBlock Origin from ${existing.metaData.version} to $UBLOCK_VERSION")
                }
                // Installing over the same extension ID lets Gecko preserve its storage and settings.
                controller.install(UBLOCK_XPI, WebExtensionController.INSTALLATION_METHOD_FROM_FILE)
            }
        }.map { extension ->
            checkNotNull(extension)
            val metadata = extension.metaData
            check(extension.id == UBLOCK_ID && metadata.enabled &&
                !isOlderThanBundled(metadata.version) &&
                metadata.requiredDataCollectionPermissions.all { it == "none" } &&
                metadata.grantedOptionalDataCollectionPermissions.isEmpty() &&
                !metadata.allowedInPrivateBrowsing
            ) {
                "uBlock Origin is unavailable or disabled"
            }
            Log.i(LOG_TAG, "uBlock Origin ${metadata.version} enabled")
            extension
        }

        pending = result
        result.accept(
            { pending = null },
            { error ->
                pending = null
                val detail = (error as? WebExtension.InstallException)?.code ?: error?.javaClass?.simpleName
                Log.e(LOG_TAG, "uBlock Origin initialization failed: $detail")
            },
        )
        return result
    }

    private fun isOlderThanBundled(installedVersion: String): Boolean {
        if (installedVersion == UBLOCK_VERSION) return false
        val installed = installedVersion.split('.').map { it.toIntOrNull() ?: return true }
        val bundled = UBLOCK_VERSION.split('.').map(String::toInt)
        for (index in 0 until maxOf(installed.size, bundled.size)) {
            val current = installed.getOrElse(index) { 0 }
            val required = bundled.getOrElse(index) { 0 }
            if (current != required) return current < required
        }
        return false
    }
}
