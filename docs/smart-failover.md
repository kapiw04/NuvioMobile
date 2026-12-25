# Smart Failover for Android

This fork extends Nuvio Mobile's internal player. It is based on the upstream `cmp-rewrite` branch at `d1f88ea`. The two AIOStreams installations and the TorBox account stay under your control. The APK contains none of your manifest URLs, provider keys or account details.

## Setup

1. Install the full APK. The debug package uses `com.nuviodebug.com`, so it can coexist with the official app. Starting with Smart Failover v2, use **Sign In** or **Sign In with Link** for a Nuvio account, or select **Continue Without Account** for local use. If no profile appears, choose **Manage Profiles → Add Profile** and enter a name. The APK uses Nuvio’s public client configuration. Local-only profiles remain separate from the official app. The build does not include dedicated TMDB or Trakt developer keys.
2. If your add-ons haven’t synced, install your existing AIOStreams manifest URLs under **Profile → Content & Discovery**. If your configurations only supply streams, also install your catalog and metadata add-on so Home and Search have titles to show. Check that the **add-on display names** contain the distinct words **Akademik** and **Dom**. A name inside a stream description does not identify a configuration. Keep the corresponding limits set in AIOStreams.
3. Pick the first source as usual. On Android the original-language audio option and English subtitles are the defaults for an unset preference. Saved language choices and explicit subtitle-off selections take precedence. Find **Smart Failover** in **Profile → Playback → Stream selection**. It uses the existing fallback switch, maximum number of alternatives (default 3) and opening timeout (default 15 seconds). A saved off setting stays off.

During recovery, tap **Sources** on the status message to take over. When the automatic choices run out, **Sources** is also available on the error screen. Manual selection retains the unfiltered list. Choosing an item there is an explicit override.

## Automatic selection rules

* The playing installation is identified by its complete add-on instance ID, which includes the installed manifest URL. Recovery and the next episode keep that installation even when two manifests share an ID, name or binge group. A missing match leaves the decision to you. Fresh automatic starts and last-link reuse only permit Dom when it is the sole selected add-on in the auto-selection settings. You can always start Dom manually.
* Akademik requires a size strictly below 2,000,000,000 bytes for a movie or 750,000,000 bytes for an episode. Exact file metadata takes priority. For a formatted size the comparison uses binary units and an extra unit of the last displayed digit as a rounding allowance.
* Dom allows up to 15,000,000 bits/s, including 4K. The player uses the higher of the reported bitrate and the average inferred from file size and runtime, when available. It skips an automatic candidate if the applicable cap cannot be checked. These checks depend on accurate add-on metadata. A file's average bitrate cannot guarantee a peak rate or a total mobile data budget across retries, seeks, cached bytes and network overhead.
* Source filters, regex and episode checks precede ranking. Candidate lists come from the requested video ID, season and episode. Contradictory episode filenames or resolver metadata are rejected. The player cannot detect every mislabeled file, different edit or missing language.

## Recovery

Nuvio's existing decoder retries, engine switch for decoder failures, playback progress guard, track matching, source replacement and debrid resolution are reused. The new path covers HTTP(S) playback from installed add-ons, including direct TorBox links and supported cached debrid results. It does not start torrents, add downloads, probe candidate media or change the external player, synchronized parties, local files, server sessions or Usenet into add-on recovery sessions.

* On an opening timeout, final error or premature end, the player checks Android's validated default network. If disconnected it waits on a temporary network callback for up to 60 seconds, then reopens the current link on reconnection. There are at most two such reopens per item. An outage does not count against source quality.
* An HTTP 401, 403, 404 or 410 on the initial media URL ends Media3 retries immediately. Nuvio retains its single alternate User-Agent attempt on a 403. Adaptive segments and transient errors keep Media3 handling.
* Recovery reuses the episode search when possible. A missing list or a likely expired link can fetch the exact installed add-on's stream list. A credential refresh gets one opportunity per playback run. Resolves are sequential. Changed playback keys, a manual choice or a new episode prevent a late result from replacing the current source.
* A continuous 12-second rebuffer or three stalls of at least 3 seconds within a minute trigger a downgrade. Pauses and scrubbing suspend detection. For ExoPlayer the ranking reserves 25% of observed bandwidth. Without a usable estimate, the player prefers the lightest known downgrade. It does not automatically upgrade during the same item.
* Stable playback for 30 seconds, failures and sustained buffering influence subsequent episode choices within the current player session. History is bounded and memory-only. An explicit binge-group preference still applies. Positions are restored in milliseconds, with pending startup resumes preserved. Different files can have different timelines. Audio and captions require matching tracks or available subtitle sources.

## Build and reproduce

Use Python 3, the repository Gradle wrapper, JDK 21, Android SDK 37.1 and build tools 36.0.0. For the account-enabled build the wrapper reads [Nuvio’s public discovery document](https://api.nuvio.tv/.well-known/nuvio) at build time, checks the service and endpoint, and supplies its public client settings to Gradle. It does not need your email, password or session. For an existing server configuration in `local.properties`, use Gradle directly. Running Gradle with empty settings produces a local-only APK like v1.

```sh
python3 scripts/with-nuvio-login.py -Pnuvio.app.versionName=1.1.0-beta.11-smart.3 -Pnuvio.app.versionCode=170 \
  :androidApp:assembleFullDebug :androidApp:assembleFullDebugAndroidTest
python3 scripts/with-nuvio-login.py :composeApp:testAndroidHostTest \
  --tests '*AccountSignInTest' --tests '*ProfileCreationTest' --tests '*features.player.*' --tests '*features.streams.*' \
  --tests '*DirectDebridStreamPreparerTest' --tests '*DirectDebridResolverTest'
```

On an isolated emulator with no user accounts, install both APKs and run the local playback scenarios.

```sh
adb install -r androidApp/build/outputs/apk/full/debug/androidApp-full-debug.apk
adb install -r androidApp/build/outputs/apk/androidTest/full/debug/androidApp-full-debug-androidTest.apk
adb shell am instrument -w -e class com.nuvio.android.SmartFailoverPlaybackTest \
  com.nuviodebug.com.test/androidx.test.runner.AndroidJUnitRunner
```

The fixture exercises a 404, a 403, a connection that hangs before the response, and an indexed MP4 that slows to one byte every three seconds after about nine seconds of media. Each case must reach the expected English caption on the replacement MP4 after one search for the same episode. The 750 MB candidate and the separate Dom installation with the same manifest ID must receive no requests. The stall case starts at 2.5 seconds and checks the later cue arrives too soon for a restart from the beginning. All media and stream lists come from the emulator's loopback interface.

For a separate outage test, use an English-language, disposable emulator with both Wi-Fi and cellular data enabled. Point `ANDROID_SERIAL` at that emulator. These commands temporarily disable both radios and restore them. The 404 case must display the waiting message before any add-on search, reopen the same URL on reconnection, and then recover from the repeated 404.

```sh
(
  set -eu
  test -n "${ANDROID_SERIAL:-}"
  test "$(adb shell getprop ro.kernel.qemu | tr -d '\r')" = 1
  restore_network() {
    adb shell svc data enable
    adb shell svc wifi enable
  }
  trap restore_network EXIT
  adb shell svc wifi disable
  adb shell svc data disable
  sleep 3
  (sleep 12 && restore_network) &
  adb shell am instrument -w -e outage true \
    -e class 'com.nuvio.android.SmartFailoverPlaybackTest#deadLinkRecoversWithEnglishCaptions' \
    com.nuviodebug.com.test/androidx.test.runner.AndroidJUnitRunner
  wait
)
```

Host tests inject short and repeated stalls, offline/online transitions, duplicate errors, credential renewal, competing manual actions, changed track IDs, profile boundaries and exhausted retry budgets.

The main fork files are `SmartSourcePolicy.kt` for restrictions, `SmartFailover.kt` for ranking and stall timing, `PlayerSmartRecovery.kt` for orchestration, and `PlaybackConnectivity.android.kt` for Android's network callback. Keep upstream's playback-key, track and source switch tests in the merge checks.

## Verification for the first Android build

The full debug APK passed signature verification. Its SHA-256 matched the installed APK on the Android 11 x86_64 emulator. All 773 selected host tests passed. All four loopback scenarios and the additional disconnected run passed. In four consecutive stall runs the first frame of the replacement was between 8.44 and 8.68 seconds into the clip. Each reached the expected English caption. Neither the oversized file nor the mock Dom installation was contacted.

These tests use local fixtures and ExoPlayer. Live TorBox and AIOStreams accounts, Libmpv recovery on hardware, physical-device battery use and long sessions on mobile networks remain unverified. Provider redirects and server-side behavior are outside the player's control.

## Account sign-in in v2

The v1 APK had empty server settings. Install the latest APK over v1 without uninstalling. On the Android 11 test emulator, the update retained the local profile. On a clean launch, **Sign In with Link** obtained a code from the live Nuvio service and reached **Waiting for approval**. No account was authorized during this test. Account sync and password sign-in still need a real account to verify.

## Diagnosing sign-in in v3

Check for **Smart Failover v3** in the top right of the sign-in screen. Android shows version code 170. The package and signing certificate are unchanged. Sign-in now reports whether requesting a code, checking approval or importing the approved session failed. A diagnostic such as “DNS lookup failed” or “HTTP 403” helps distinguish a connection failure from a response from the server. Share only the error text. Keep passwords, sign-in codes and verification links private.

The Android account client uses Nuvio’s existing IPv4-first address ordering for the official service. It keeps IPv6 addresses and limits connection setup to four seconds per address within the existing ten-second request timeout. Normal certificate checks still apply. The change does not add automatic retries of password submissions or switch to another account server.

### Verification for v3

The 786 selected host tests passed, including simulated email sign-in, device-link approval, session import, a rejected password, a denied code request and network error handling. These sign-in tests use a local MockWebServer. All five Android 11 playback scenarios above passed again. The installed APK matched the signed release asset by SHA-256.

To check the sign-in screen on a test device, install v3 over v2 and confirm the version label. Disable network access and try **Sign In with Link**. The emulator showed “Couldn’t get a sign-in code (DNS lookup failed).” The exact error can depend on DNS caching. Restore connectivity, reopen the app and try again. The live Nuvio service returned a code and the emulator showed **Waiting for approval** through multiple polls. Cancel the request without approving it. This verifies code creation and the waiting screen. It does not verify approval with a real account or account sync.
