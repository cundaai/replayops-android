package ai.replayops.sdk

import android.os.Handler
import android.os.Looper
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Notices when the main thread stops answering, before (or without) Android
 * declaring an ANR: a watchdog thread posts to the main looper and counts how
 * long the answer takes. Past the threshold it reads the main thread's stack
 * once (the JVM gives that to any thread), and reports the hang with its
 * length when the main thread recovers.
 *
 * A fatal ANR, where the system kills the app, is read separately on the next
 * launch from `ApplicationExitInfo` (see [CrashStore]).
 */
internal class HangDetector(
  thresholdMs: Long,
  private val onHang: (durationMs: Long, stack: String) -> Unit,
) {
  private val thresholdMs = maxOf(250L, thresholdMs)
  private val main = Handler(Looper.getMainLooper())
  private val running = AtomicBoolean(false)
  @Volatile private var paused = false

  fun start() {
    if (!running.compareAndSet(false, true)) return
    Thread({ loop() }, "replayops-hang-watchdog").apply { isDaemon = true; priority = Thread.MIN_PRIORITY }.start()
  }

  fun stop() {
    running.set(false)
  }

  /** A backgrounded app's main thread is not a hang anyone saw. */
  fun setPaused(value: Boolean) {
    paused = value
  }

  private fun loop() {
    while (running.get()) {
      val answered = AtomicBoolean(false)
      main.post { answered.set(true) }
      // Measured by the clock, not by counting ticks: under load a 100 ms
      // sleep takes longer, and counting would under-report the hang.
      var blockedMs = 0L
      var stack: String? = null
      var last = System.nanoTime()
      while (running.get() && !answered.get()) {
        Thread.sleep(TICK_MS)
        val now = System.nanoTime()
        val sleptMs = (now - last) / 1_000_000
        last = now
        // A tick far longer than asked: the process was frozen (cached app,
        // debugger). Not a hang.
        if (sleptMs > TICK_MS * 10 || paused) { blockedMs = 0; stack = null; continue }
        blockedMs += sleptMs
        if (stack == null && blockedMs >= thresholdMs) stack = mainStack()
      }
      val s = stack
      if (s != null && blockedMs >= thresholdMs && !paused) onHang(blockedMs, s)
      Thread.sleep(TICK_MS)
    }
  }

  private fun mainStack(): String =
    Looper.getMainLooper().thread.stackTrace.take(40).joinToString("\n") { "\tat $it" }

  companion object {
    const val TICK_MS = 100L
  }
}
