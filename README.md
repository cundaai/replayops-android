# ReplayOps Android SDK

```kotlin
implementation("ai.replayops:replayops-android:0.6.2")   // Maven Central
```

> **React Native, Flutter or .NET MAUI?** Use `@replayops/react-native` (npm),
> `replayops_flutter` (pub.dev) or `ReplayOps.Maui` (NuGet); they bring this SDK
> with them on Android, and need nothing added to Gradle. Every platform step by
> step: [replayops.ai/docs/mobile](https://replayops.ai/docs/mobile).

Session replay for native Android apps. An app has no DOM, so instead of a
mutation stream this records what the screen actually looked like — masked and
downscaled on the device — plus the touches and screen changes between frames.

```kotlin
class App : Application() {
  override fun onCreate() {
    super.onCreate()
    ReplayOps.start(this, ReplayOpsConfig(
      projectId = "…",
      apiKey = "ro_live_…",          // public, project-scoped
      endpoint = "https://replayops.ai",
    ))
    ReplayOps.identify("u_42", mapOf("plan" to "pro"))
  }
}
```

Needs `android.permission.INTERNET` (declared by the SDK from 0.6.0; React
Native and Flutter apps add nothing to Gradle, see
[replayops.ai/docs/mobile](https://replayops.ai/docs/mobile)). `minSdk` is 21; frames come from
`PixelCopy` on API 26+ and from a canvas render below that.

From Java, the config takes the three required values and setters for the rest:

```java
ReplayOpsConfig config = new ReplayOpsConfig("…", "ro_live_…", "https://replayops.ai");
config.setMaskAllText(true);
ReplayOps.start(this, config);
ReplayOps.identify("u_42");
```

The SDK needs no Google Play services, so it runs the same on devices without
them (Huawei AppGallery phones, Amazon Fire). HarmonyOS NEXT apps are not
Android apps and are not supported.

## What is captured

| | |
| --- | --- |
| Frames | Change-driven: an idle screen produces none, an unchanged one is never re-sent. ~25 KB per frame on a 1080×2400 screen at the default scale/quality. |
| Touches | Taps, double taps, long presses, scrolls and swipes, with the content description or resource id of what was touched. Positions are recorded in the frame's coordinate space, not raw device pixels, so a touch ring lands where the finger did. |
| Screens | From activity resume, sent as `app://ScreenName` — they become journey steps, so funnels and path analysis work the same as on the web. Single-activity apps should call `ReplayOps.setScreen(...)` on navigation. |
| Custom events | `ReplayOps.track("checkout_started", mapOf(...))`. |

Only this app's own window is captured — there is no `MediaProjection`, so no
system screen-record permission and nothing outside the app is ever visible.
Windows marked `FLAG_SECURE`, and video/camera surfaces, come back blank.

## Privacy

Masking happens **before** the image is encoded, so a masked value never exists
in the bytes that leave the device.

| Default | Behaviour |
| ------- | --------- |
| `maskInputs = true` | Every `EditText` is masked — typed values are the ones that are almost always personal. |
| always on | Password-typed inputs, whatever the configuration says. |
| `maskAllText = false` | `TextView`s stay readable, matching the web SDK. Turn it on for apps that show sensitive data everywhere. |
| always on (Compose) | Compose text fields, found through the semantics tree; password fields whatever the configuration says. `Modifier.replayOpsMask()` masks any composable. |
| `maskWebViews = true` | Every `WebView` is covered whole: its fields are DOM elements this SDK can't see. |
| always on | A Flutter `FlutterView` (Flutter without the `replayops_flutter` plugin) is covered whole. |
| `ReplayOps.mask(view)` | Mark anything else — an image, a chart, a signature, a label with a card number. |

**Compose.** The SDK reads only Compose's public semantics API, not its
internal (renamed-per-release) classes; verified with Compose UI 1.7.5 and
1.13.1 (`compose-latest/`). If a Compose screen cannot be read anyway, the
whole Compose view is masked rather than recorded unmasked.

### PIN and OTP screens

Where a finger lands on a keypad is the PIN. Pause touch recording while such a
screen is in front:

```kotlin
override fun onResume() { super.onResume(); ReplayOps.pauseTouchTracking() }
override fun onPause() { ReplayOps.resumeTouchTracking(); super.onPause() }
// Compose: DisposableEffect(Unit) { ReplayOps.pauseTouchTracking(); onDispose { ReplayOps.resumeTouchTracking() } }
```

While paused no touch reaches the session: no position, no kind, no target, so
nothing in the replay, the heatmap, rage-tap detection or Live. Frames are still
captured and masked; mask the keypad and the dots too (`Modifier.replayOpsMask()`),
so a pressed key can't show in a frame. A gesture that began or ended while
paused is dropped whole. The pause is not tied to a recording.

No frame is taken while the window is not visible (a stopped activity), and
masks are measured before the pixels are copied.

### Consent (KVKK/GDPR)

`requireConsent = true` records nothing until `ReplayOps.optIn(context)`.
`ReplayOps.optOut(context)` stops, deletes what was not sent and the anonymous
id, and is remembered across launches. Play Data safety answers are in
[replayops.ai/docs/mobile](https://replayops.ai/docs/mobile#privacy-and-the-stores).

## Configuration worth knowing

| Option | Default | Meaning |
| ------ | ------- | ------- |
| `samplingRate` | `1.0` | Fraction of launches recorded. |
| `minFrameIntervalMs` | `400` | Floor between frames; capture is change-driven on top of it. |
| `maxFrameIntervalMs` | `5000` | How often an unchanged screen is sent again while someone watches live; a recording carries it once. |
| `frameScale` / `frameQuality` | `1.0` / `60` | Frame resolution as a fraction of the screen's **density-independent pixels**, and JPEG quality. 1.0 is one pixel per dp — the resolution the player draws at, so the image needs no resampling, and the same setting means the same detail on a 2× and a 3× phone. |
| `maxFrameDimension` | `1200` | Longest edge in pixels. Caps large screens; applied on top of `frameScale`, never above it. |
| `maxBatchEvents` / `flushIntervalMs` | `12` / `10000` | Upload triggers, whichever comes first. |
| `debugLogging` | `false` | Logs what is captured and what the collector answers, under the `ReplayOps` tag. Integration only. |

## Local development

```bash
export ANDROID_HOME=~/Library/Android/sdk
gradle :replayops:testDebugUnitTest      # the pure rules (touch classification, screen URLs)
```

`demo/` is a self-driving app used to verify the whole path against a real
collector — it scrolls, navigates and comes back on its own:

```bash
gradle :demo:assembleDebug -Pro.project=… -Pro.key=… -Pro.endpoint=… -Pro.autopilot=true
adb install -r demo/build/outputs/apk/debug/demo-debug.apk
adb shell am start -n ai.replayops.demo/.CartActivity
adb logcat -s ReplayOps          # frames captured, batches uploaded
```

`DiagnosticsActivity` is the 0.2.0 check: a Compose form, a masked composable,
a WebView, and triggers for a hang, a JVM crash and a native crash
(`adb shell am start -S -n ai.replayops.demo/.DiagnosticsActivity --es action hang|crash|native|fill`;
start the app again to send a crash).

`WebViewProbeActivity` in the same app reports what a default Android WebView
gives the *browser* SDK — the measurements behind the "WebView (hybrid apps)"
section of the web SDK's install guide.

> Emulators often can't resolve DNS with the default settings; start one with
> `-dns-server 8.8.8.8` or uploads will fail (the SDK keeps retrying them).

## Network, crashes, hangs, performance

Both ride the same channels the browser SDK uses, so a mobile request shows up
in the replay's Network panel, a failure lands in the Error Inbox, and both
count toward the frustration score.

Android has no equivalent of iOS's `URLProtocol` — nothing sees every request an
app makes — so **network capture is explicit**:

```kotlin
// Most apps: one interceptor (Retrofit sits on OkHttp too)
OkHttpClient.Builder().addInterceptor(ReplayOpsInterceptor()).build()

// Anything else: record it where you already log
ReplayOps.recordRequest("GET", url, status, durationMs)
```

OkHttp is a `compileOnly` dependency: apps that don't use it never load the
interceptor and gain no dependency, and apps that do keep their own version.

**Method, URL, status and duration only** — never bodies or headers. A request
that never got a response is recorded as status 0 and counts as a real failure.

### Crashes, ANRs, hangs, performance

| | |
| --- | --- |
| JVM crashes | On by default (`recordCrashes`). Written to disk in the uncaught-exception handler, which then hands over to the app's previous handler (its own crash reporting keeps working); sent on the next launch under the session that crashed. |
| Native (NDK) crashes | Android 11+. Read on the next launch from the system's record of why the process died (`ApplicationExitInfo`); on Android 12+ with the crashing thread's stack from the tombstone. No native code or NDK build in the SDK. |
| ANRs | Android 11+, the same way: the system's thread dump, main thread first. |
| App hangs | On by default (`recordHangs`, `appHangThresholdMs = 2000`): the main thread not answering, with its stack, reported when it recovers. |
| Performance | On by default (`recordPerformance`). Every 2 s: frames per second (Choreographer) and memory. As they change: slow-frame share, frozen-frame count, and cold launch time (process start to the first activity's first frame). |
| Logs | `ReplayOps.log("card declined", "error")` — the Console panel; errors also reach the Error Inbox. |

Batches that could not be sent are kept on disk (at most 30, three days) and
sent on a later launch, with growing pauses for a batch the collector keeps
refusing.

## Crash symbolication

A release build is obfuscated by R8, so a crash arrives as `at a.c.run(SourceFile:17)`.
Upload the mapping your build already produced and ReplayOps rewrites the stack
into your own class and method names:

1. Build a release — the mapping lands at
   `app/build/outputs/mapping/release/mapping.txt`.
2. **Admin → Sourcemaps**, set the release version to the same string the SDK
   reports (`ReplayOpsConfig.releaseVersion`, defaulting to your `versionName`),
   and upload `mapping.txt`. It is recognised by name, so there is nothing to pick.
3. Open the crash in the Error Inbox and hit resolve — the retraced stack
   replaces the obfuscated one.

Keep these in your ProGuard rules, or the retraced stack has no line numbers:

```pro
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile
```

Frames from the framework or a library you didn't obfuscate pass through
unchanged, and a class the mapping doesn't know stays as it was rather than
being given an invented name. R8's synthetic classes (`$$ExternalSyntheticLambda0`)
resolve to the enclosing class, which is where the lambda was written.

## Not yet

In-session chat and permissioned remote control are web-only: both need an input
path back into the app, which a screen-frame stream does not have. Live
co-browsing itself works — a mobile visitor appears in the operator's Live list
next to the web ones and streams frames while watched.
