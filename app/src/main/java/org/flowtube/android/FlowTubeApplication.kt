package org.flowtube.android

import android.app.Application
import android.util.Log
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoRuntimeSettings
import org.mozilla.geckoview.WebExtension
import org.mozilla.geckoview.WebExtensionController

private const val UBLOCK_ID = "uBlock0@raymondhill.net"
private const val UBLOCK_VERSION = "1.78.0"
private const val UBLOCK_XPI = "resource://android/assets/ublock-origin.xpi"
internal const val LOG_TAG = "FlowTube"

class FlowTubeApplication : Application() {
    internal val runtime by lazy {
        val settings = GeckoRuntimeSettings.Builder()
            .allowInsecureConnections(GeckoRuntimeSettings.HTTPS_ONLY)
            .remoteDebuggingEnabled(false)
            .aboutConfigEnabled(false)
            .debugLogging(BuildConfig.DEBUG)
            .build()
        GeckoRuntime.create(this, settings)
    }

    private var pending: GeckoResult<WebExtension>? = null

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
                if (BuildConfig.DEBUG) {
                    Log.d(LOG_TAG, "Permissions=${permissions.joinToString()} Origins=${origins.joinToString()}")
                }
                return GeckoResult.fromValue(WebExtension.PermissionPromptResponse(allow, false, false))
            }
        })

        val result = controller.list().then { installed ->
            val existing = installed?.singleOrNull { it.id == UBLOCK_ID }
            if (existing == null) {
                controller.install(UBLOCK_XPI, WebExtensionController.INSTALLATION_METHOD_FROM_FILE)
            } else {
                Log.i(LOG_TAG, "Reusing installed uBlock Origin")
                GeckoResult.fromValue(existing)
            }
        }.map { extension ->
            checkNotNull(extension)
            check(extension.id == UBLOCK_ID && extension.metaData.enabled) {
                "uBlock Origin is unavailable or disabled"
            }
            Log.i(LOG_TAG, "uBlock Origin ${extension.metaData.version} enabled")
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
}
