package org.flowtube.android

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.drawable.Icon
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.MediaSession as GeckoMedia
import java.util.UUID

internal enum class BackgroundPlayback(val label: String) {
    Off("Off"), PictureInPicture("Picture-in-Picture"), AudioOnly("Audio only")
}

// Only BrowserSession's accepted Gecko callbacks can establish a transport target.
internal class AudioTarget(val source: GeckoSession, val media: GeckoMedia, var title: String) {
    val id = UUID.randomUUID().toString()
    var rate = 1f
    var positionMs = PlaybackState.PLAYBACK_POSITION_UNKNOWN
    var measuredAt = SystemClock.elapsedRealtime()
    var playing = true
        set(value) {
            if (field == value) return
            val now = SystemClock.elapsedRealtime()
            if (field && positionMs >= 0) positionMs += ((now - measuredAt) * rate).toLong()
            measuredAt = now
            field = value
        }
}

class AudioPlaybackService : Service() {
    private val app get() = application as FlowTubeApplication
    private val audio by lazy { getSystemService(AudioManager::class.java) }
    private val handler = Handler(Looper.getMainLooper())
    private var lastStartId = 0
    private var target: AudioTarget? = null
    private var transport: MediaSession? = null
    private var request: AudioFocusRequest? = null
    private var interrupted = false
    private val expire = Runnable { finishPlayback() }
    private val noisy = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) pause()
        }
    }

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "Playback", NotificationManager.IMPORTANCE_LOW)
        )
        ContextCompat.registerReceiver(this, noisy, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
            ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        app.audioService = this
        sync(foregroundStart = intent?.action == ACTION_START)
        val current = target
        if (current != null && intent?.getStringExtra("target") == current.id) {
            when (intent.action) {
                "play" -> play()
                "pause" -> pause()
                "stop" -> finishPlayback(stop = true)
            }
        }
        return START_NOT_STICKY
    }

    internal fun sync(foregroundStart: Boolean = false) {
        val current = app.audioTarget
        if (target !== current) {
            releaseTransport()
            target = current
            if (current != null) {
                transport = MediaSession(this, "FlowTube").apply {
                    setCallback(object : MediaSession.Callback() {
                        override fun onPlay() { if (app.audioTarget === current) play() }
                        override fun onPause() { if (app.audioTarget === current) pause() }
                        override fun onStop() { if (app.audioTarget === current) finishPlayback(stop = true) }
                        override fun onCustomAction(action: String, extras: Bundle?) {
                            if (action == "stop") onStop()
                        }
                    }, handler)
                    isActive = true
                }
            }
        }
        if (current == null) {
            if (foregroundStart) {
                // Honor the pending foreground start even if Gecko stopped before Android delivered it.
                enterForeground(Notification.Builder(this, CHANNEL)
                    .setSmallIcon(android.R.drawable.ic_media_play)
                    .setContentTitle("FlowTube")
                    .setOnlyAlertOnce(true)
                    .build())
            }
            if (stopSelfResult(lastStartId)) {
                if (app.audioService === this) app.audioService = null
                stopForeground(STOP_FOREGROUND_REMOVE)
            }
            return
        }
        val session = requireNotNull(transport)
        publishState(current)
        session.setMetadata(MediaMetadata.Builder().putString(MediaMetadata.METADATA_KEY_TITLE, current.title).build())
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE)
        val notification = Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_media_play).setContentTitle(current.title)
            .setContentIntent(open).setOnlyAlertOnce(true).setOngoing(current.playing)
            .setStyle(Notification.MediaStyle().setMediaSession(session.sessionToken).setShowActionsInCompactView(0, 1))
            .addAction(action(current, if (current.playing) "pause" else "play",
                if (current.playing) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play))
            .addAction(action(current, "stop", android.R.drawable.ic_menu_close_clear_cancel)).build()
        if (!enterForeground(notification)) {
            finishPlayback()
            return
        }
        handler.removeCallbacks(expire)
        if (current.playing) {
            if (!focus(current)) finishPlayback()
        } else {
            if (!interrupted) abandonFocus()
            handler.postDelayed(expire, 60_000)
        }
    }

    private fun enterForeground(notification: Notification): Boolean = try {
        startForeground(NOTIFICATION_ID, notification)
        true
    } catch (error: IllegalStateException) {
        Log.w(LOG_TAG, "Android could not promote the playback service", error)
        false
    }

    internal fun publishState(current: AudioTarget) {
        if (current !== target) return
        val session = transport ?: return
        val state = if (current.playing) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED
        session.setPlaybackState(PlaybackState.Builder()
            .setActions(PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_STOP or
                PlaybackState.ACTION_PLAY_PAUSE)
            .addCustomAction("stop", "Stop", android.R.drawable.ic_menu_close_clear_cancel)
            .setState(state, current.positionMs, if (current.playing) current.rate else 0f, current.measuredAt).build())
    }

    private fun action(current: AudioTarget, name: String, icon: Int): Notification.Action {
        val intent = Intent(this, AudioPlaybackService::class.java).setAction(name)
            .putExtra("target", current.id).setData(Uri.fromParts("flowtube", current.id, null))
        return Notification.Action.Builder(Icon.createWithResource(this, icon),
            name.replaceFirstChar { it.uppercase() }, PendingIntent.getService(this, 0, intent,
                PendingIntent.FLAG_IMMUTABLE)).build()
    }

    private fun focus(current: AudioTarget): Boolean {
        if (request != null) return true
        lateinit var wanted: AudioFocusRequest
        wanted = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build())
            .setWillPauseWhenDucked(true)
            .setOnAudioFocusChangeListener({ change ->
                if (app.audioTarget === current && request === wanted) onFocusChanged(change)
            }, handler).build()
        if (audio.requestAudioFocus(wanted) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) return false
        request = wanted
        return true
    }

    private fun onFocusChanged(change: Int) {
        val current = target ?: return
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS -> {
                current.media.notifySystemAudioFocusChange(GeckoMedia.SYSTEM_AUDIO_FOCUS_PERMANENT_LOSS)
                finishPlayback()
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT, AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK ->
                if (current.playing) {
                    interrupted = true
                    current.media.notifySystemAudioFocusChange(GeckoMedia.SYSTEM_AUDIO_FOCUS_TRANSIENT_LOSS)
                }
            AudioManager.AUDIOFOCUS_GAIN -> if (interrupted) {
                interrupted = false
                current.media.notifySystemAudioFocusChange(GeckoMedia.SYSTEM_AUDIO_FOCUS_GAIN)
            }
        }
    }

    private fun play() {
        val current = target ?: return
        if (!interrupted && focus(current)) current.media.play()
    }

    private fun pause() {
        target?.media?.pause()
        cancelInterruption()
        abandonFocus()
    }

    private fun finishPlayback(stop: Boolean = false) {
        val current = target
        if (current != null && app.audioTarget === current) {
            app.audioTarget = null
            if (stop) current.media.stop() else current.media.pause()
        }
        sync()
    }

    private fun cancelInterruption() {
        if (interrupted) {
            target?.media?.notifySystemAudioFocusChange(GeckoMedia.SYSTEM_AUDIO_FOCUS_PERMANENT_LOSS)
            interrupted = false
        }
    }

    private fun abandonFocus() {
        request?.let(audio::abandonAudioFocusRequest)
        request = null
    }

    private fun releaseTransport() {
        handler.removeCallbacks(expire)
        cancelInterruption()
        abandonFocus()
        transport?.setCallback(null)
        transport?.release()
        transport = null
        target = null
    }

    override fun onTaskRemoved(rootIntent: Intent?) { finishPlayback() }

    override fun onDestroy() {
        if (app.audioService === this) app.audioService = null
        if (target != null && target === app.audioTarget) {
            target?.media?.pause()
            app.audioTarget = null
        }
        releaseTransport()
        unregisterReceiver(noisy)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?) = null

    internal companion object {
        const val ACTION_START = "org.flowtube.android.START_AUDIO_PLAYBACK"
        private const val CHANNEL = "playback"
        private const val NOTIFICATION_ID = 1
    }
}
