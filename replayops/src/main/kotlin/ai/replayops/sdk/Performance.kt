package ai.replayops.sdk

import android.app.ActivityManager
import android.os.Build
import android.os.Debug
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.view.Choreographer

/**
 * Frame pacing rules, kept apart from Choreographer so they can be tested.
 *
 * A frame is *slow* when it took noticeably longer than the display's own frame
 * duration and *frozen* past 700 ms: the thresholds of Android vitals, which
 * Sentry and Firebase report as well.
 */
internal class FrameStats {
  var total = 0; private set
  var slow = 0; private set
  var frozen = 0; private set
  private var window = 0

  fun record(deltaMs: Double, expectedMs: Double) {
    if (deltaMs <= 0 || deltaMs >= IGNORE_MS) return
    total++
    window++
    if (deltaMs >= FROZEN_MS) frozen++ else if (expectedMs > 0 && deltaMs > expectedMs * 1.5) slow++
  }

  fun takeWindow(): Int = window.also { window = 0 }

  /** Share of slow or frozen frames, in percent, one decimal. */
  val slowPercent: Double
    get() = if (total == 0) 0.0 else Math.round((slow + frozen) * 1000.0 / total) / 10.0

  companion object {
    const val FROZEN_MS = 700.0
    /** A gap this long is the app being away, not a frame. */
    const val IGNORE_MS = 5_000.0

    /** Launch time in ms, or null when it can't be trusted. */
    fun launchDurationMs(processStartUptime: Long?, firstDrawUptime: Long, foregroundLaunch: Boolean): Long? {
      if (processStartUptime == null || !foregroundLaunch) return null
      val ms = firstDrawUptime - processStartUptime
      return ms.takeIf { it in 1 until 30_000 }
    }
  }
}

/**
 * Samples how smooth and how heavy the app is, as the same Performance and
 * vitals events the browser SDK sends, so the replay's performance panel shows
 * a mobile session the way it shows a web one: fps and memory every 2 s;
 * slow-frame share, frozen-frame count and launch time as they change.
 */
internal class PerformanceMonitor(
  private val onSample: (fps: Int?, memoryMB: Double) -> Unit,
  private val onVital: (metric: String, value: Double) -> Unit,
  /**
   * False when another engine draws the frames (Flutter): Choreographer on this
   * thread says nothing about them, and the engine reports its own.
   */
  private val measureFrames: Boolean = true,
) : Choreographer.FrameCallback {
  private val main = Handler(Looper.getMainLooper())
  private val stats = FrameStats()
  private var lastFrameNanos = 0L
  private var active = false
  private var windowStart = SystemClock.uptimeMillis()
  private val reported = mutableMapOf<String, Double>()
  private var launchReported = false
  var refreshRate = 60f

  /** Whether this process was started to show an activity, not for a broadcast or a job. */
  private val foregroundLaunch: Boolean = runCatching {
    val info = ActivityManager.RunningAppProcessInfo()
    ActivityManager.getMyMemoryState(info)
    info.importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
  }.getOrDefault(false)

  private val sampler = object : Runnable {
    override fun run() {
      sample()
      main.postDelayed(this, 2_000)
    }
  }

  fun start() {
    setActive(true)
    main.postDelayed(sampler, 2_000)
  }

  fun stop() {
    setActive(false)
    main.removeCallbacks(sampler)
  }

  /** Choreographer callbacks wake the CPU every frame: only while in front. */
  fun setActive(value: Boolean) {
    if (value == active) return
    active = value
    lastFrameNanos = 0
    windowStart = SystemClock.uptimeMillis()
    stats.takeWindow()
    if (!measureFrames) return
    if (value) Choreographer.getInstance().postFrameCallback(this)
    else { Choreographer.getInstance().removeFrameCallback(this); reportVitals() }
  }

  /** The first activity has drawn: a cold launch is over. */
  fun firstFrameDrawn() {
    if (launchReported) return
    launchReported = true
    val start = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) Process.getStartUptimeMillis() else null
    FrameStats.launchDurationMs(start, SystemClock.uptimeMillis(), foregroundLaunch)?.let {
      emitVital("APP_START", it.toDouble())
    }
  }

  override fun doFrame(frameTimeNanos: Long) {
    if (!active) return
    if (lastFrameNanos > 0) {
      stats.record((frameTimeNanos - lastFrameNanos) / 1_000_000.0, 1000.0 / refreshRate.coerceAtLeast(1f))
    }
    lastFrameNanos = frameTimeNanos
    Choreographer.getInstance().postFrameCallback(this)
  }

  private fun sample() {
    if (!active) return
    val now = SystemClock.uptimeMillis()
    val elapsed = (now - windowStart) / 1000.0
    windowStart = now
    val frames = stats.takeWindow()
    if (elapsed < 0.5) return
    val rt = Runtime.getRuntime()
    val heap = rt.totalMemory() - rt.freeMemory() + Debug.getNativeHeapAllocatedSize()
    val memoryMB = Math.round(heap / 104_857.6) / 10.0
    if (!measureFrames) { onSample(null, memoryMB); return }
    onSample(Math.round(frames / elapsed).toInt(), memoryMB)
    reportVitals()
  }

  private fun reportVitals() {
    if (stats.total == 0) return
    emitVital("SLOW_FRAMES", stats.slowPercent)
    emitVital("FROZEN_FRAMES", stats.frozen.toDouble())
  }

  private fun emitVital(metric: String, value: Double) {
    if (reported[metric] == value) return
    reported[metric] = value
    onVital(metric, value)
  }
}
