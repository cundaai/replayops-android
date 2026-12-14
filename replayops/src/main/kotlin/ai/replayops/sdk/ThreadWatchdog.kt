package ai.replayops.sdk

/**
 * Notices when a thread the SDK cannot watch itself stops running: the UI
 * isolate of Flutter, the JavaScript thread of React Native. Both run app code
 * on a thread of their own, so the main-thread [HangDetector] cannot see a
 * long synchronous loop there, although the app is just as frozen for the
 * user.
 *
 * That thread sends a heartbeat every [BEAT_MS] while the app is in the
 * foreground ([ReplayOps.heartbeat]). A beat arriving after a gap longer than
 * the threshold means the thread was blocked for that long, and is reported
 * with its length when the thread recovers, the same as a main-thread hang.
 *
 * A gap is only a hang if the process itself kept running: a small thread
 * ticks every 100 ms, and a tick far longer than asked (the app was frozen in
 * the background or stopped in a debugger) starts the count over.
 */
internal class ThreadWatchdog(
  thresholdMs: Long,
  private val clock: () -> Long = System::nanoTime,
  private val onHang: (durationMs: Long) -> Unit,
) {
  private val thresholdMs = maxOf(250L, thresholdMs)
  private val lock = Any()
  private var armed = false
  private var lastBeatNs = 0L
  @Volatile private var running = false

  fun start() {
    running = true
    Thread({ loop() }, "replayops-thread-watchdog").apply { isDaemon = true; priority = Thread.MIN_PRIORITY }.start()
  }

  fun beat() {
    val now = clock()
    var hangMs = 0L
    synchronized(lock) {
      if (armed) {
        val gapMs = (now - lastBeatNs) / 1_000_000
        if (gapMs - BEAT_MS >= thresholdMs) hangMs = gapMs - BEAT_MS
      }
      armed = true
      lastBeatNs = now
    }
    if (hangMs > 0) onHang(hangMs)
  }

  /** The app left the foreground, or the thread stopped beating on purpose. */
  fun pause() {
    synchronized(lock) { armed = false }
  }

  fun stop() {
    running = false
    pause()
  }

  /** The process was frozen: the gap so far is not the thread's doing. */
  internal fun processResumed() {
    synchronized(lock) { lastBeatNs = clock() }
  }

  private fun loop() {
    var last = clock()
    while (running) {
      Thread.sleep(TICK_MS)
      val now = clock()
      if ((now - last) / 1_000_000 > TICK_MS * 10) processResumed()
      last = now
    }
  }

  companion object {
    /** How often the watched thread is expected to beat. */
    const val BEAT_MS = 250L
    const val TICK_MS = 100L
  }
}

/**
 * Turns the reports of all hang watchdogs into one report per freeze. Since
 * Flutter 3.29 Dart runs on the platform's main thread by default, so a busy
 * Dart loop also blocks the main thread and both watchdogs see the same
 * freeze. Each report waits [windowMs]; reports whose spans overlap by at
 * least half are merged: the name of the more specific thread (the Dart UI
 * isolate, the JS thread) with the main thread's stack, the longest duration.
 */
internal class HangArbiter(
  private val windowMs: Long = 600,
  private val schedule: (delayMs: Long, block: () -> Unit) -> Unit = { delay, block ->
    Thread({ runCatching { Thread.sleep(delay) }; block() }, "replayops-hang-report").apply { isDaemon = true }.start()
  },
  private val emit: (thread: String, durationMs: Long, stack: String) -> Unit,
) {
  private class Report(val thread: String, val start: Long, val end: Long, val stack: String)
  private val waiting = mutableListOf<Report>()

  fun submit(thread: String, endMs: Long, durationMs: Long, stack: String) {
    val report = Report(thread, endMs - durationMs, endMs, stack)
    val first = synchronized(waiting) {
      val joined = waiting.any { overlaps(it, report) }
      waiting.add(report)
      !joined
    }
    if (first) schedule(windowMs) { settle(report) }
  }

  private fun settle(anchor: Report) {
    val group = synchronized(waiting) {
      val g = waiting.filter { it === anchor || overlaps(it, anchor) }
      waiting.removeAll(g)
      g
    }
    if (group.isEmpty()) return
    val named = group.firstOrNull { it.thread != MAIN_THREAD } ?: group.first()
    val stack = group.firstOrNull { it.stack.isNotEmpty() }?.stack ?: ""
    emit(named.thread, group.maxOf { it.end - it.start }, stack)
  }

  private fun overlaps(a: Report, b: Report): Boolean {
    val overlap = minOf(a.end, b.end) - maxOf(a.start, b.start)
    return overlap > 0 && overlap * 2 >= minOf(a.end - a.start, b.end - b.start)
  }

  companion object {
    const val MAIN_THREAD = "main thread"
  }
}
