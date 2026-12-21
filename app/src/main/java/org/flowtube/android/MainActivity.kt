package org.flowtube.android

import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.drawable.Icon
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.mozilla.geckoview.GeckoView

private const val SETTINGS_ACTION = "org.flowtube.android.OPEN_SETTINGS"
private const val SETTINGS_SHORTCUT = "settings"
private const val STATE_VIDEO = "video"
private const val STATE_PENDING_SHARE = "pendingShare"
private const val STATE_SETTINGS = "settings"

class MainActivity : ComponentActivity() {
    private lateinit var browser: BrowserSession
    private var settingsOpen by mutableStateOf(false)
    private val supportsPictureInPicture by lazy {
        packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen()
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        browser = ViewModelProvider(this)[BrowserSession::class.java]
        settingsOpen = savedInstanceState?.getBoolean(STATE_SETTINGS) ?: (intent.action == SETTINGS_ACTION)

        setContent {
            val fullscreen = browser.fullscreen
            val landscapeFullscreen = fullscreen && browser.fullscreenVideoIsLandscape
            LaunchedEffect(landscapeFullscreen) {
                requestedOrientation = if (landscapeFullscreen) {
                    ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                } else {
                    ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                }
            }
            LaunchedEffect(fullscreen) {
                val controller = WindowCompat.getInsetsController(window, window.decorView)
                val bars = WindowInsetsCompat.Type.systemBars()
                if (fullscreen) {
                    controller.systemBarsBehavior =
                        WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                    controller.hide(bars)
                } else {
                    controller.show(bars)
                }
            }
            BackHandler(enabled = fullscreen || browser.canGoBack, onBack = browser::navigateBack)

            val colors = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()
            MaterialTheme(colorScheme = colors) {
                Surface(modifier = Modifier.fillMaxSize()) {
                    val openSession = browser.session
                    if (openSession != null) {
                        key(openSession) {
                            val bounds = Modifier.fillMaxSize()
                            Box(bounds) {
                                AndroidView(
                                    factory = { context -> GeckoView(context).apply { setSession(openSession) } },
                                    modifier = if (fullscreen) bounds else bounds.safeDrawingPadding(),
                                    onRelease = { it.releaseSession() },
                                )
                                if (supportsPictureInPicture && browser.canStartPictureInPicture && !settingsOpen) {
                                    Button(
                                        onClick = ::startPictureInPicture,
                                        modifier = Modifier.align(Alignment.TopEnd).safeDrawingPadding().padding(12.dp),
                                    ) { Text("Picture-in-picture") }
                                }
                            }
                        }
                    } else {
                        Column(
                            modifier = Modifier.fillMaxSize().safeDrawingPadding(),
                            verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            val error = browser.error
                            if (error != null) {
                                Text(error)
                                Button(onClick = browser::retry) { Text("Retry") }
                            } else {
                                CircularProgressIndicator()
                                Text("Starting uBlock Origin")
                            }
                        }
                    }
                }
                if (settingsOpen) {
                    AlertDialog(
                        onDismissRequest = { settingsOpen = false },
                        title = { Text("FlowTube settings") },
                        text = {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(browser.blockerStatus)
                                TextButton(
                                    onClick = {
                                        settingsOpen = false
                                        browser.openFilterLists()
                                    },
                                    enabled = browser.canOpenFilterLists,
                                ) { Text("Filter lists") }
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
            receiveSharedVideo(intent)
        } else {
            savedInstanceState.getString(STATE_PENDING_SHARE)?.let(YouTubeVideo::fromSharedText)
        }
        browser.start(testPage(intent), savedInstanceState?.getString(STATE_VIDEO), sharedVideo)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.action == SETTINGS_ACTION) settingsOpen = true
        testPage(intent)?.let(browser::openTestPage)
        receiveSharedVideo(intent)?.let { video ->
            settingsOpen = false
            browser.openSharedVideo(video)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString(STATE_VIDEO, browser.videoId)
        outState.putString(STATE_PENDING_SHARE, browser.pendingSharedUrl)
        outState.putBoolean(STATE_SETTINGS, settingsOpen)
        super.onSaveInstanceState(outState)
    }

    override fun onStop() {
        browser.cancelPendingPictureInPicture()
        super.onStop()
    }

    override fun onPostResume() {
        super.onPostResume()
        (application as FlowTubeApplication).pictureInPicture?.takeIf { it.returningToBrowser }
            ?.close(pauseSource = false, sourceVisible = true)
    }

    private fun startPictureInPicture() {
        browser.startPictureInPicture {
            startActivity(Intent(this, PictureInPictureActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }

    private fun receiveSharedVideo(intent: Intent): YouTubeVideo? {
        if (intent.action != Intent.ACTION_SEND || intent.type != "text/plain") return null
        val video = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.let(YouTubeVideo::fromSharedText)
        if (video == null) Toast.makeText(this, "Share a YouTube video link to FlowTube", Toast.LENGTH_SHORT).show()
        return video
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
