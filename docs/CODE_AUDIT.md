# FlowTube code audit

The audit started at `15ab104`, the FlowTube 0.4.0 preview 2 source. It covered the Android entry points, Gecko runtime and sessions, WebExtensions, Android resources and backup settings, Gradle build, GitHub Actions workflow, and device documentation.

## Verified findings and fixes

| Severity | Finding and source | Fix |
| --- | --- | --- |
| High | The addressless browser accepted arbitrary top-level destinations through `BrowserSession.createBrowserPage` and had no native authentication origin display. | Allowlisted embedded YouTube and Google authentication hosts, the managed uBlock dashboard, and the explicit debug probe. The native layout displays the committed authentication origin and uses Gecko security state for its connection indicator. Direct external HTTPS links with a user gesture hand off to Android. |
| High | `BrowserSession.start` could leave extension startup waiting indefinitely. A rejected controls installation stayed cached for the process, and normal startup proceeded with missing controls. | Added a 20-second startup deadline with an explicit retry screen. Actual failures allow retrying the failed operation. A late result from the current attempt can recover startup without a second installation. Both extensions must be ready for normal browsing. |
| High | `stopBackgroundPlayback` returned early when no PiP clone existed. Ordinary inline media could keep playing when the Activity stopped. | Pause the owned source on a real background transition and reject media starts from parked pages. Skip background teardown during configuration recreation. |
| High in the dependency advisory | GeckoView's Media3 dependencies resolved Guava 33.3.1-android, an affected version of CVE-2026-102554. | Constrain the runtime to Google's patched Android artifact, 33.7.2-android. |
| Medium | `progressDelegate` treated a failed first load like a successful one and had no deadline for a missing completion. Content loss could leave the splash over its recovery action. | Add a 25-second load deadline, explicit network and content-process errors, in-place retry for network failures, and one replacement session after content loss. |
| Medium | Page close paths left callbacks, bridge ports and browser delegates attached. Activity callbacks and Gecko surfaces also crossed session handoffs. | Centralize page teardown. Clear delegates, disconnect ports and remove owned callbacks. Check ownership before handling late events, preserve the session during Activity recreation, and release the clone independently of the source. |
| Medium | `minimizeFromBack` and preview capture could finish after navigation or another action. A second operation could replace the intended state. | Cancel pending work on navigation and close. Bound the bridge response to 300 ms and preview capture to 500 ms. Validate the current document before minimizing. Use the preview directly for a video that has never played. |
| Medium | PiP clone requests could wait indefinitely or outlive their source. A failure during Android's transition to PiP could occur before the Activity was marked pinned. | Associate requests with their source, serialize outstanding clone requests, add a 2.5-second deadline, and clear the clone on teardown. Remember early failures through Android's mode callback. |
| Medium | Floating controls posted commands without knowing whether the extension received or acted on them. The native side accepted loosely related document messages. | Match the session, top-level YouTube sender, current document, live port and request ID where applicable. Serialize controls, acknowledge outcomes, and report disconnects, failures and timeouts. |
| Medium | `controls.js` used a broad mutation observer for autoplay and swallowed bridge failures. It did not reconnect a lost native port or consistently cancel delayed page work. | Keep selectors together, use one bounded playback attempt, retry disconnected ports up to three times, guard delayed navigation against document changes, and clear page work on lifecycle events. |
| Medium | Rapid shared links could leave the saved destination at an older video. Task restoration stored only a regular watch ID, and shared text discarded the Shorts route. | Keep the latest explicit destination pending until Gecko commits it. Save the canonical public URL and last valid media position, preserve the Shorts route, and accept the previous task-state format. |
| Medium | The exported link picker and the browser used different URI parsing rules. Outgoing chooser links could use HTTP, and the share prompt forwarded arbitrary supplied text. | Use strict URI parsing and exact hosts, bound incoming URL and text lengths, normalize picker destinations to HTTPS, and use a validated public YouTube link for the native share sheet. |
| Low | Per-page previous-video history grew indefinitely. Preview capture retained a crop proportional to the full viewport. | Limit history to 32 entries per page. Keep a preview with a longest edge of at most 480 pixels. |
| Low | The manifest did not explicitly describe legacy backup exclusion or the manually enabled link-picker filters. | Add explicit pre-Android 12 backup exclusion and mark the YouTube link filters as manually configured. The existing Android 12+ rules exclude cloud and device transfer data. |
| Low | The workflow built and linted APKs without exercising app logic. | Run JVM and JavaScript regression tests and lint both build types in CI. Add an Android instrumentation suite for device runs. |

The first device run exposed a null Gecko security host despite the API annotation. The final code treats absent security information as unverified. On a fresh x86-64 emulator, extension startup hit its deadline and then opened the browser automatically about 15 seconds later, after uBlock Origin and the controls extension became ready.

## Architecture

`FlowTubeApplication` owns the process-wide Gecko runtime and extension operations. `BrowserSession` owns each browser page and its native callbacks. It keeps one visible or current page, one retained browse page or minimized media source, and a temporary clone while Gecko supplies the video surface. `MainActivity` owns Android views, PiP entry and actions, chooser intents, and display of the authentication origin. The application retains the browser through Activity recreation. If Android destroys a stopped Activity during audio playback, the browser stays open until the next Activity attaches or playback terminates.

URI and timestamp validation live in `YouTubeVideo.kt`. The content script handles YouTube's DOM and sends high-level commands. The host decides whether the current page may apply each command. Android task state contains only public video destinations and settings state. Gecko continues to own cookies and account sessions inside the app profile.

## Background audio review

The previous Activity stop path explicitly paused inline playback or closed the minimized source. The media delegate rejected every play event while stopped. Audio-only mode now authorizes continuation for one source that reported playback while the Activity was visible. It releases the clone, marks the original session inactive and leaves Gecko in control of the media element. Reattachment uses the same session and profile. Paused sources receive no play request. Android PiP entry depends on the preference and the source's playing state.

All background modes use GeckoView's mobile user agent and viewport. Selecting Audio only can give Android media controls to the source that is already playing. Selecting Off or PiP releases that ownership. The watch page stays open across mode changes.

A non-exported, non-sticky media playback service publishes a framework MediaSession and MediaStyle notification. Notification intents identify a particular playback target. Android and headset transport actions control its Gecko MediaSession. Gecko supplies state, title and available position. The service requests audio focus after entering the foreground. A paused transport expires after one minute. Closing the source, content-process failure, Stop and task removal release the transport.

If the playback target disappears before Android delivers the foreground start, the service still calls `startForeground()` with a temporary notification and shuts down once Android has delivered the last queued start. The canceled start creates no media session or audio focus request. The mode-switch and content-exit tests check that both the service and its notification are gone. [Android foreground service troubleshooting](https://developer.android.com/develop/background-work/services/fgs/troubleshooting#internal-exception-foregroundservicedidnotstartintimeexception)

The manifest declares `FOREGROUND_SERVICE` and `FOREGROUND_SERVICE_MEDIA_PLAYBACK` with service type `mediaPlayback`. FlowTube requests the service while the Activity is visible. Media-session notifications qualify for the Android 13 notification permission exemption. Gecko receives a high priority hint for the owned session and returns to default priority on release. The minimum remains API 26. [Foreground service launch](https://developer.android.com/develop/background-work/services/fgs/launch) · [Service types](https://developer.android.com/develop/background-work/services/fgs/service-types#media) · [Notification exemption](https://developer.android.com/develop/ui/views/notifications/notification-permission#media-sessions) · [Android audio focus](https://developer.android.com/media/optimize/audio-focus)

Mozilla reproduced mobile YouTube removing the media source when Firefox goes into the background. FlowTube's existing controls extension uses the Page Visibility approach from Mozilla's background-play add-on. The top-level mobile video page sees a visible document while its Gecko session owns the Android Audio only transport. Other modes and browsing pages see the actual visibility state. FlowTube clears the override on release, port disconnect or page exit. Gecko keeps its real inactive state in the background. Continued playback depends on YouTube's player behavior. [Mozilla investigation](https://bugzilla.mozilla.org/show_bug.cgi?id=2017451) · [Mozilla add-on approach](https://github.com/mozilla/video-bg-play) · [Device evidence](DEVICE_TESTING.md#background-audio)

## Security and release inputs

- Downloaded the official Firefox uBlock Origin 1.78.0 XPI and compared it with the bundled file. Both returned SHA-256 `47351e2b1a14e7843153a2b8a7dc16d58b9152348abbf81562b631c818d06c2d`. Its manifest uses all-origin access and blocking web requests for filtering and declares no data collection. Gecko handles the signed extension install. [Mozilla Add-ons package](https://addons.mozilla.org/firefox/downloads/file/5440433/ublock_origin-1.78.0.xpi)
- FlowTube's controls extension runs in top-level mobile and desktop YouTube documents. Native messaging is limited to its Gecko bridge and has no credential or cookie handlers. Remote debugging and cleartext traffic are disabled. [GeckoView extension documentation](https://firefox-source-docs.mozilla.org/mobile/android/geckoview/consumer/web-extensions.html) · [Gecko navigation and committed origins](https://source.firefox.dev/docs/mobile/android/geckoview/contributor/geckoview-architecture.html)
- The checked-in Gradle wrapper JAR and pinned distribution checksum matched the official Gradle 9.6.0 values. The workflow pins Actions by commit and uses read-only repository permissions. Release builds are unsigned. The public preview uses a development signing key as documented in the README. [Gradle checksums](https://gradle.org/release-checksums/) · [Android app signing](https://developer.android.com/studio/publish/app-signing)
- Queried OSV for 118 Maven coordinates from the original resolved release graph. It identified the Guava advisory. A follow-up query for 33.7.2-android returned zero records. The app's reachability of the affected Java deserialization code was outside the dependency check. [OSV API](https://google.github.io/osv.dev/api/) · [Google Guava advisory](https://github.com/google/guava/security/advisories/GHSA-xxph-c9ww-hj94)
- GeckoView remains pinned to 163.0.20261221090540 for the PiP viewport fix. Mozilla's Firefox advisories are a useful release reference, but an individual beta build's coverage depends on its source revision. Google can restrict embedded sign-in. [Mozilla advisories](https://www.mozilla.org/en-US/security/known-vulnerabilities/firefox/) · [Google OAuth policies](https://developers.google.com/identity/protocols/oauth2/policies)
- FlowTube remains under GPL-3.0-only. The README identifies the exact uBlock Origin source and GeckoView source revision and links their upstream licenses. [Project license](../LICENSE) · [Third-party source and credits](../README.md#license-and-credits)

## Verification

Run JVM, JavaScript, both lint and APK build variants from the repository root.

```powershell
node --test app/src/test/js/controls.test.cjs
.\gradlew.bat :app:testDebugUnitTest :app:lintDebug :app:lintRelease :app:assembleDebug :app:assembleRelease
.\gradlew.bat :app:assembleDebugAndroidTest
```

The Android suite uses real Gecko sessions. It injects location, offline and content-exit callbacks to exercise the native integration without requiring an actual outage or crash. It also plays a local WAV in Gecko to exercise the Android notification, continued playback in Settings, transport controls, and audio focus. See [the device guide](DEVICE_TESTING.md) for installing and running the suite.

| Check | Observed result |
| --- | --- |
| Kotlin/JVM | Five tests passed for supported and malformed links, timestamp precedence and overflow, origin policies, and finite media positions. |
| JavaScript | Six tests passed for scoping the mobile visibility override, bounded reconnect, stale acknowledgements, next-video URL selection, and navigation fallback timing. |
| Android on ARM64, API 37 | All eight instrumentation tests passed on the V2515, including rapid playback-mode changes and cleanup after a simulated Gecko content-process crash. |
| Android on x86-64, API 36 | All five tests from the first milestone passed on a fresh emulator. |
| Live playback on ARM64, API 37 | Mobile YouTube played for over 15 minutes in Audio only, first with Android Settings in front and then with the screen off. Each sample showed one unmuted stream and no PiP. Android's Pause command worked while the screen was off. |
| Local APKs and lint | Debug and release built for both architectures. Both debug APK signatures and both unsigned release APKs' 16 KB ZIP alignment verified. Debug and release lint each reported zero errors, nine warnings and one hint. |
| Local reproducibility | Both unsigned release APKs had matching SHA-256 values across two clean Windows builds with the Gradle build cache disabled. Gradle resolved the patched Guava Android variant on the release runtime classpath. |
| GitHub Actions | The first milestone completed the Ubuntu build, test, lint, clean rebuild comparison, and unsigned APK artifact upload. |

[First milestone GitHub Actions run](https://github.com/VaibhavGaikwad03/FlowTube/actions/runs/51367421271)

## Remaining risks and device checks

- Complete live Google sign-in, consent, redirects and account-specific challenges on a test account. The installed debug build was exercised without entering credentials.
- Check Shorts swipes, live streams, wide and vertical fullscreen, moving-video framing in PiP, system PiP expand and dismiss, next/previous behavior, and the Android share chooser with real YouTube traffic. Timing, DOM changes and media availability remain dependent on YouTube.
- The execution policy blocked the direct ADB launch of a timestamped deep link. Automated tests covered timestamp parsing and rapid shared destinations.
- Verify task restoration after actual OS process death, seek accuracy on restored videos, and recovery after toggling network connectivity mid-stream. The last reported media position is approximate. Gecko may omit position updates for some players. Browser history remains in the live session.
- Check long-session main and Gecko process memory, older Android versions starting at API 26, and 16 KB page-size runtime behavior on a compatible physical device.
- Android lint still reports the target SDK, dependency update and launcher artwork advisories. It also flags the PiP transition source rectangle, which needs the actual player bounds to verify the animation.
- If Gecko never completes a native extension operation, the app shows the startup error and retries wait on that same operation. Starting a fresh app process can retry runtime initialization.
