package org.flowtube.android

import android.app.PictureInPictureParams
import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import android.util.Log
import android.util.Rational
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.annotation.OptIn
import androidx.lifecycle.Lifecycle
import org.mozilla.geckoview.ExperimentalGeckoViewApi
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoSessionSettings
import org.mozilla.geckoview.GeckoView
import org.mozilla.geckoview.MediaSession

@OptIn(ExperimentalGeckoViewApi::class)
internal class PictureInPicturePlayback(
    private val application: FlowTubeApplication,
    val source: GeckoSession,
    private val media: MediaSession,
    placementToken: String,
    val aspectRatio: Rational,
) {
    val player = GeckoSession(GeckoSessionSettings.Builder().pictureInPictureToken(placementToken).build())
    var onClosed: (() -> Unit)? = null
    var returningToBrowser = false

    init {
        source.sessionPictureInPicture.setKeepActive(true)
        player.contentDelegate = object : GeckoSession.ContentDelegate {
            override fun onCrash(session: GeckoSession) = close(pauseSource = true)
            override fun onKill(session: GeckoSession) = close(pauseSource = true)
        }
        player.open(application.runtime)
    }

    fun close(pauseSource: Boolean, sourceVisible: Boolean = false) {
        if (application.pictureInPicture !== this) return
        application.pictureInPicture = null
        if (source.isOpen) {
            if (pauseSource) media.pause()
            val pip = source.sessionPictureInPicture
            pip.exit()
            if (pip.setKeepActive(false) && !sourceVisible) source.setActive(false)
        }
        onClosed?.invoke()
        onClosed = null
        if (player.isOpen) player.close()
    }
}

class PictureInPictureActivity : ComponentActivity() {
    private var playback: PictureInPicturePlayback? = null
    private var playerView: GeckoView? = null
    private var attemptedEntry = false
    private var returnOnResume = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val active = (application as FlowTubeApplication).pictureInPicture
        if (active == null) {
            finishAndRemoveTask()
            return
        }
        playback = active
        playerView = GeckoView(this).also { view ->
            setContentView(view)
            view.setSession(active.player)
            // Gecko's clone needs a paintable document in the player session.
            active.player.loadUri("about:blank")
        }
        active.onClosed = {
            playerView?.releaseSession()
            playerView = null
            if (!isFinishing) finishAndRemoveTask()
        }
    }

    override fun onResume() {
        super.onResume()
        val active = playback ?: return
        if (returnOnResume) {
            returnToBrowser()
        } else if (!attemptedEntry) {
            attemptedEntry = true
            val params = PictureInPictureParams.Builder().setAspectRatio(active.aspectRatio).build()
            val entered = try {
                enterPictureInPictureMode(params)
            } catch (error: IllegalStateException) {
                Log.w(LOG_TAG, "Android rejected picture-in-picture", error)
                false
            }
            if (!entered) {
                Toast.makeText(this, "Allow picture-in-picture for FlowTube in Android settings", Toast.LENGTH_SHORT).show()
                active.close(pauseSource = false)
            }
        }
    }

    override fun onPictureInPictureModeChanged(inPictureInPicture: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(inPictureInPicture, newConfig)
        if (BuildConfig.DEBUG) Log.d(LOG_TAG, "Picture-in-picture active=$inPictureInPicture")
        if (inPictureInPicture) return
        if (lifecycle.currentState == Lifecycle.State.CREATED) {
            playback?.close(pauseSource = true)
        } else if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
            returnToBrowser()
        } else {
            returnOnResume = true
        }
    }

    private fun returnToBrowser() {
        val active = playback ?: return
        if (active.returningToBrowser) return
        active.returningToBrowser = true
        startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    override fun onDestroy() {
        playerView?.releaseSession()
        playerView = null
        playback?.close(pauseSource = true)
        super.onDestroy()
    }
}
