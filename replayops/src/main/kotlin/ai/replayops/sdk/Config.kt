package ai.replayops.sdk

/**
 * How the SDK behaves in a host app. Only the first three are required; the
 * defaults are chosen so an app that sets nothing else still gets a recording
 * that is cheap on battery and safe on privacy.
 */
data class ReplayOpsConfig @JvmOverloads constructor(
  val projectId: String,
  /** Public ingest key — embedded in the app, scoped to one project. */
  val apiKey: String,
  /** Collector base URL, e.g. `https://replayops.ai`. */
  val endpoint: String,

  /** Fraction of app launches actually recorded (0…1). */
  var samplingRate: Double = 1.0,
  var environment: String = "production",
  /** Ties a session to an uploaded mapping file for readable stack traces. */
  var releaseVersion: String? = null,

  /** Floor between frames; capture is change-driven on top of this. */
  var minFrameIntervalMs: Long = 400,
  /**
   * How often a screen that doesn't change is sent again while an operator is
   * watching live. A recording carries an unchanged screen once.
   */
  var maxFrameIntervalMs: Long = 5_000,
  /**
   * Frame resolution as a fraction of the screen's **density-independent
   * pixels**, matching the iOS SDK's points. 1.0 is one pixel per dp — the
   * resolution the player draws at, so the image needs no resampling. Lower it
   * to trade legibility for bytes.
   */
  var frameScale: Float = 1.0f,
  var frameQuality: Int = 60,
  /**
   * Longest edge, in pixels, a frame may reach. Guards large screens: a tablet
   * has several times a phone's area and frame cost scales with it. Applied on
   * top of [frameScale], never above it.
   */
  var maxFrameDimension: Int = 1_200,

  /** Upload when either threshold is hit — whichever comes first. */
  var maxBatchEvents: Int = 12,
  var flushIntervalMs: Long = 10_000,

  /**
   * Mask what the user types — every EditText. On by default, matching the web
   * SDK's `maskInputs`: typed values are the ones that are almost always
   * personal. Password fields are masked regardless of this.
   */
  var maskInputs: Boolean = true,
  /**
   * Mask *every* TextView too. Off by default: a replay where all text is a
   * black rectangle can't be read. Turn it on for apps that display sensitive
   * data everywhere, or mark specific views with `ReplayOps.mask(view)`.
   */
  var maskAllText: Boolean = false,

  /**
   * Record HTTP traffic (method, URL, status, duration — never bodies or
   * headers). Android has no global hook, so this only takes effect where the
   * app adds [ReplayOpsInterceptor] to its OkHttp client or calls
   * [ReplayOps.recordRequest] itself.
   */
  var recordNetwork: Boolean = true,

  /**
   * Mask every WebView as a whole. A WebView's text fields are DOM elements the
   * View walk can't see. On by default; turn it off only when the page itself
   * runs the ReplayOps browser SDK (or shows nothing personal).
   */
  var maskWebViews: Boolean = true,

  /**
   * Record crashes, so a session that ends in one says so: uncaught JVM
   * exceptions, and on Android 11+ native (NDK) crashes and ANRs the system
   * recorded. Reported on the next launch, under the session that crashed.
   */
  var recordCrashes: Boolean = true,

  /**
   * Report the main thread being unresponsive for longer than
   * [appHangThresholdMs], with where it was stuck.
   */
  var recordHangs: Boolean = true,
  var appHangThresholdMs: Long = 2_000,

  /** Frames per second, memory, slow and frozen frames, launch time. */
  var recordPerformance: Boolean = true,

  /**
   * Don't record anything until `ReplayOps.optIn()` has been called (and
   * remembered). For apps that ask for consent first (KVKK/GDPR).
   */
  var requireConsent: Boolean = false,

  /**
   * Where frames come from. [FrameSource.WINDOW] captures the app's own window
   * (Views, Compose, React Native). [FrameSource.EXTERNAL] is for engines that
   * draw their own pixels (Flutter): the engine's plugin renders and masks the
   * frame and hands it over with `ReplayOps.submitFrame`.
   */
  var frameSource: FrameSource = FrameSource.WINDOW,

  /**
   * Put the session on the operator's Live screen and allow co-watching.
   * Frames go over the wire only while someone is actually watching.
   */
  var live: Boolean = true,

  /**
   * Show a chat panel when the operator writes to the user during Live, so
   * support can talk to them while watching. Set [ReplayOps.onLiveChat] to show
   * the messages in your own UI instead.
   */
  var liveChat: Boolean = true,

  /** Logs what is captured and what the collector answers. Integration only. */
  var debugLogging: Boolean = false,
)

enum class FrameSource { WINDOW, EXTERNAL }
