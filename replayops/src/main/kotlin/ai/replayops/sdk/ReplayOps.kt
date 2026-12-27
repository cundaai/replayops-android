package ai.replayops.sdk

import android.app.Application
import android.view.View

/**
 * Session replay for native Android apps.
 *
 * ```kotlin
 * ReplayOps.start(application, ReplayOpsConfig(
 *   projectId = "…", apiKey = "ro_live_…", endpoint = "https://replayops.ai"))
 * ```
 *
 * A native app has no DOM, so instead of a mutation stream this records what
 * the screen actually looked like — masked and downscaled on the device — plus
 * the touches and screen changes between frames. Capture is change-driven: an
 * idle screen produces nothing.
 */
object ReplayOps {
  const val SDK_VERSION = "0.6.2"

  private var recorder: SessionRecorder? = null
  /** What `start` was given while it waited for consent. */
  private var waiting: Pair<Application, ReplayOpsConfig>? = null
  private var app: Application? = null
  /**
   * The activity a wrapper (React Native, Flutter) said is in front, kept for
   * a recording that starts later, on `optIn`.
   */
  private var lastActivity: java.lang.ref.WeakReference<android.app.Activity>? = null

  /** Marking views is useful before `start`, so this outlives any recording. */
  @JvmStatic
  val privacy = PrivacyRegistry()

  /**
   * Starts recording. Safe to call more than once — later calls are ignored.
   *
   * Nothing is recorded when the user has opted out, or when
   * [ReplayOpsConfig.requireConsent] is set and [optIn] has not been called yet;
   * in that case recording starts by itself on [optIn].
   */
  @JvmStatic
  @JvmOverloads
  fun start(application: Application, config: ReplayOpsConfig, currentActivity: android.app.Activity? = null) {
    if (recorder != null) return
    currentActivity?.let { lastActivity = java.lang.ref.WeakReference(it) }
    app = application
    Log.enabled = config.debugLogging
    when (Consent.get(application)) {
      Consent.DENIED -> { Log.debug("not recording: the user opted out"); return }
      Consent.UNKNOWN -> if (config.requireConsent) {
        Log.debug("waiting for optIn() before recording")
        waiting = application to config
        return
      }
      else -> Unit
    }
    if (!passesSampling(config.samplingRate)) return
    recorder = SessionRecorder(application, config, privacy).also { it.start(currentActivity ?: lastActivity?.get()) }
  }

  /** Stops recording and flushes what has been captured so far. */
  @JvmStatic
  fun stop() {
    recorder?.stop()
    recorder = null
  }

  /**
   * The user agreed to be recorded. Remembered across launches; starts the
   * recording [start] was holding back.
   */
  @JvmStatic
  fun optIn(context: android.content.Context) {
    Consent.set(context, Consent.GRANTED)
    waiting?.let { (application, config) ->
      waiting = null
      start(application, config)
    }
  }

  /**
   * The user does not want to be recorded. Remembered across launches: stops
   * the current recording, drops what has not been sent yet, and deletes the
   * anonymous id and everything else the SDK stored on the device.
   */
  @JvmStatic
  fun optOut(context: android.content.Context) {
    Consent.set(context, Consent.DENIED)
    waiting = null
    recorder?.discard()
    recorder = null
    Storage.wipe(context)
    SessionRecorder.forgetAnonymousId(context)
  }

  /** True after [optOut] until the next [optIn]. */
  @JvmStatic
  fun isOptedOut(context: android.content.Context): Boolean = Consent.get(context) == Consent.DENIED

  /**
   * A line in the replay's Console panel, at the moment it happened. `"error"`
   * lines also land in the Error Inbox, so this is the way to report an error
   * the app caught and handled. Levels: debug, info, warn, error.
   */
  @JvmStatic
  @JvmOverloads
  fun log(message: String, level: String = "info") {
    recorder?.log(message, level)
  }

  /**
   * A frame rendered and already masked by an engine that draws its own pixels
   * ([FrameSource.EXTERNAL], used by the Flutter plugin). Raw RGBA, 8 bits per
   * channel, [width]×[height] density-independent pixels.
   */
  @JvmStatic
  fun submitFrame(rgba: ByteArray, width: Int, height: Int) {
    recorder?.submitExternalFrame(rgba, width, height)
  }

  /**
   * Attaches the application's own user, the way `identify` does on the web —
   * the anonymous id is kept, so earlier sessions stitch to the same person.
   */
  @JvmStatic
  @JvmOverloads
  fun identify(userId: String, traits: Map<String, Any>? = null) {
    recorder?.identify(userId, traits)
  }

  /** Emits a named event onto the session timeline (funnel steps, milestones). */
  @JvmStatic
  @JvmOverloads
  fun track(name: String, properties: Map<String, Any> = emptyMap()) {
    recorder?.track(name, properties)
  }

  /**
   * Names the current screen yourself. Screens are detected from activities;
   * this is for when that name means nothing to a human — a single-activity app
   * with Compose or Fragment navigation, for instance.
   */
  @JvmStatic
  fun setScreen(name: String) {
    recorder?.setScreen(name)
  }

  /**
   * Never capture this view's pixels. Typed input is masked by default; use
   * this for images, charts, signatures — anything private that isn't an input.
   */
  @JvmStatic
  fun mask(view: View) = privacy.mask(view)

  @JvmStatic
  fun unmask(view: View) = privacy.unmask(view)

  /**
   * For `@replayops/react-native`: the resource ids React Native keeps a view's
   * `testID` and `nativeID` under. They name what was touched, and let a
   * `ReplayOpsMask` be covered from its very first frame. [text] is the view
   * React Native draws `Text` in when that is no `TextView`, for `maskAllText`.
   */
  @JvmStatic
  @JvmOverloads
  fun useReactNativeTags(testId: Int, nativeId: Int, text: Class<*>? = null) {
    privacy.testIdTag = testId
    privacy.nativeIdTag = nativeId
    privacy.reactText = text
  }

  /**
   * Messages the operator writes to the user during Live, on the main thread.
   * Set it to show them in your own UI (and reply with [sendLiveChat]); left
   * null, the SDK shows its own chat panel unless [ReplayOpsConfig.liveChat] is off.
   */
  @JvmStatic
  var onLiveChat: ((String) -> Unit)? = null

  /** Sends the user's reply to the operator watching this session. */
  @JvmStatic
  fun sendLiveChat(text: String) {
    recorder?.sendLiveChat(text)
  }

  internal fun deliverLiveChat(text: String, activity: android.app.Activity?) {
    onLiveChat?.let { return it(text) }
    if (recorder?.liveChatEnabled != true || activity == null || activity.isFinishing) return
    LiveChatPanel.show(activity, text) { reply -> sendLiveChat(reply) }
  }

  /**
   * Stops recording touches until [resumeTouchTracking]: for PIN pads, OTP
   * keypads and other screens where where a finger lands gives away what was
   * typed. While paused no touch reaches the session (no position, no kind, no
   * target), so it is missing from the replay, the heatmap, rage-tap detection
   * and Live. Frames are still captured and still masked; mask the keypad
   * itself too, so a key's pressed state can't show in a frame.
   *
   * Not tied to a recording: pausing before [start] holds for the recording
   * that starts later, and it stays paused across [stop]/[start].
   */
  @JvmStatic
  fun pauseTouchTracking() { TouchPause.paused = true }

  /** Records touches again after [pauseTouchTracking]. */
  @JvmStatic
  fun resumeTouchTracking() { TouchPause.paused = false }

  /** True between [pauseTouchTracking] and [resumeTouchTracking]. */
  @JvmStatic
  val isTouchTrackingPaused: Boolean get() = TouchPause.paused

  /**
   * Records a request the SDK could not see for itself — for apps that don't
   * use OkHttp, or for calls made by a library that bypasses the interceptor.
   * Pass status 0 when the call never got a response.
   */
  @JvmStatic
  @JvmOverloads
  fun recordRequest(
    method: String,
    url: String,
    status: Int,
    durationMs: Long,
    error: String? = null,
  ) = NetworkCapture.record(method, url, status, durationMs, error)

  /**
   * A performance figure measured by an engine that draws its own frames (the
   * Flutter plugin reports SLOW_FRAMES and FROZEN_FRAMES from Flutter's own
   * frame timings). Shown in the replay's vitals panel.
   */
  @JvmStatic
  fun recordVital(metric: String, value: Double) {
    recorder?.recordVital(metric, value)
  }

  /**
   * An error the app caught and handled, reported with its stack to the Error
   * Inbox (among the logged errors) and the replay's Console panel. Nothing
   * else changes: the app keeps running as it decided to.
   */
  @JvmStatic
  @JvmOverloads
  fun captureError(throwable: Throwable, message: String? = null) {
    recorder?.captureError(throwable, message)
  }

  /**
   * For a runtime on top of Android's (.NET): the unhandled error that is about
   * to end the process, in its own words. Written to disk at once and sent on
   * the next launch; the Java exception that may follow is the same crash and
   * is not reported again. An app reports its errors with [captureError].
   */
  @JvmStatic
  fun noteFatalError(message: String, stack: String) {
    recorder?.noteFatalError(message, stack)
  }

  /**
   * A heartbeat from a thread the SDK cannot watch itself, such as Flutter's
   * Dart UI isolate or React Native's JS thread: call it from that thread
   * every 250 ms while the app is in the foreground. A gap past
   * `appHangThresholdMs` is reported as a hang of [thread] (Error Inbox, type
   * CRASH). The Flutter and React Native packages do this for you.
   */
  @JvmStatic
  fun heartbeat(thread: String) {
    recorder?.heartbeat(thread)
  }

  /**
   * A text field gained focus in UI the SDK cannot see (Flutter). Only that it
   * did is recorded, never the content; it lets the dashboard spot forms left
   * unfinished. Native fields are seen without this.
   */
  @JvmStatic
  @JvmOverloads
  fun recordFieldFocus(target: String? = null) {
    recorder?.recordMarker(InteractionKind.KEYBOARD_INPUT, target)
  }

  /** The user went back in UI the SDK cannot see (Flutter's navigator). */
  @JvmStatic
  fun recordBack() {
    recorder?.recordBack(BackGate.By.LEAVING)
  }

  /** The thread stops beating on purpose (the app went to the background). */
  @JvmStatic
  fun pauseHeartbeat(thread: String) {
    recorder?.pauseHeartbeat(thread)
  }

  /** The current session id, for correlating with your own logs. */
  @JvmStatic
  val sessionId: String? get() = recorder?.sessionId

  private fun passesSampling(rate: Double): Boolean = when {
    rate >= 1 -> true
    rate <= 0 -> false
    else -> Math.random() < rate
  }
}

/** The user's recording choice, remembered across launches. */
internal object Consent {
  const val UNKNOWN = "unknown"
  const val GRANTED = "granted"
  const val DENIED = "denied"
  private const val KEY = "consent"

  fun get(context: android.content.Context): String =
    context.getSharedPreferences("ai.replayops", android.content.Context.MODE_PRIVATE).getString(KEY, UNKNOWN) ?: UNKNOWN

  fun set(context: android.content.Context, value: String) {
    context.getSharedPreferences("ai.replayops", android.content.Context.MODE_PRIVATE).edit().putString(KEY, value).apply()
  }
}
