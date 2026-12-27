package ai.replayops.sdk

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import android.os.Process
import org.json.JSONObject
import java.io.File

/**
 * A crash to be filed under the session it ended: what happened, when, and the
 * recording context (session id, batch number, screen) at that moment.
 */
internal data class CrashRecord(
  val kind: String,
  val message: String,
  val stack: String,
  val timeMs: Long,
  val context: JSONObject?,
)

/**
 * Everything the SDK learns about how the previous launch ended.
 *
 * - **JVM crashes**: the uncaught-exception handler writes the crash to disk
 *   before handing over to the app's previous handler.
 * - **Native crashes and ANRs** (API 30+): Android itself records why each
 *   process died (`ApplicationExitInfo`), including the tombstone of a native
 *   crash (API 31+) and the thread dump of an ANR. Reading those on the next
 *   launch needs no NDK build and no native signal handler, which is the
 *   approach Sentry's Android SDK takes for ANRs on these versions.
 *
 * Each launch also writes a small context file named after its process id, so
 * a record found later can be matched to the session that was running.
 */
internal class CrashStore(private val context: Context) {
  private val dir = Storage.directory(context)
  private val crashFile = File(dir, "crash.json")
  private val prefs = context.getSharedPreferences("ai.replayops", Context.MODE_PRIVATE)

  /** Updated whenever the recording context changes. */
  @Volatile private var current: JSONObject? = null

  fun setContext(json: JSONObject) {
    val stamped = JSONObject(json.toString()).put("pid", Process.myPid())
    current = stamped
    runCatching {
      File(dir, "context-${Process.myPid()}.json").writeText(stamped.toString())
      // Keep the last few launches; an exit is read on the very next one.
      dir.listFiles { f -> f.name.startsWith("context-") }
        ?.sortedByDescending { it.lastModified() }
        ?.drop(5)
        ?.forEach { it.delete() }
    }
  }

  /** A runtime above Java already wrote this crash down; the Java exception it ends in only repeats it. */
  @Volatile private var noted = false

  /** Called from the uncaught-exception handler: synchronous, no allocation-heavy work. */
  fun writeJvmCrash(throwable: Throwable) {
    if (noted) return
    write("${throwable::class.java.name}: ${throwable.message ?: ""}".trim().trimEnd(':'), stackOf(throwable))
  }

  fun noteFatalError(message: String, stack: String) {
    noted = true
    write(message, stack)
  }

  private fun write(message: String, stack: String) {
    runCatching {
      val record = JSONObject()
        .put("kind", "crash")
        .put("message", message)
        .put("stack", stack)
        .put("time", System.currentTimeMillis())
      current?.let { record.put("context", it) }
      crashFile.writeText(record.toString())
    }
  }

  /** The previous launches' crashes, removed from disk as they are read. */
  fun takePending(): List<CrashRecord> {
    val out = mutableListOf<CrashRecord>()
    if (crashFile.exists()) {
      runCatching {
        val json = JSONObject(crashFile.readText())
        out.add(
          CrashRecord(
            json.optString("kind", "crash"), json.optString("message"), json.optString("stack"),
            json.optLong("time", System.currentTimeMillis()), json.optJSONObject("context"),
          )
        )
      }
      crashFile.delete()
    }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) out.addAll(exitRecords())
    return out
  }

  private fun exitRecords(): List<CrashRecord> {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return emptyList()
    val am = context.getSystemService(ActivityManager::class.java) ?: return emptyList()
    val seenUntil = prefs.getLong(KEY_EXITS_SEEN, -1L)
    val exits = runCatching { am.getHistoricalProcessExitReasons(null, 0, 16) }.getOrNull().orEmpty()
    val newest = exits.maxOfOrNull { it.timestamp } ?: System.currentTimeMillis()
    prefs.edit().putLong(KEY_EXITS_SEEN, maxOf(newest, seenUntil)).apply()
    // First run with this SDK: exits from before it was installed are not ours to report.
    if (seenUntil < 0) return emptyList()

    return exits.filter { it.timestamp > seenUntil }.mapNotNull { exit ->
      val ctx = contextFor(exit.pid)
      when (exit.reason) {
        ApplicationExitInfo.REASON_ANR -> {
          val trace = runCatching { exit.traceInputStream?.bufferedReader()?.use { it.readText() } }.getOrNull().orEmpty()
          val state = AnrTrace.mainThreadState(trace)?.let { " (main thread $it)" } ?: ""
          CrashRecord(
            "anr", "ANR: Application Not Responding$state",
            AnrTrace.mainThreadStack(trace).ifEmpty { exit.description.orEmpty() }, exit.timestamp, ctx,
          )
        }
        ApplicationExitInfo.REASON_CRASH_NATIVE -> {
          val tombstone = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching { exit.traceInputStream?.use { it.readBytes() } }.getOrNull()?.let(Tombstone::parse)
          } else null
          CrashRecord(
            "native_crash",
            tombstone?.message ?: "Native crash: ${exit.description ?: "signal ${exit.status}"}",
            tombstone?.stack.orEmpty(), exit.timestamp, ctx,
          )
        }
        ApplicationExitInfo.REASON_LOW_MEMORY -> {
          // In the background this is ordinary housekeeping; with the app on
          // screen it is a crash the user saw.
          if (exit.importance > ActivityManager.RunningAppProcessInfo.IMPORTANCE_VISIBLE) return@mapNotNull null
          val mb = if (exit.pss > 0) " (memory in use: ${exit.pss / 1024} MB)" else ""
          CrashRecord(
            "oom", "Out of memory: Android ended the app while it was on screen$mb",
            exit.description.orEmpty(), exit.timestamp, ctx,
          )
        }
        else -> null
      }
    }
  }

  private fun contextFor(pid: Int): JSONObject? = runCatching {
    File(dir, "context-$pid.json").takeIf { it.exists() }?.let { JSONObject(it.readText()) }
  }.getOrNull()

  companion object {
    private const val KEY_EXITS_SEEN = "exitsSeenUntil"

    fun stackOf(throwable: Throwable): String {
      val lines = mutableListOf<String>()
      var t: Throwable? = throwable
      var depth = 0
      while (t != null && depth < 4) {
        if (depth > 0) lines.add("Caused by: ${t::class.java.name}: ${t.message ?: ""}")
        t.stackTrace.take(30).forEach { lines.add("\tat $it") }
        t = t.cause?.takeIf { it !== t }
        depth++
      }
      return lines.joinToString("\n")
    }
  }
}

/**
 * Turns an uncaught JVM crash into a record on disk before the process dies.
 * The handler does the minimum — write, flush what it can, then hand over to
 * whoever was installed before us. Replacing that handler instead of chaining
 * to it would silently break the app's own crash reporting.
 */
internal object CrashCapture {
  private var previous: Thread.UncaughtExceptionHandler? = null
  var onCrash: ((Throwable) -> Unit)? = null

  fun install() {
    previous = Thread.getDefaultUncaughtExceptionHandler()
    Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
      runCatching { onCrash?.invoke(throwable) }
      previous?.uncaughtException(thread, throwable)
    }
  }

  fun uninstall() {
    Thread.setDefaultUncaughtExceptionHandler(previous)
    onCrash = null
  }
}
