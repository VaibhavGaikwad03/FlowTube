package org.flowtube.android

import android.app.PendingIntent
import android.app.PictureInPictureParams
import android.app.PictureInPictureUiState
import android.app.RemoteAction
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.os.BadParcelableException
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import android.util.Rational
import android.view.View
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.core.graphics.createBitmap
import androidx.core.net.toUri
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoView

private const val SETTINGS_ACTION = "org.flowtube.android.OPEN_SETTINGS"
private const val SETTINGS_SHORTCUT = "settings"
private const val STATE_VIDEO = "video"
private const val STATE_VIDEO_URL = "videoUrl"
private const val STATE_PENDING_SHARE = "pendingShare"
private const val STATE_SETTINGS = "settings"
private const val PIP_CONTROL_ACTION = "org.flowtube.android.PIP_CONTROL"
private const val PIP_CONTROL_EXTRA = "control"

private enum class PipControl {
    Previous, PlayPause, Next,
}

class MainActivity : ComponentActivity() {
    internal lateinit var browser: BrowserSession
        private set
    private var settingsOpen by mutableStateOf(false)
    private var inPictureInPicture by mutableStateOf(false)
    private var pictureInPictureUnavailable = false
    private val browserViewId = View.generateViewId()
    private val supportsPictureInPicture by lazy {
        packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)
    }
    private val pipControls = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (!isInPictureInPictureMode || intent.action != PIP_CONTROL_ACTION) return
            when (PipControl.entries.getOrNull(intent.getIntExtra(PIP_CONTROL_EXTRA, -1))) {
                PipControl.Previous -> browser.changeFloatingVideo("previous")
                PipControl.PlayPause -> browser.toggleFloatingPlayback()
                PipControl.Next -> browser.changeFloatingVideo("next")
                null -> Unit
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen()
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        browser = (application as FlowTubeApplication).attachBrowser()
        browser.capturePlayerPreview = ::capturePlayerPreview
        browser.launchSharesheet = ::launchSharesheet
        browser.openExternalLink = ::openExternalLink
        browser.notice = { Toast.makeText(this, it, Toast.LENGTH_SHORT).show() }
        browser.dismissAndroidPictureInPicture = {
            pictureInPictureUnavailable = true
            if (isInPictureInPictureMode) moveTaskToBack(true)
        }
        inPictureInPicture = isInPictureInPictureMode
        settingsOpen = savedInstanceState?.getBoolean(STATE_SETTINGS) ?: (intent.action == SETTINGS_ACTION)
        if (supportsPictureInPicture) {
            ContextCompat.registerReceiver(
                this, pipControls, IntentFilter(PIP_CONTROL_ACTION), ContextCompat.RECEIVER_NOT_EXPORTED,
            )
        }

        setContent {
            val fullscreen = browser.fullscreen
            val landscapeFullscreen = fullscreen && browser.fullscreenVideoIsLandscape
            val startupLoading = browser.startupLoading && browser.error == null && !inPictureInPicture
            val darkTheme = isSystemInDarkTheme()
            val autoEnter = browser.canStartPictureInPicture && !settingsOpen
            val pictureInPictureRatio = browser.pictureInPicture?.aspectRatio ?: Rational(16, 9)
            val playing = browser.playbackPlaying
            val controlsAvailable = browser.canControlPlayback
            LaunchedEffect(autoEnter, pictureInPictureRatio, playing, controlsAvailable, inPictureInPicture) {
                if (supportsPictureInPicture) {
                    setPictureInPictureParams(pictureInPictureParams(pictureInPictureRatio, autoEnter))
                }
            }
            LaunchedEffect(landscapeFullscreen) {
                requestedOrientation = if (landscapeFullscreen) {
                    ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                } else {
                    ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                }
            }
            LaunchedEffect(fullscreen, startupLoading, darkTheme) {
                val controller = WindowCompat.getInsetsController(window, window.decorView)
                val bars = WindowInsetsCompat.Type.systemBars()
                controller.isAppearanceLightStatusBars = !startupLoading && !darkTheme
                controller.isAppearanceLightNavigationBars = !startupLoading && !darkTheme
                if (fullscreen) {
                    controller.systemBarsBehavior =
                        WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                    controller.hide(bars)
                } else {
                    controller.show(bars)
                }
            }
            val portrait = LocalConfiguration.current.orientation == Configuration.ORIENTATION_PORTRAIT
            val minimizeOnBack = portrait && browser.canMinimize
            BackHandler(
                enabled = !startupLoading && !inPictureInPicture &&
                    (fullscreen || browser.canGoBack || browser.miniplayerOpen || minimizeOnBack),
            ) {
                browser.navigateBack(allowMiniplayer = portrait)
            }

            val colors = if (darkTheme) darkColorScheme() else lightColorScheme()
            MaterialTheme(colorScheme = colors) {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = if (startupLoading) Color.Black else MaterialTheme.colorScheme.surface,
                ) {
                    val bounds = Modifier.fillMaxSize()
                    val playback = browser.pictureInPicture
                    Box(if (fullscreen || inPictureInPicture) bounds else bounds.safeDrawingPadding()) {
                        if (inPictureInPicture) {
                            Box(bounds.background(Color.Black)) {
                                if (playback != null) GeckoContent(playback.player, bounds, texture = true)
                            }
                        } else {
                            val openSession = browser.session
                            val error = browser.error
                            if (openSession != null) {
                                Column(bounds) {
                                    browser.signInOrigin?.let { origin ->
                                        Text(
                                            if (browser.signInSecure) origin else "$origin (verifying connection)",
                                            Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface)
                                                .padding(horizontal = 16.dp, vertical = 10.dp),
                                        )
                                    }
                                    GeckoContent(openSession, Modifier.weight(1f).fillMaxWidth(), viewId = browserViewId)
                                }
                            }
                            if (error != null) {
                                Column(
                                    modifier = bounds.background(MaterialTheme.colorScheme.surface)
                                        .clickable(interactionSource = null, indication = null) {},
                                    verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                ) {
                                    Text(error)
                                    Button(onClick = browser::retry) { Text("Retry") }
                                }
                            }
                            if (browser.miniplayerOpen) {
                                Miniplayer(
                                    browser,
                                    Modifier.align(Alignment.BottomEnd).padding(end = 12.dp, bottom = 60.dp),
                                )
                            }
                            if (startupLoading) StartupLoadingScreen(bounds)
                        }
                    }
                }
                if (settingsOpen && !inPictureInPicture) {
                    AlertDialog(
                        onDismissRequest = { settingsOpen = false },
                        title = { Text("FlowTube settings") },
                        text = {
                            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text("Background playback")
                                BackgroundPlayback.entries.forEach { mode ->
                                    Row(
                                        Modifier.fillMaxWidth().selectable(
                                            selected = browser.backgroundPlayback == mode,
                                            role = Role.RadioButton,
                                            onClick = { browser.selectBackgroundPlayback(mode) },
                                        ).padding(vertical = 4.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        RadioButton(selected = browser.backgroundPlayback == mode, onClick = null)
                                        Text(mode.label, Modifier.padding(start = 12.dp))
                                    }
                                }
                                Text(browser.blockerStatus)
                                TextButton(
                                    onClick = {
                                        settingsOpen = false
                                        browser.openFilterLists()
                                    },
                                    enabled = browser.canOpenFilterLists,
                                ) { Text("Filter lists") }
                                TextButton(onClick = ::openYouTubeLinkSettings) { Text("YouTube link settings") }
                                Text("Enable supported links in Android to choose an app when you open a YouTube video link.")
                            }
                        },
                        confirmButton = {
                            TextButton(onClick = { settingsOpen = false }) { Text("Done") }
                        },
                    )
                }
            }
        }
        lifecycleScope.launch(Dispatchers.IO) { registerSettingsShortcut() }
        val sharedVideo = if (savedInstanceState == null) {
            receiveVideo(intent)
        } else {
            savedInstanceState.getString(STATE_PENDING_SHARE)?.let(YouTubeVideo::fromLink)
        }
        val restored = savedInstanceState?.getString(STATE_VIDEO_URL)?.let(YouTubeVideo::fromLink)
            ?: savedInstanceState?.getString(STATE_VIDEO)?.takeIf(videoIdPattern::matches)?.let { YouTubeVideo(it, null) }
        if (browser.session != null && savedInstanceState == null && sharedVideo != null) {
            browser.openSharedVideo(sharedVideo)
        } else {
            browser.start(testPage(intent), restored, sharedVideo)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.action == SETTINGS_ACTION) settingsOpen = true
        testPage(intent)?.let(browser::openTestPage)
        receiveVideo(intent)?.let { video ->
            settingsOpen = false
            browser.openSharedVideo(video)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString(STATE_VIDEO_URL, browser.savedVideoUrl)
        outState.putString(STATE_PENDING_SHARE, browser.pendingSharedUrl)
        outState.putBoolean(STATE_SETTINGS, settingsOpen)
        super.onSaveInstanceState(outState)
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S && supportsPictureInPicture &&
            !settingsOpen && browser.canStartPictureInPicture
        ) {
            val ratio = browser.pictureInPicture?.aspectRatio ?: Rational(16, 9)
            enterPictureInPictureMode(pictureInPictureParams(ratio, autoEnter = false))
        }
    }

    override fun onPictureInPictureUiStateChanged(pipState: PictureInPictureUiState) {
        super.onPictureInPictureUiStateChanged(pipState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM && pipState.isTransitioningToPip) {
            showPictureInPicture()
        }
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        if (BuildConfig.DEBUG) Log.d(LOG_TAG, "Picture-in-picture active=$isInPictureInPictureMode")
        if (isInPictureInPictureMode) {
            if (pictureInPictureUnavailable) moveTaskToBack(true) else showPictureInPicture()
        } else {
            inPictureInPicture = false
            if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) restoreBrowserFromPictureInPicture()
        }
    }

    private fun showPictureInPicture() {
        if (inPictureInPicture) return
        inPictureInPicture = true
        browser.startPictureInPicture()
    }

    override fun onStart() {
        super.onStart()
        browser.onForeground()
        if (isInPictureInPictureMode) browser.startPictureInPicture()
    }

    override fun onStop() {
        if (!isChangingConfigurations) browser.onBackground()
        super.onStop()
    }

    override fun onDestroy() {
        if (supportsPictureInPicture) unregisterReceiver(pipControls)
        browser.capturePlayerPreview = null
        browser.launchSharesheet = null
        browser.openExternalLink = null
        browser.notice = null
        browser.dismissAndroidPictureInPicture = null
        (application as FlowTubeApplication).detachBrowser(isChangingConfigurations, isFinishing)
        super.onDestroy()
    }

    private fun capturePlayerPreview(bounds: RectF): GeckoResult<Bitmap>? {
        val view = findViewById<GeckoView>(browserViewId) ?: return null
        if (view.session !== browser.session || inPictureInPicture) return null
        return view.capturePixels().map { page ->
            page?.let {
                val left = (bounds.left * it.width).toInt()
                val top = (bounds.top * it.height).toInt()
                val right = (bounds.right * it.width).toInt()
                val bottom = (bounds.bottom * it.height).toInt()
                val width = right - left
                val height = bottom - top
                if (width <= 0 || height <= 0) return@let null
                val scale = minOf(1f, 480f / maxOf(width, height))
                val preview = createBitmap(
                    (width * scale).toInt().coerceAtLeast(1), (height * scale).toInt().coerceAtLeast(1),
                )
                Canvas(preview).drawBitmap(
                    it, Rect(left, top, right, bottom), Rect(0, 0, preview.width, preview.height),
                    Paint(Paint.FILTER_BITMAP_FLAG),
                )
                preview
            }
        }
    }

    override fun onPostResume() {
        super.onPostResume()
        if (!isInPictureInPictureMode) restoreBrowserFromPictureInPicture()
    }

    private fun restoreBrowserFromPictureInPicture() {
        inPictureInPicture = false
        pictureInPictureUnavailable = false
        browser.leavePictureInPicture()
    }

    private fun pictureInPictureParams(ratio: Rational, autoEnter: Boolean): PictureInPictureParams =
        PictureInPictureParams.Builder().setAspectRatio(ratio).apply {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) setAutoEnterEnabled(autoEnter)
            val playing = browser.playbackPlaying
            val controlsAvailable = browser.canControlPlayback
            val playPause = pipAction(
                PipControl.PlayPause,
                if (playing) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play,
                if (playing) "Pause video" else "Play video",
            ).apply { isEnabled = playing || controlsAvailable }
            setActions(
                if (controlsAvailable && maxNumPictureInPictureActions >= 3) {
                    listOf(
                        pipAction(PipControl.Previous, android.R.drawable.ic_media_previous, "Previous video"),
                        playPause,
                        pipAction(PipControl.Next, android.R.drawable.ic_media_next, "Next video"),
                    )
                } else {
                    listOf(playPause)
                },
            )
        }.build()

    private fun pipAction(control: PipControl, icon: Int, label: String): RemoteAction {
        val intent = Intent(PIP_CONTROL_ACTION).setPackage(packageName).putExtra(PIP_CONTROL_EXTRA, control.ordinal)
        val pending = PendingIntent.getBroadcast(this, control.ordinal, intent, PendingIntent.FLAG_IMMUTABLE)
        return RemoteAction(Icon.createWithResource(this, icon), label, label, pending)
    }

    private fun receiveVideo(intent: Intent): YouTubeVideo? {
        if (intent.action == OPEN_YOUTUBE_VIDEO) return intent.dataString?.let(YouTubeVideo::fromLink)
        if (intent.action != Intent.ACTION_SEND || intent.type != "text/plain") return null
        val video = try {
            intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.let(YouTubeVideo::fromSharedText)
        } catch (_: BadParcelableException) {
            null
        }
        if (video == null) Toast.makeText(this, "Share a YouTube video link to FlowTube", Toast.LENGTH_SHORT).show()
        return video
    }

    private fun openExternalLink(url: String): Boolean {
        if (inPictureInPicture || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return false
        val link = Intent(Intent.ACTION_VIEW, url.toUri()).addCategory(Intent.CATEGORY_BROWSABLE)
        return try {
            startActivity(link)
            true
        } catch (_: ActivityNotFoundException) {
            false
        }
    }

    private fun launchSharesheet(text: String, title: String?): Boolean {
        if (text.isBlank() || settingsOpen || inPictureInPicture ||
            !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
        ) return false

        val share = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
        if (!title.isNullOrBlank()) share.putExtra(Intent.EXTRA_SUBJECT, title)
        val chooser = Intent.createChooser(share, null).addFlags(Intent.FLAG_ACTIVITY_NO_USER_ACTION)
        return try {
            startActivity(chooser)
            true
        } catch (_: ActivityNotFoundException) {
            false
        }
    }

    private fun openYouTubeLinkSettings() {
        val app = Uri.fromParts("package", packageName, null)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                startActivity(Intent(Settings.ACTION_APP_OPEN_BY_DEFAULT_SETTINGS, app))
                return
            } catch (_: ActivityNotFoundException) {
                // Some Android builds expose the setting only through the app info page.
            }
        }
        startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, app))
    }

    private fun testPage(intent: Intent): String? = if (BuildConfig.DEBUG) {
        intent.getStringExtra("phase1") ?: intent.getStringExtra("phase2")
    } else {
        null
    }

    private fun registerSettingsShortcut() {
        val shortcuts = getSystemService(ShortcutManager::class.java) ?: return
        if (shortcuts.dynamicShortcuts.any { it.id == SETTINGS_SHORTCUT }) return
        val shortcut = ShortcutInfo.Builder(this, SETTINGS_SHORTCUT)
            .setShortLabel("Settings")
            .setIcon(Icon.createWithResource(this, R.mipmap.ic_launcher))
            .setIntent(
                Intent(this, MainActivity::class.java)
                    .setAction(SETTINGS_ACTION)
                    .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            )
            .build()
        shortcuts.addDynamicShortcuts(listOf(shortcut))
    }
}

@Composable
private fun StartupLoadingScreen(modifier: Modifier) {
    Column(
        modifier = modifier.background(Color.Black).pointerInput(Unit) { detectTapGestures { } },
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Image(
            painter = painterResource(R.drawable.flowtube_logo),
            contentDescription = null,
            modifier = Modifier.size(200.dp),
        )
        LinearProgressIndicator(
            modifier = Modifier.width(144.dp),
            color = Color(0xFF00E5FF),
            trackColor = Color(0xFF163238),
        )
        Text(
            text = "One moment. We’re pretending to hurry.",
            modifier = Modifier.padding(start = 24.dp, top = 12.dp, end = 24.dp),
            color = Color.White,
            style = MaterialTheme.typography.bodyMedium,
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
private fun Miniplayer(browser: BrowserSession, modifier: Modifier) {
    val playback = browser.pictureInPicture
    val preview = browser.miniplayerPreview
    val ratio = playback?.aspectRatio?.toFloat() ?: preview?.let { it.width.toFloat() / it.height } ?: 16f / 9f
    val playing = browser.playbackPlaying
    val videoWidth = minOf(208f, 200f * ratio).dp
    val videoHeight = videoWidth / ratio
    val bounds = Modifier.fillMaxSize()
    Box(
        modifier.size(width = maxOf(videoWidth, 112.dp), height = videoHeight)
            .clip(RoundedCornerShape(16.dp)).background(Color.Black),
        contentAlignment = Alignment.Center,
    ) {
        val frame = Modifier.width(videoWidth).aspectRatio(ratio)
        if (playback != null) {
            GeckoContent(playback.player, frame, texture = true)
        } else if (preview != null) {
            Image(preview.asImageBitmap(), null, frame, contentScale = ContentScale.Fit)
        }
        Box(
            bounds.clickable(
                onClickLabel = "Maximize miniplayer",
                role = Role.Button,
                onClick = browser::expandMiniplayer,
            ).semantics { contentDescription = "Video miniplayer" },
            contentAlignment = Alignment.Center,
        ) {
            if (playback == null && preview == null) {
                Text("Return to video", color = Color.White)
            }
        }
        MiniplayerButton(
            if (playing) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play,
            if (playing) "Pause video" else "Play video",
            Modifier.align(Alignment.BottomStart).padding(start = 4.dp, bottom = 4.dp),
            enabled = playing || browser.canControlPlayback,
            onClick = browser::toggleFloatingPlayback,
        )
        MiniplayerButton(
            R.drawable.ic_close,
            "Close miniplayer",
            Modifier.align(Alignment.BottomEnd).padding(end = 4.dp, bottom = 4.dp),
            onClick = browser::closeMiniplayer,
        )
    }
}

@Composable
private fun MiniplayerButton(
    icon: Int,
    label: String,
    modifier: Modifier,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    IconButton(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier.size(48.dp).semantics { contentDescription = label },
    ) {
        Box(
            Modifier.size(36.dp).background(Color.Black.copy(alpha = 0.72f), RoundedCornerShape(10.dp)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                painterResource(icon),
                contentDescription = null,
                modifier = Modifier.size(22.dp),
                tint = Color.White.copy(alpha = if (enabled) 1f else 0.5f),
            )
        }
    }
}

@Composable
private fun GeckoContent(session: GeckoSession, modifier: Modifier, texture: Boolean = false, viewId: Int = View.NO_ID) {
    key(session) {
        AndroidView(
            factory = { context ->
                GeckoView(context).apply {
                    id = viewId
                    isSaveEnabled = false
                    if (texture) setViewBackend(GeckoView.BACKEND_TEXTURE_VIEW)
                    setSession(session)
                }
            },
            modifier = modifier,
            onRelease = { it.releaseSession() },
        )
    }
}
