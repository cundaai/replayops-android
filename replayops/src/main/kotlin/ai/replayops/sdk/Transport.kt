package ai.replayops.sdk

import org.json.JSONObject
import java.io.File
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.util.Collections
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * Buffers events and ships them to the collector.
 *
 * Uses HttpURLConnection rather than a client library on purpose: an SDK that
 * drags OkHttp into every host app invites version conflicts with the app's own
 * networking, and this does not need more than a POST.
 *
 * A failed upload is kept on disk, not dropped — mobile networks disappear
 * mid-session far more often than desktop ones, and a lost batch is an
 * unwatchable gap.
 */
internal class Transport(
  private val config: ReplayOpsConfig,
  private val outbox: Outbox?,
  private val journal: Journal? = null,
) {
  /** Keeps the journal's appends and cuts in the same order as the queue's. */
  private val cutLock = Any()
  private val pending = ConcurrentLinkedQueue<ReplayEvent>()
  /** Used only when there is no writable storage. */
  private val memoryRetry = ConcurrentLinkedQueue<String>()
  private val inFlight: MutableSet<String> = Collections.synchronizedSet(mutableSetOf())
  private val worker: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
    Thread(r, "replayops-transport").apply { isDaemon = true }
  }
  @Volatile var seq = 0
    private set

  private val maxMemoryRetry = 20
  private val troubles = UploadTroubles()

  var makeBatch: ((List<ReplayEvent>, Int) -> EventBatch)? = null
  /** Called on the transport thread after each batch is cut, with the next seq. */
  var onSeq: ((Int) -> Unit)? = null

  fun start() {
    worker.scheduleWithFixedDelay(
      { runCatching { flushNow() } },
      config.flushIntervalMs, config.flushIntervalMs, TimeUnit.MILLISECONDS,
    )
    // Whatever an earlier launch could not send goes first.
    flush()
  }

  fun stop() {
    flush()
    // After the last cut, so the journal is emptied before its thread ends.
    runCatching { worker.execute { journal?.close() } }
    worker.shutdown()
  }

  /** Drops everything not yet sent (opt-out). */
  fun discard() {
    journal?.discard()
    pending.clear()
    memoryRetry.clear()
    worker.shutdownNow()
  }

  /** Rough size of what is pending: frames are almost all of it. */
  private val pendingBytes = java.util.concurrent.atomic.AtomicLong(0)

  fun enqueue(event: ReplayEvent) {
    synchronized(cutLock) {
      pending.add(event)
      journal?.append(event.toJson().toString())
    }
    val bytes = pendingBytes.addAndGet(event.data.optString("image").length.toLong() + 200)
    // A batch of a dozen detailed frames can pass several hundred KB: cut it
    // early, so one upload stays small on a mobile network and well inside the
    // collector's queue limit.
    if (pending.size >= config.maxBatchEvents || bytes >= MAX_BATCH_BYTES) flush()
  }

  /**
   * A batch built elsewhere (a crash from the previous launch). Stored before
   * it is sent, so it survives this launch crashing too.
   */
  fun enqueueBatch(body: JSONObject) {
    worker.execute {
      runCatching {
        if (outbox?.save(body.toString()) == null) memoryRetry.add(body.toString())
        flushNow()
      }
    }
  }

  fun flush() {
    runCatching { worker.execute { runCatching { flushNow() } } }
  }

  /** Synchronous, for the crash handler: the process is about to end. */
  fun flushBlocking(timeoutMs: Long) {
    runCatching { worker.submit { runCatching { flushNow() } }.get(timeoutMs, TimeUnit.MILLISECONDS) }
  }

  private fun flushNow() {
    if (pending.isNotEmpty()) {
      val events = mutableListOf<ReplayEvent>()
      val batchSeq: Int
      synchronized(cutLock) {
        while (true) events.add(pending.poll() ?: break)
        batchSeq = seq++
        journal?.cut(nextSeq = seq)
      }
      pendingBytes.set(0)
      makeBatch?.let {
        val body = it(events, batchSeq).toJson().toString()
        onSeq?.invoke(seq)
        post(body, null)
      }
      // Sent, stored in the outbox, or rejected for good: no longer needed.
      journal?.release(batchSeq)
    }
    while (true) post(memoryRetry.poll() ?: break, null)
    for (file in outbox?.due(config.flushIntervalMs).orEmpty()) {
      if (!inFlight.add(file.name)) continue
      val body = runCatching { file.readText() }.getOrNull()
      if (body == null) { outbox?.remove(file); inFlight.remove(file.name); continue }
      post(body, file)
      inFlight.remove(file.name)
    }
  }

  private fun post(payload: String, file: File?) {
    var status = 0
    var failed = false
    val connection = runCatching {
      URL("${config.endpoint.trimEnd('/')}/v1/collect").openConnection() as HttpURLConnection
    }.getOrElse { return troubles.report(UploadTrouble.of(config.endpoint, 0, it)) }
    try {
      connection.requestMethod = "POST"
      connection.doOutput = true
      connection.connectTimeout = 15_000
      connection.readTimeout = 15_000
      connection.setRequestProperty("content-type", "application/json")
      connection.setRequestProperty("x-api-key", config.apiKey)
      OutputStreamWriter(connection.outputStream).use { it.write(payload) }
      status = connection.responseCode
      Log.debug("upload status=$status bytes=${payload.length}${if (file != null) " (stored)" else ""}")
      if (status >= 400) {
        val answer = connection.errorStream?.bufferedReader()?.readText()?.take(300)
        Log.debug("collector said: $answer")
        troubles.report(UploadTrouble.of(config.endpoint, status, null, answer))
      }
    } catch (e: Exception) {
      failed = true
      Log.debug("upload failed: ${e.message}")
      troubles.report(UploadTrouble.of(config.endpoint, 0, e))
    } finally {
      connection.disconnect()
    }
    // 4xx means the collector rejected the batch itself (bad key, over quota,
    // malformed) — retrying can only repeat it. Anything else is transient.
    val retriable = isRetriable(status, failed)
    if (file != null) {
      if (retriable) outbox?.failed(file) else outbox?.remove(file)
      return
    }
    if (!retriable) return
    if (outbox?.save(payload) != null) return
    memoryRetry.add(payload)
    while (memoryRetry.size > maxMemoryRetry) memoryRetry.poll()
  }

  companion object {
    const val MAX_BATCH_BYTES = 200_000L

    fun isRetriable(status: Int, failed: Boolean): Boolean =
      failed || status == 0 || status >= 500 || status == 429
  }
}

/** Why an upload failed, in words an integrator can act on. */
internal class UploadTrouble(val kind: Kind, val message: String) {
  enum class Kind { CLEARTEXT, ENDPOINT, REJECTED, NETWORK }

  companion object {
    fun of(endpoint: String, status: Int, error: Throwable?, answer: String? = null): UploadTrouble {
      val reason = error?.message ?: error?.javaClass?.simpleName ?: ""
      return when {
        reason.contains("cleartext", ignoreCase = true) -> UploadTrouble(
          Kind.CLEARTEXT,
          "Android blocks plain HTTP, so nothing reaches $endpoint. Use an https:// endpoint, or allow cleartext " +
            "for this host in res/xml/network_security_config.xml (android:networkSecurityConfig in the manifest).",
        )
        error is java.net.MalformedURLException || error is ClassCastException || error is IllegalArgumentException ->
          UploadTrouble(Kind.ENDPOINT, "the endpoint \"$endpoint\" is not an http(s) address: $reason")
        status >= 400 -> UploadTrouble(
          Kind.REJECTED, "$endpoint answered $status" + (answer?.takeIf { it.isNotBlank() }?.let { ": $it" } ?: ""),
        )
        else -> UploadTrouble(Kind.NETWORK, "could not reach $endpoint ($reason); the recording is kept and sent later.")
      }
    }
  }
}

/** Says each kind of trouble once per launch, whatever `debugLogging` is set to. */
internal class UploadTroubles(private val say: (String) -> Unit = Log::warn) {
  private val said = Collections.synchronizedSet(mutableSetOf<UploadTrouble.Kind>())

  fun report(trouble: UploadTrouble) {
    if (said.add(trouble.kind)) say("upload failed: ${trouble.message}")
  }
}

/**
 * Opt-in diagnostics. Silent by default: an SDK that chatters in a customer's
 * logcat is a bug, but "nothing shows up in my dashboard" can't be answered
 * without this. The one exception is the first failed upload ([warn]).
 */
internal object Log {
  var enabled = false
  fun warn(message: String) {
    runCatching { android.util.Log.w("ReplayOps", message) }
  }
  fun debug(message: String) {
    if (enabled) runCatching { android.util.Log.d("ReplayOps", message) }
  }
}
