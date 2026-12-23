<p align="center">
  <img src="app/src/main/res/drawable-nodpi/flowtube_logo.png" width="144" height="144" alt="FlowTube's blue and cyan play-loop logo">
</p>

<h1 align="center">FlowTube</h1>

<p align="center">An open-source Android app for watching YouTube with built-in ad blocking.</p>

<p align="center">
  <strong><a href="https://github.com/VaibhavGaikwad03/FlowTube/releases/download/v0.4.0-preview.2/FlowTube-0.4.0-preview.2-arm64-v8a.apk">Download for Android</a></strong>
  · <a href="https://github.com/VaibhavGaikwad03/FlowTube/releases">Releases</a>
  · <a href="#build-from-source">Build from source</a>
</p>

## Get FlowTube

The **v0.4.0-preview.2** release runs on ARM64 phones with Android 8.0 or later. Download the APK, open it, and follow Android's install prompts. This preview uses a development signing key. Android updates must use the same signing identity. [Release notes](https://github.com/VaibhavGaikwad03/FlowTube/releases/tag/v0.4.0-preview.2) · [Android signing guide](https://developer.android.com/studio/publish/app-signing)

## What you can do

- **Browse with ad blocking.** FlowTube opens YouTube in GeckoView with uBlock Origin already enabled. Swipe down from the top of mobile YouTube Home to refresh the feed.
- **Keep watching while you browse.** Press Back or swipe down on an inline long video to open the miniplayer. Tap it to expand or use its playback controls. Vertical swipes in Shorts move between reels.
- **Watch over other apps.** Press Home during playback to open Android picture-in-picture on supported devices. Tap the floating player for playback controls and, when available, previous and next video controls.
- **Open links directly.** Use **Share → FlowTube** for YouTube videos, Shorts, and live streams. Shared timestamps carry over to playback.
- **Share videos and Shorts.** Tap **Share** in FlowTube to open the Android share sheet with the video link.
- **Go fullscreen.** Wide videos switch to landscape in fullscreen. Press Back to return to your previous orientation.

Long-press the FlowTube launcher icon and choose **Settings → Filter lists** to manage uBlock Origin. To try signing in, open **You → Sign in** in the embedded site. Google can restrict sign-in inside embedded browsers. [Google OAuth policies](https://developers.google.com/identity/protocols/oauth2/policies)

### Background playback in source builds

Long-press the launcher icon, open **Settings**, and choose **Background playback**. All three modes use mobile YouTube. **Picture-in-Picture** is the default. **Audio only** keeps an already-playing video audible in the background and offers Android media controls without a floating window. Switching modes keeps the current page open. The Android media Stop control ends the listening session. [Device results](docs/DEVICE_TESTING.md#background-audio)

Mobile YouTube played for over 15 minutes on the tested Android 17 phone, first behind Android Settings and then with the screen off. Android's media Pause command worked while the screen was off. [Device results](docs/DEVICE_TESTING.md#background-audio)

### YouTube link picker

Open **FlowTube Settings → YouTube link settings**, turn on **Open supported links**, and add the YouTube domains you use. If Android shows **Opens in YouTube** next to a domain, turn off **Open supported links** under **Android Settings → Apps → YouTube → Open by default**, then add that domain in FlowTube. Android will route those video links to a picker that offers FlowTube and available apps. [How Android handles web links](https://developer.android.com/training/app-links/verify-applinks#allow-user-choose-app)

## Privacy

FlowTube has no account backend or analytics. YouTube and uBlock Origin use the app-private Gecko profile, and Android backup excludes that profile. The app uses HTTPS-only mode and keeps remote debugging disabled.

## Build from source

Use JDK 17, Android SDK Platform 37.2, and Build Tools 36.1.0. Set `ANDROID_HOME` to the SDK directory or open the project in Android Studio.

```powershell
.\gradlew.bat :app:assembleDebug :app:lintDebug
.\gradlew.bat --no-build-cache :app:assembleRelease :app:lintRelease
```

On macOS or Linux, run the same tasks with `sh ./gradlew`. Gradle writes separate ARM64 and x86-64 APKs under `app/build/outputs/apk/`. Release APKs are unsigned by default and require signing before installation. The GitHub Actions workflow checks that unsigned release builds are reproducible. [Build workflow](.github/workflows/android.yml) · [Device testing guide](docs/DEVICE_TESTING.md)

## License and credits

FlowTube is licensed under GPL-3.0-only. It bundles the official uBlock Origin 1.78.0 extension and Mozilla GeckoView. [FlowTube license](LICENSE) · [uBlock Origin source](https://github.com/gorhill/uBlock/tree/832faa22c8a42c1b580b396c7c6e4d822cc7edbd) · [GeckoView source](https://hg.mozilla.org/releases/mozilla-beta/rev/94c3fd3e559face59b094f97d89bc6cdb4bef2df) · [Mozilla Public License](https://www.mozilla.org/MPL/2.0/)

FlowTube is an independent project. YouTube is a trademark of Google LLC.
