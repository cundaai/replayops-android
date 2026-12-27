package ai.replayops.sdk

import android.app.Application
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import java.util.Locale
import java.util.TimeZone
import java.util.UUID

/** Owns one recording: what to capture, when, and how it reaches the collector. */
internal class SessionRecorder(
  private val application: Application,
  private val config: ReplayOpsConfig,
  private val privacy: PrivacyRegistry,
) {
  val sessionId: String = UUID.randomUUID().toString()

  private val capturer = FrameCapturer(config, privacy)
  private val crashStore = CrashStore(application)
  private val journal = runCatching { Journal(Storage.directory(application), android.os.Process.myPid()) }.getOrNull()
  private val transport = Transport(
    config,
    runCatching { Outbox(java.io.File(Storage.directory(application), "outbox")) }.getOrNull(),
    journal,
  )
  private val handler = Handler(Looper.getMainLooper())
  private val anonymousId: String

  private var userId: String? = null
  private var traits: Map<String, Any>? = null
  private var entryScreen = "Launch"
  private var currentScreen = "Launch"
  private var lastFrameAt = 0L
  private var tracker: AppTracker? = null
  private var frameLoop: Runnable? = null
  private var liveChannel: LiveChannel? = null
  private var hangDetector: HangDetector? = null
  /** Watchdogs for threads that beat on their own (Dart UI isolate, JS thread), by name. */
  private val watchdogs = java.util.concurrent.ConcurrentHashMap<String, ThreadWatchdog>()
  private val hangs = HangArbiter { thread, durationMs, stack -> reportHang(thread, durationMs, stack) }
  private var performance: PerformanceMonitor? = null
  @Volatile private var seq = 0

  init {
    // Anonymous id persists across launches so a returning user stitches to one
    // person, exactly like the web SDK's localStorage id.
    val prefs = application.getSharedPreferences("ai.replayops", Context.MODE_PRIVATE)
    anonymousId = prefs.getString(KEY_ANONYMOUS_ID, null) ?: run {
      val fresh = "anon_" + UUID.randomUUID().toString().take(20)
      prefs.edit().putString(KEY_ANONYMOUS_ID, fresh).apply()
      fresh
    }
  }

  /**
   * Gets ready, and begins the session when there is something to see. Android
   * starts an app's process for a broadcast, a push or a job as well, and
   * `Application.onCreate` runs then too: each of those was a session of zero
   * seconds.
   */
  fun start(currentActivity: android.app.Activity? = null) {
    transport.makeBatch = { events, seq -> batch(events, seq) }
    transport.onSeq = { next -> seq = next; updateCrashContext() }
    // Read before this launch writes its own: how the previous one ended.
    if (config.recordCrashes) crashStore.takePending().forEach(::sendCrashReport)
    recoverJournals()
    updateCrashContext()
    capturer.policy.fetch(config)
    transport.start()

    val t = AppTracker(
      onScreen = { name -> showScreen(name) },
      onTouch = { kind, x, y, toX, toY, target -> recordTouch(kind, x, y, toX, toY, target) },
      onFieldFocus = { target -> recordMarker(InteractionKind.KEYBOARD_INPUT, target) },
      onBack = { by -> recordBack(by) },
      names = if (config.frameSource == FrameSource.WINDOW) TouchNames(privacy, config.maskAllText) else null,
      onWindow = { root -> if (config.frameSource == FrameSource.WINDOW) capturer.watch(root) },
      onFirstActivity = { begin() },
      onForeground = {
        hangDetector?.setPaused(false)
        performance?.setActive(true)
        capturer.invalidate()
        captureFrame(force = true)
      },
      onBackground = {
        // Backgrounding can be the last thing that happens to the app: take a
        // final frame and push everything now, not on the next tick.
        hangDetector?.setPaused(true)
        watchdogs.values.forEach { it.pause() }
        performance?.setActive(false)
        captureFrame(force = true)
        transport.flush()
      },
      onFirstDraw = { activity ->
        performance?.refreshRate = refreshRateOf(activity)
        performance?.firstFrameDrawn()
      },
    )
    application.registerActivityLifecycleCallbacks(t)
    tracker = t
    // From the start: an app that crashes before its first screen says so.
    if (config.recordCrashes) startCrashCapture()
    if (config.recordNetwork) startNetworkCapture()

    val shown = currentActivity?.takeIf { !it.isFinishing }
    shown?.let(t::adopt)
    if (shown != null || AppWindows.anyOpen()) begin()
  }

  /** Events from before the first activity (`track` in `Application.onCreate`); null once begun. */
  private var early: ArrayDeque<ReplayEvent>? = ArrayDeque()

  private fun emit(event: ReplayEvent) {
    synchronized(this) {
      early?.let {
        it.addLast(event)
        while (it.size > MAX_EARLY) it.removeFirst()
        return
      }
    }
    transport.enqueue(event)
  }

  private fun begin() {
    synchronized(this) {
      val waited = early ?: return
      early = null
      // A process that lay in the background for an hour started no session then.
      val since = System.currentTimeMillis() - EARLY_MS
      waited.filter { it.timestamp >= since }.forEach(transport::enqueue)
    }
    application.registerComponentCallbacks(memoryWatch)
    if (config.recordHangs) startHangDetection()
    if (config.recordPerformance) startPerformance()
    if (config.live) startLive()

    // While a name is awaited it comes with that, a moment later.
    if (tracker?.awaitingName != true) emitMeta()
    if (config.frameSource == FrameSource.WINDOW) scheduleFrames()
  }

  fun stop() {
    teardown()
    captureFrame(force = true)
    transport.stop()
  }

  /** Stops without sending what is still buffered (the user opted out). */
  fun discard() {
    teardown()
    transport.discard()
  }

  private fun teardown() {
    liveChannel?.stop()
    liveChannel = null
    NetworkCapture.onRequest = null
    CrashCapture.uninstall()
    hangDetector?.stop()
    hangDetector = null
    watchdogs.values.forEach { it.stop() }
    watchdogs.clear()
    performance?.stop()
    performance = null
    frameLoop?.let(handler::removeCallbacks)
    frameLoop = null
    tracker?.let { it.stop(); application.unregisterActivityLifecycleCallbacks(it) }
    tracker = null
    // Views are followed on the main thread only; stop may come from another.
    handler.post { capturer.release() }
    runCatching { application.unregisterComponentCallbacks(memoryWatch) }
  }

  fun identify(userId: String, traits: Map<String, Any>?) {
    this.userId = userId
    this.traits = traits
    updateCrashContext()
  }

  /**
   * The system saying memory is nearly gone while the app runs: a line in the
   * Console panel, so a crash or a kill that follows has its reason in view.
   */
  private val memoryWatch = object : android.content.ComponentCallbacks2 {
    override fun onTrimMemory(level: Int) {
      @Suppress("DEPRECATION")
      if (level == android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL) {
        val rt = Runtime.getRuntime()
        val usedMb = (rt.totalMemory() - rt.freeMemory()) / (1024 * 1024)
        log("Memory critically low (Java heap in use: $usedMb MB)", "warn")
      }
    }
    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {}
    @Deprecated("Deprecated in Java")
    override fun onLowMemory() {
      log("Memory critically low (onLowMemory)", "warn")
    }
  }

  /** An error the app caught itself: filed with its stack, without ending anything. */
  fun captureError(throwable: Throwable, message: String?) {
    val head = "${throwable::class.java.name}: ${throwable.message ?: ""}".trim().trimEnd(':')
    plugin(
      PluginName.ERROR,
      JSONObject()
        .put("kind", "handled")
        .put("message", (message?.let { "$it ($head)" } ?: head).take(1000))
        .put("stack", CrashStore.stackOf(throwable)),
    )
  }

  fun recordVital(metric: String, value: Double) {
    plugin(PluginName.WEB_VITALS, JSONObject().put("metric", metric).put("value", value))
  }

  fun log(message: String, level: String) {
    plugin(PluginName.CONSOLE, JSONObject().put("level", level).put("args", org.json.JSONArray().put(message)))
  }

  fun track(name: String, properties: Map<String, Any>) {
    emit(
      ReplayEvent(
        EventType.CUSTOM,
        System.currentTimeMillis(),
        JSONObject().put("tag", name).put("payload", JSONObject(properties)),
      )
    )
  }

  /** The app names its screen: the name stays with the activity in front. */
  fun setScreen(name: String) {
    tracker?.named(name)
    showScreen(name)
  }

  private fun showScreen(name: String) {
    if (name == currentScreen) return
    currentScreen = name
    updateCrashContext()
    emit(
      ReplayEvent(
        EventType.NATIVE_INTERACTION,
        System.currentTimeMillis(),
        JSONObject().put("kind", InteractionKind.SCREEN_CHANGE.wire).put("screen", name),
      )
    )
    // The journey is built from Meta events, the same as web navigations.
    emitMeta()
    liveChannel?.navigated(name)
    capturer.invalidate()
    captureFrame(force = true)
  }

  /**
   * Announces the visitor on the Live screen and streams to a watching
   * operator. Recording doesn't depend on it: if the socket never connects, the
   * session still uploads normally.
   */
  private fun startLive() {
    val channel = LiveChannel(
      config = config,
      sessionId = sessionId,
      identity = {
        JSONObject().put("anonymousId", anonymousId).apply {
          userId?.let { put("userId", it) }
          (traits?.get("email") as? String)?.let { put("email", it) }
        }
      },
      meta = {
        val pkg = application.packageManager.getPackageInfo(application.packageName, 0)
        JSONObject()
          .put("browser", application.applicationInfo.loadLabel(application.packageManager).toString())
          .put("os", "Android ${Build.VERSION.RELEASE}")
          .put("deviceType", if (application.resources.configuration.smallestScreenWidthDp >= 600) "tablet" else "mobile")
          .put("platform", "android")
          .also { it.put("browserVersion", pkg.versionName ?: "0") }
      },
      currentScreen = { currentScreen },
    )
    channel.onWatchStart = {
      // Send something immediately — an operator who just clicked "watch"
      // shouldn't stare at black until the visitor happens to move.
      capturer.invalidate()
      captureFrame(force = true)
    }
    channel.onChat = { text -> ReplayOps.deliverLiveChat(text, tracker?.current) }
    channel.start()
    liveChannel = channel
  }

  /** The user's reply to the operator during Live. */
  fun sendLiveChat(text: String) {
    liveChannel?.sendChat(text)
  }

  val liveChatEnabled: Boolean get() = config.liveChat

  // ── auxiliary telemetry ──

  /**
   * Network and crashes ride the same Plugin channels the browser SDK uses, so
   * the DevTools panel, Error Inbox and frustration score need no mobile case.
   */
  private fun plugin(name: String, payload: JSONObject, timestamp: Long = System.currentTimeMillis()) {
    emit(
      ReplayEvent(EventType.PLUGIN, timestamp, JSONObject().put("plugin", name).put("payload", payload))
    )
  }

  private fun startNetworkCapture() {
    NetworkCapture.ownEndpoint = config.endpoint
    NetworkCapture.onRequest = { method, url, status, durationMs, error ->
      val payload = JSONObject()
        .put("type", "fetch")
        .put("method", method)
        .put("url", url)
        .put("status", status)
        .put("durationMs", durationMs)
      error?.let { payload.put("error", it) }
      plugin(PluginName.NETWORK, payload)
    }
  }

  /** The unhandled error of a runtime above Java (.NET), before it ends the process. */
  fun noteFatalError(message: String, stack: String) {
    if (!config.recordCrashes) return
    crashStore.noteFatalError(message.take(1000), stack)
    transport.flushBlocking(timeoutMs = 1_500)
  }

  private fun startCrashCapture() {
    CrashCapture.onCrash = { throwable ->
      // The crash itself is written to disk and reported on the next launch;
      // what can still be done now is to push the frames leading up to it.
      crashStore.writeJvmCrash(throwable)
      transport.flushBlocking(timeoutMs = 1_500)
    }
    CrashCapture.install()
    updateCrashContext()
  }

  /** Context for a crash report or a leftover batch: who, where, which batch. */
  private fun updateCrashContext() {
    val ctx = JSONObject()
      .put("sessionId", sessionId)
      .put("seq", seq)
      .put("screen", currentScreen.take(120))
      .put("entry", entryScreen.take(120))
    userId?.let { ctx.put("userId", it.take(200)) }
    config.releaseVersion?.let { ctx.put("release", it) }
    journal?.context = ctx
    if (config.recordCrashes) crashStore.setContext(ctx)
  }

  /**
   * Sends the batches earlier launches recorded but never sent: the seconds
   * before a native crash, the system killing the app, or the user swiping it
   * away. Each goes under its own session and batch number.
   */
  private fun recoverJournals() {
    val alive = runCatching {
      application.getSystemService(android.app.ActivityManager::class.java)
        ?.runningAppProcesses?.map { it.pid }?.toSet()
    }.getOrNull().orEmpty()
    val orphans = runCatching {
      Journal.takeOrphans(Storage.directory(application), android.os.Process.myPid()) { it in alive }
    }.getOrNull().orEmpty()
    for (orphan in orphans) {
      val events = orphan.events.map {
        ReplayEvent(it.optInt("type"), it.optLong("timestamp"), it.optJSONObject("data") ?: JSONObject())
      }
      Log.debug("sending ${events.size} unsent events from an earlier launch")
      transport.enqueueBatch(filedUnder(orphan.context, events, orphan.context.optInt("seq", 0)).toJson())
    }
  }

  /** A batch for the session described by [ctx] (an earlier launch), falling back to this one. */
  private fun filedUnder(ctx: JSONObject?, events: List<ReplayEvent>, seq: Int): EventBatch {
    val screen = ctx?.optString("screen")?.ifEmpty { null } ?: currentScreen
    return batch(events, seq).copy(
      sessionId = ctx?.optString("sessionId")?.ifEmpty { null } ?: sessionId,
      userId = ctx?.optString("userId")?.ifEmpty { null } ?: userId,
      entryScreen = ctx?.optString("entry")?.ifEmpty { null } ?: screen,
      currentScreen = screen,
      releaseVersion = ctx?.optString("release")?.ifEmpty { null } ?: config.releaseVersion,
    )
  }

  /** Files a crash from an earlier launch under the session it ended, at the moment it happened. */
  private fun sendCrashReport(record: CrashRecord) {
    val ctx = record.context
    val event = ReplayEvent(
      EventType.PLUGIN, record.timeMs,
      JSONObject().put("plugin", PluginName.ERROR).put(
        "payload", JSONObject().put("kind", record.kind).put("message", record.message).put("stack", record.stack),
      ),
    )
    val filed = filedUnder(ctx, listOf(event), CRASH_REPORT_SEQ_BASE + (ctx?.optInt("seq", 0) ?: 0))
    Log.debug("sending ${record.kind} from an earlier launch: ${record.message}")
    transport.enqueueBatch(filed.toJson())
  }

  private fun startHangDetection() {
    val detector = HangDetector(config.appHangThresholdMs) { durationMs, stack ->
      hangs.submit(HangArbiter.MAIN_THREAD, System.currentTimeMillis(), durationMs, stack)
    }
    detector.start()
    hangDetector = detector
  }

  fun heartbeat(thread: String) {
    if (!config.recordHangs || tracker == null) return
    val name = thread.take(60)
    val watchdog = watchdogs[name] ?: synchronized(watchdogs) {
      watchdogs[name] ?: ThreadWatchdog(config.appHangThresholdMs) { ms -> hangs.submit(name, System.currentTimeMillis(), ms, "") }
        .also { it.start(); watchdogs[name] = it }
    }
    watchdog.beat()
  }

  fun pauseHeartbeat(thread: String) {
    watchdogs[thread.take(60)]?.pause()
  }

  private fun reportHang(thread: String, durationMs: Long, stack: String) {
    plugin(
      PluginName.ERROR,
      JSONObject()
        .put("kind", "hang")
        .put("message", "App hang: ${thread.take(60)} blocked for %.1f s".format(java.util.Locale.ROOT, durationMs / 1000.0))
        .put("stack", stack)
        .put("durationMs", durationMs),
    )
  }

  private fun startPerformance() {
    val monitor = PerformanceMonitor(
      onSample = { fps, memoryMB ->
        val payload = JSONObject().put("sample", true).put("memoryMB", memoryMB)
        fps?.let { payload.put("fps", it) }
        plugin(PluginName.PERFORMANCE, payload)
      },
      onVital = { metric, value -> recordVital(metric, value) },
      measureFrames = config.frameSource == FrameSource.WINDOW,
    )
    monitor.start()
    performance = monitor
  }

  private fun refreshRateOf(activity: android.app.Activity): Float = runCatching {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) activity.display?.refreshRate ?: 60f
    else @Suppress("DEPRECATION") activity.windowManager.defaultDisplay.refreshRate
  }.getOrDefault(60f)

  // ── capture ──

  private fun scheduleFrames() {
    val loop = object : Runnable {
      override fun run() {
        captureFrame(force = false)
        handler.postDelayed(this, config.minFrameIntervalMs)
      }
    }
    frameLoop = loop
    handler.postDelayed(loop, config.minFrameIntervalMs)
  }

  /**
   * An unchanged screen is sent again only to an operator watching live, whose
   * picture may have been lost on the way; a recording needs it once.
   */
  private fun resendDue(now: Long): Boolean =
    liveChannel?.watching == true && now - lastFrameAt >= config.maxFrameIntervalMs

  private fun captureFrame(force: Boolean) {
    if (config.frameSource != FrameSource.WINDOW) return
    val activity = tracker?.current ?: return
    tracker?.watchWindows()
    val now = System.currentTimeMillis()
    val due = resendDue(now)
    capturer.capture(activity, force || due) { frame ->
      if (frame == null) return@capture
      lastFrameAt = now
      emitFrame(frame)
    }
  }

  /** A frame from an engine that renders and masks its own pixels (Flutter). */
  fun submitExternalFrame(rgba: ByteArray, width: Int, height: Int) {
    if (config.frameSource != FrameSource.EXTERNAL) return
    val now = System.currentTimeMillis()
    val due = resendDue(now)
    val frame = capturer.encodeExternal(rgba, width, height, due) ?: return
    lastFrameAt = now
    emitFrame(frame)
  }

  private fun emitFrame(frame: FrameCapturer.Frame) {
    run {
      Log.debug("frame ${frame.width}x${frame.height} (${frame.dataUri.length / 1024} KB encoded)")
      val event = ReplayEvent(
        EventType.NATIVE_FRAME,
        System.currentTimeMillis(),
        JSONObject()
          .put("image", frame.dataUri)
          .put("width", frame.width)
          .put("height", frame.height)
          .put("screen", currentScreen),
      )
      emit(event)
      liveChannel?.feed(event)
    }
  }

  /**
   * An interaction with no position: a text field gaining focus (only that it
   * did, never what is typed) or going back. Read by the server to spot forms
   * left unfinished.
   */
  fun recordMarker(kind: InteractionKind, target: String?) {
    val data = JSONObject().put("kind", kind.wire)
    target?.let { data.put("target", it.take(120)) }
    emit(ReplayEvent(EventType.NATIVE_INTERACTION, System.currentTimeMillis(), data))
  }

  private val backs = BackGate()

  fun recordBack(by: BackGate.By) {
    if (backs.record(by, android.os.SystemClock.uptimeMillis())) recordMarker(InteractionKind.BACK, null)
  }

  private fun recordTouch(
    kind: InteractionKind, x: Float, y: Float, toX: Float?, toY: Float?, target: String?,
  ) {
    // MotionEvent speaks raw device pixels; the frame is captured smaller. A
    // touch recorded in the wrong space draws its ring somewhere the user never
    // pressed — and rage-click clustering measures distance in that space too.
    val s = frameScale()
    val data = JSONObject()
      .put("kind", kind.wire)
      .put("x", (x * s).toInt())
      .put("y", (y * s).toInt())
    toX?.let { data.put("toX", (it * s).toInt()) }
    toY?.let { data.put("toY", (it * s).toInt()) }
    target?.let { data.put("target", it) }
    val event = ReplayEvent(EventType.NATIVE_INTERACTION, System.currentTimeMillis(), data)
    emit(event)
    liveChannel?.feed(event)
    // Capture right after the touch so the replay shows what it produced.
    handler.postDelayed({ captureFrame(force = false) }, 250)
  }

  /**
   * Meta carries the current screen + viewport, so the player sizes its stage
   * and the journey gets a step — the same event the web recorder emits on
   * navigation.
   */
  /**
   * The factor that maps device pixels into the frame's coordinate space —
   * asked of the live activity when there is one, so a screen the capturer
   * capped is measured the same way here.
   */
  private fun frameScale(): Float {
    if (config.frameSource == FrameSource.EXTERNAL) {
      // External frames arrive in dp and are scaled from there.
      val m = application.resources.displayMetrics
      val toDp = 1f / m.density
      return toDp * FrameScale.effective(
        config.frameScale, (m.widthPixels * toDp).toInt(), (m.heightPixels * toDp).toInt(), 1f, config.maxFrameDimension,
      )
    }
    val activity = tracker?.current
    if (activity != null) return capturer.scaleFor(activity)
    val metrics = application.resources.displayMetrics
    return FrameScale.effective(
      config.frameScale, metrics.widthPixels, metrics.heightPixels,
      metrics.density, config.maxFrameDimension,
    )
  }

  private fun emitMeta() {
    val metrics = application.resources.displayMetrics
    val s = frameScale()
    emit(
      ReplayEvent(
        EventType.META,
        System.currentTimeMillis(),
        JSONObject()
          .put("href", EventBatch.screenUrl(currentScreen))
          // Same space as the frames and the touches, so the player sizes its
          // stage to what it is actually drawing.
          .put("width", (metrics.widthPixels * s).toInt())
          .put("height", (metrics.heightPixels * s).toInt()),
      )
    )
  }

  private fun batch(events: List<ReplayEvent>, seq: Int): EventBatch {
    val metrics = application.resources.displayMetrics
    val pkg = application.packageManager.getPackageInfo(application.packageName, 0)
    val appVersion = pkg.versionName ?: "0"
    val appName = application.applicationInfo.loadLabel(application.packageManager).toString()
    val smallestWidthDp = application.resources.configuration.smallestScreenWidthDp
    return EventBatch(
      projectId = config.projectId,
      sessionId = sessionId,
      seq = seq,
      anonymousId = anonymousId,
      userId = userId,
      userTraits = traits,
      events = events,
      entryScreen = entryScreen,
      currentScreen = currentScreen,
      device = DeviceInfo(
        // "browser" is the schema's name for the client — for a native session
        // that is the host app, which is the useful thing to group by.
        browser = appName,
        browserVersion = appVersion,
        osVersion = Build.VERSION.RELEASE ?: "unknown",
        // The long-standing Android rule: 600dp+ of smallest width is a tablet.
        deviceType = if (smallestWidthDp >= 600) "tablet" else "mobile",
        userAgent = "ReplayOps-Android/${ReplayOps.SDK_VERSION} (${Build.MANUFACTURER} ${Build.MODEL}; " +
          "Android ${Build.VERSION.RELEASE}; $appName/$appVersion)",
      ),
      screenWidth = metrics.widthPixels,
      screenHeight = metrics.heightPixels,
      density = metrics.density.toDouble(),
      language = Locale.getDefault().toLanguageTag(),
      timezone = TimeZone.getDefault().id,
      environment = config.environment,
      releaseVersion = config.releaseVersion,
      sdkVersion = ReplayOps.SDK_VERSION,
    )
  }

  companion object {
    private const val MAX_EARLY = 100
    private const val EARLY_MS = 30_000L
    private const val KEY_ANONYMOUS_ID = "anonymousId"

    /**
     * A crash report is filed under the session that crashed with a batch
     * number far past any it could have reached, so it never replaces a stored
     * chunk of that session.
     */
    const val CRASH_REPORT_SEQ_BASE = 900_000

    fun forgetAnonymousId(context: Context) {
      context.getSharedPreferences("ai.replayops", Context.MODE_PRIVATE).edit().remove(KEY_ANONYMOUS_ID).apply()
    }
  }
}
