# FlowTube device testing

## Verify Phase 1 on a phone

Use an ARM64 Android device with internet access, USB debugging enabled and the Android SDK platform tools on your PATH. Select Off or Picture-in-Picture for the mobile YouTube checks. Run these commands with one device connected, or add `-s SERIAL` after `adb`.

```sh
adb devices -l
adb shell getprop ro.product.cpu.abi
adb install -r app/build/outputs/apk/debug/app-arm64-v8a-debug.apk
adb shell am start -W -n org.flowtube.android/.MainActivity
adb logcat -d -s FlowTube
```

1. Look for `uBlock Origin 1.78.0 enabled` in the log and the mobile YouTube home page on the phone. Start from a fresh install to observe the install prompt diagnostic.
2. Run `adb shell am start -n org.flowtube.android/.MainActivity --es phase1 cosmetic`. On Raymond Hill's test page, the ordinary list item should remain visible while both `.ADBox` test items should be hidden.
3. Run `adb shell am start -S -n org.flowtube.android/.MainActivity --es phase1 filters`. Confirm that **Auto-update filter lists** is checked and that the selected lists have loaded. Leave FlowTube open on an internet connection until an eligible stale list refreshes. Record its update time before and after the automatic refresh. The **Update now** control is a separate check for on-demand fetching.
4. To check extension state across restarts, reopen **Filter lists** with `adb shell am start -S -n org.flowtube.android/.MainActivity --es phase1 filters`. The log should say `Reusing installed uBlock Origin`. The filters and their saved update times should still be present.
5. Run `adb shell am start -S -n org.flowtube.android/.MainActivity` to reopen mobile YouTube. Play several recent long videos. Confirm advancing video and audio and seek to another point.
6. Run `adb shell am start -S -n org.flowtube.android/.MainActivity --es phase1 control` and play the same videos while signed out. The debug control uses a temporary private Gecko session where uBlock Origin has no permission to run. Record video IDs, timestamps and whether either run showed ads. A comparison where the control also receives no ads is inconclusive for YouTube ad blocking. Cold-launch FlowTube without extras to end the control.

The `phase1` intents are available in the debug build. The app presents the site without a browser address bar or tab interface.

## Verify playback and navigation on a phone

1. Start FlowTube normally. Run `adb shell am start -n org.flowtube.android/.MainActivity --es phase2 playback` in the debug build to open the fixed *Big Buck Bunny* test page.
2. Turn off auto-rotate with the phone in portrait. Tap **Play**, then enter fullscreen through the player. Check that the video switches to landscape and keeps playing. Press Android Back once to return to the portrait inline player.
3. Pause playback, press Home, and reopen FlowTube from the launcher. The watch page should remain, with no floating player or background audio.
4. To check Android task restoration in a debuggable build, seek to a known point on a watch page, pause, press Home, and run `adb shell pidof org.flowtube.android`. Replace `PID` in `adb shell run-as org.flowtube.android kill -9 PID` with the main process ID. Reopen FlowTube from the launcher. Check that the watch page reopens under a new process and offers the last reported position. Browser history belongs to the original live session.
5. Press Home during inline playback and confirm that the floating player shows moving video with audio. Expand it to return to inline playback. Repeat from fullscreen and check that the whole frame fits the floating window at its default size and after resizing. Expand to return to fullscreen, then enter PiP again and close the window to check that audio stops. Repeat with a vertical video that supports fullscreen.
6. Check the FlowTube launcher shortcut. Open **Filter lists**, check that the uBlock Origin dashboard loaded, and press Back. `adb logcat -d -s FlowTube` shows extension startup and content-process failures. Debug builds also log fullscreen and picture-in-picture transitions.
7. Scroll YouTube Home or search results and open one of the visible videos. Press **Back** during inline portrait playback. Check that the same items are visible at the same scroll position and the video keeps playing. Pause using the button on the video, tap the video to expand it, then swipe down. Check that the paused miniplayer shows the same frame without audio. Open a video directly and minimize it before starting playback. Check that its thumbnail appears over YouTube Home, **Play** starts it there, and **Close** dismisses it and stops audio.
8. Press **Home** during playback from the watch page or in-app miniplayer, then tap the Android PiP window. Check **Pause** and **Play**, skip to another video with **Next**, and return to the prior video with **Previous**. Expand and close using Android's buttons.
9. Open a Short from YouTube Home. Swipe up and down on the video to move between reels. Press **Back** and confirm that navigation returns to the feed without opening the miniplayer.

## Background audio

Long-press FlowTube and open **Settings → Background playback**. Use a public video longer than 15 minutes and record its starting position, app PID and active unmuted output. Select **Audio only**, play the video, press Home and open Android Settings. Record the active stream count for FlowTube's UID and the media session state periodically. After at least 15 minutes, verify elapsed position and the original video on return.

On a debug build, launch the long test video with `adb shell am start -S -n org.flowtube.android/.MainActivity --es phase2 background`. Confirm that the mobile player is visible before leaving FlowTube. Switch to Off and PiP separately and check that the same mobile page remains open.

```sh
adb shell dumpsys media_session
adb shell dumpsys audio
adb shell dumpsys activity services org.flowtube.android
adb shell dumpsys activity activities
```

Repeat with a paused video, the in-app miniplayer and both other background modes. Exercise notification and headset controls, Stop, a competing audio app, a call, disconnecting the active route, removing the task and interrupting the network. Check that Stop removes the service and focus gain leaves manually paused media paused. Record the device and YouTube account eligibility for each run.

**Observed on V2515, ARM64, API 37.** Harvard CS50’s Introduction to Programming with Python produced one started, unmuted FlowTube output and a playing Android media session with the course title. On Home or switching to Settings, audio ended within seconds. A diagnostic build recorded the document becoming hidden and Gecko reporting Stop six milliseconds later. FlowTube still owned the playing source at Activity stop. Raising the Gecko session priority produced the same outcome. The 15-minute YouTube continuation criterion failed. Account eligibility was not established. [Test video](https://www.youtube.com/watch?v=nLRL_NcnK-4)

**Mobile YouTube retest after the service startup fix.** Big Buck Bunny produced one started, unmuted stream in the original Audio only implementation. After pressing Home and opening Settings, the stream, Android media session and service were gone by the first sample at two seconds. FlowTube kept the same process and returned to the watch page without starting playback. In PiP, the same video kept one unmuted stream with the FlowTube task pinned over Settings at the three-second check. All eight instrumentation tests passed, including both tests that previously crashed when playback ended before service startup. [Test video](https://www.youtube.com/watch?v=aqz-KE-bpKQ) · [Mozilla investigation](https://bugzilla.mozilla.org/show_bug.cgi?id=2017451#c9)

**Desktop site prototype on V2515, ARM64, API 37.** Harvard CS50’s Python course played for 15 minutes with Android Settings in front and no PiP. The prototype opened YouTube’s desktop layout. FlowTube now uses the mobile site in Audio only. [Test video](https://www.youtube.com/watch?v=nLRL_NcnK-4)

**Mobile YouTube with the visibility override on V2515, ARM64, API 37.** Harvard CS50’s Python course played for over 15 minutes in Audio only. Android Settings was in front for about 10 minutes and the screen then timed out. Each sample showed one started, unmuted FlowTube stream, the same app process and media service, and no PiP task. Android's media Pause command worked with the screen off. The reported position advanced from 15:05 to 30:15. On return, the same mobile watch page remained open when switching among all three modes. All eight instrumentation tests passed on the same build. [Test video](https://www.youtube.com/watch?v=nLRL_NcnK-4)

The instrumentation control loads a local looping WAV into a real Gecko media element, recreates the Activity, opens Android Settings and checks the notification token and playback state. It then controls that element through Android and exercises focus loss, gain and cleanup. A 60-second background run passed on the V2515, with one started, unmuted FlowTube stream at each of three system audio samples. The optional duration argument extends the background interval.

```sh
adb shell am instrument -w -e class org.flowtube.android.BackgroundAudioTest -e backgroundMs 900000 org.flowtube.android.test/androidx.test.runner.AndroidJUnitRunner
```

## Verify sharing on a phone

1. With FlowTube closed, share `https://youtu.be/aqz-KE-bpKQ?t=90` from another app and select **FlowTube**. Play the video and check that it starts at 1:30.
2. Pause playback and press Home to leave FlowTube running in the background, then share a second video using a YouTube watch URL with `t=1m5s`. Check that the app opens that video at 1:05. Use Android Back to return to the preceding page.
3. Share text without a YouTube video link. Check that FlowTube shows a prompt to share a YouTube video link and keeps the current page.

## Run the Android regression suite

Build the debug APK and the instrumentation APK. Use the ARM64 debug APK on a phone and the x86-64 debug APK on an x86-64 emulator. Select the target with `adb -s SERIAL` if multiple devices are connected.

```sh
./gradlew :app:assembleDebug :app:assembleDebugAndroidTest
adb install -r app/build/outputs/apk/debug/app-arm64-v8a-debug.apk
adb install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb shell am instrument -w org.flowtube.android.test/androidx.test.runner.AndroidJUnitRunner
```

The suite opens FlowTube and exercises Gecko session recovery and browser UI state. See the [code audit](CODE_AUDIT.md) for executed results and live playback checks.

## Playback and lifecycle results

- On the Android 17 ARM64 phone, v0.4 displayed a wide video in the default-size PiP window and expanded it back to fullscreen. All six bars of a vertical test video remained visible at default and enlarged PiP sizes. Closing the vertical PiP window stopped its audio. Android share intents opened timestamped videos on a cold start and in a running session. [Wide test video](https://www.youtube.com/watch?v=eRsGyueVLvQ) · [Vertical test video](https://www.youtube.com/watch?v=ATijb-zwkaU)
- On the Android 17 ARM64 phone with auto-rotate off, YouTube's fullscreen button switched a wide video to landscape. Android Back returned to the portrait inline player. Audio and the original app process continued across both transitions.
- The app reopened the same watch page after its process was killed while backgrounded. Short foreground tests on the same device showed roughly 306–317 MiB proportional set size for the main app process across YouTube Home and playback. Separate Gecko content processes and longer playback sessions were outside those memory samples.
- During inline playback, Android showed an active media audio stream. That stream stopped after Home, and the watch page was still present when reopened.
- On the Android 17 ARM64 phone, *Big Buck Bunny* continued with moving video and active audio in the floating player over the launcher. Expanding returned to the same video with audio still active. Closing the window stopped the app's audio. FlowTube v0.4 uses GeckoView 163 beta, which fits the video to the device-width viewport at the default PiP size. [GeckoView example](https://bugzilla.mozilla.org/show_bug.cgi?id=2065587) · [Cropping issue](https://bugzilla.mozilla.org/show_bug.cgi?id=2095129) · [Android picture-in-picture guide](https://developer.android.com/develop/ui/views/picture-in-picture)

## Phase 1 results

- The debug builds passed `:app:assembleDebug` and `:app:lintDebug`. The ARM64 APK passed APK signature and 16 KB ZIP alignment checks.
- On an Android 17 ARM64 phone, GeckoView opened the mobile YouTube site. During *Big Buck Bunny 60fps 4K* playback, the player advanced from 0:41 to 1:09 and Android reported a started, unmuted media audio stream for FlowTube. [Test video](https://www.youtube.com/watch?v=aqz-KE-bpKQ)
- Gecko identified the packaged uBlock Origin 1.78.0 as signed, active and enabled. The extension persisted across cold starts and an APK update. On the phone, the dashboard showed auto-updates enabled, 144,142 network filters and 56,341 cosmetic filters. Multiple lists showed refresh timestamps from the current test without pressing **Update now**.
- The two EasyList cosmetic probes were hidden in the normal profile and visible in the private control on the same phone.
- On the same phone, the private control showed a sponsored pre-roll for *I Built 100 Houses And Gave Them Away!* Normal FlowTube playback still showed startup buffering at the 13-second check, then played the video to 0:27 with no ad observed. Seeking resumed playback at 6:07. This comparison covered one ad served in the control. [Test video](https://www.youtube.com/watch?v=KkCXLABwHP0)

## Dependencies and source

- FlowTube's bundled content script handles video links and the downward gesture on mobile YouTube. GeckoView keeps the browsing page open in its original session while the video uses a separate session. [GeckoView WebExtension guide](https://firefox-source-docs.mozilla.org/mobile/android/geckoview/consumer/web-extensions.html)
- GeckoView 163.0.20261221090540 is pinned from Mozilla's Maven beta channel for the picture-in-picture viewport fix. FlowTube uses the standard signed WebExtension installer. On startup, it installs a newer bundled uBlock Origin package over an older profile installation and reuses the installed add-on if it is already current. An upgrade from signed 1.77.4 to signed 1.78.0 on the Android 17 ARM64 phone kept Gecko's original extension install timestamp and reported the newer extension enabled. uBlock Origin manages list storage, startup filtering and the refresh schedule. [GeckoView embedder guide](https://source.firefox.dev/docs/mobile/android/geckoview/consumer/geckoview-quick-start.html) · [Extension controller API](https://mozilla.github.io/geckoview/javadoc/mozilla-central/org/mozilla/geckoview/WebExtensionController.html)
- `app/src/main/assets/ublock-origin.xpi` is the unmodified official Firefox package for uBlock Origin 1.78.0. Its SHA-256 is `47351e2b1a14e7843153a2b8a7dc16d58b9152348abbf81562b631c818d06c2d`. The package declares access to all web origins and blocking web requests because uBlock Origin uses these permissions to apply its rules. This app approves the packaged ID and version without granting private browsing or technical and interaction data collection. [Official XPI](https://addons.mozilla.org/firefox/downloads/file/5440433/ublock_origin-1.78.0.xpi) · [uBlock Origin source and build scripts](https://github.com/gorhill/uBlock/tree/832faa22c8a42c1b580b396c7c6e4d822cc7edbd) · [Filter list sources](https://github.com/uBlockOrigin/uAssets)
- The FlowTube application code is licensed under GPL-3.0-only. uBlock Origin is distributed under its upstream license and includes its own license notices. GeckoView is distributed under the MPL-2.0 with its upstream notices and corresponding source. [FlowTube license](LICENSE) · [GeckoView source revision](https://hg.mozilla.org/releases/mozilla-beta/rev/94c3fd3e559face59b094f97d89bc6cdb4bef2df) · [Mozilla Public License](https://www.mozilla.org/MPL/2.0/)
- GeckoFlux (MIT) and AdBlockerBrowser (MPL-2.0) were reference implementations. FlowTube uses original Android host code and the official extension. [GeckoFlux](https://github.com/VrajeshShah/GeckoFlux) · [AdBlockerBrowser](https://github.com/pankajjangid/AdBlockerBrowser)
