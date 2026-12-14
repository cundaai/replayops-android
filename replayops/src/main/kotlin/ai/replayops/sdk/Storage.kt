package ai.replayops.sdk

import java.io.File
import java.util.UUID

/**
 * Batches waiting to be sent, one file each, oldest first. A batch lands here
 * when an upload fails, so a session recorded on the underground still arrives
 * once the phone is back online, even if the app was closed in between.
 */
internal class Outbox(
  val directory: File,
  private val maxFiles: Int = 30,
  private val maxAgeMs: Long = 3 * 24 * 3_600_000L,
  private val clock: () -> Long = System::currentTimeMillis,
) {
  /** Failed attempts per file in this process, for backing off. */
  private val attempts = mutableMapOf<String, Pair<Int, Long>>()

  init {
    directory.mkdirs()
  }

  /**
   * Files due for another attempt, oldest first. A batch the collector keeps
   * failing (too large for its queue, a bad gateway) is retried with growing
   * pauses (one flush interval, doubling, at most ten minutes) instead of on
   * every flush, and a batch older than three days is let go: the session it
   * belongs to has long been closed.
   */
  @Synchronized
  fun due(baseDelayMs: Long): List<File> {
    val now = clock()
    return list().filter { f ->
      val created = f.name.substringBefore('-').toLongOrNull() ?: now
      if (now - created > maxAgeMs) { remove(f); return@filter false }
      val (n, last) = attempts[f.name] ?: return@filter true
      now - last >= minOf(baseDelayMs shl minOf(n - 1, 10), 600_000L)
    }
  }

  @Synchronized
  fun failed(file: File) {
    val n = (attempts[file.name]?.first ?: 0) + 1
    attempts[file.name] = n to clock()
  }

  fun save(body: String): File? = runCatching {
    // Time-prefixed names sort in arrival order.
    val file = File(directory, "%013d-%s.json".format(System.currentTimeMillis(), UUID.randomUUID()))
    val tmp = File(directory, file.name + ".tmp")
    tmp.writeText(body)
    if (!tmp.renameTo(file)) { tmp.delete(); return null }
    trim()
    file
  }.getOrNull()

  fun list(): List<File> =
    (directory.listFiles { f -> f.name.endsWith(".json") } ?: emptyArray()).sortedBy { it.name }

  @Synchronized
  fun remove(file: File) {
    attempts.remove(file.name)
    file.delete()
  }

  /** Bounded so a long offline stretch can't fill the disk; oldest go first. */
  private fun trim() {
    val files = list()
    if (files.size > maxFiles) files.take(files.size - maxFiles).forEach(::remove)
  }
}

/** Where the SDK keeps what must survive the process. */
internal object Storage {
  /** `noBackupFilesDir`: recordings are not user data to restore on a new phone. */
  fun directory(context: android.content.Context): File =
    File(context.noBackupFilesDir, "ai.replayops").also { it.mkdirs() }

  /** Deletes everything the SDK stored on the device (opt-out). */
  fun wipe(context: android.content.Context) {
    directory(context).deleteRecursively()
  }
}

/**
 * The events of each batch, mirrored to disk until the batch is safe.
 *
 * Events wait in memory for the next upload (a few seconds, or until the batch
 * is full). A native crash, the system killing the app, or the user swiping it
 * away ends the process with no chance to send them, and those are exactly the
 * seconds worth watching. So every event is also appended to a segment file
 * for its batch, and the segment is deleted only once that batch has been
 * delivered or handed to the [Outbox]. A segment left by a launch that is no
 * longer running is sent on the next one, under the session and batch number
 * it belongs to (the collector ignores a batch number it already has). Sentry's
 * Android session replay keeps its frames on disk for the same reason.
 *
 * Segment `journal-<pid>-<id>-<seq>.jsonl`: the first line is the recording
 * context (session, batch number, user, screen), each further line one event.
 * All file work happens on one thread of its own, in call order, so a frame
 * never touches the disk on the UI thread.
 */
internal class Journal(private val directory: File, pid: Int) {
  private val prefix = "journal-$pid-${UUID.randomUUID().toString().take(8)}-"
  private val writer = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
    Thread(r, "replayops-journal").apply { isDaemon = true }
  }
  /** Context without the batch number; set by the recorder whenever it changes. */
  @Volatile var context: org.json.JSONObject = org.json.JSONObject()
  // Writer thread only.
  private var seq = 0
  private var bytes = 0L

  fun segment(seq: Int) = File(directory, "$prefix$seq.jsonl")

  /** Queues one event line for the batch being filled. */
  fun append(line: String) = queue {
    if (bytes > MAX_BYTES) return@queue
    java.io.FileOutputStream(segment(seq), true).use { out ->
      if (bytes == 0L) {
        val header = org.json.JSONObject(context.toString()).put("seq", seq).toString()
        out.write((header + "\n").toByteArray())
        bytes += header.length + 1
      }
      out.write((line + "\n").toByteArray())
    }
    bytes += line.length + 1
  }

  /** Queues the switch to a new segment: what follows goes out as [nextSeq]. */
  fun cut(nextSeq: Int) = queue {
    seq = nextSeq
    bytes = 0
  }

  /** Queues deleting batch [seq]'s segment: it was delivered or is in the outbox. */
  fun release(seq: Int) = queue { segment(seq).delete() }

  /** Waits until queued work is done (tests, and the crash handler). */
  fun awaitIdle(timeoutMs: Long) {
    runCatching { writer.submit {}.get(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS) }
  }

  /** Lets queued work finish, then ends the thread. */
  fun close() = runCatching { writer.shutdown() }

  /** Drops queued work and this recording's segments (opt-out). */
  fun discard() {
    runCatching { writer.shutdownNow() }
    directory.listFiles { f -> f.name.startsWith(prefix) }?.forEach { it.delete() }
  }

  private fun queue(work: () -> Unit) {
    runCatching { writer.execute { runCatching(work) } }
  }

  /** A batch left behind: its context (with `seq`) and its events. */
  class Orphan(val context: org.json.JSONObject, val events: List<org.json.JSONObject>)

  companion object {
    /** Far above one batch (cut at 200 KB); a guard against a stalled transport. */
    const val MAX_BYTES = 4_000_000L

    /**
     * Segments of launches that are no longer running, removed from disk as
     * they are read. [isAlive] guards against a second process of the same
     * app that is still recording. A torn last line (the process died mid
     * write) is skipped.
     */
    fun takeOrphans(directory: File, ownPid: Int, isAlive: (Int) -> Boolean): List<Orphan> {
      val files = directory.listFiles { f -> f.name.startsWith("journal-") && f.name.endsWith(".jsonl") }
        ?: return emptyList()
      // Oldest first; segments written in the same millisecond by batch number.
      val seqOf = { f: File -> f.name.removeSuffix(".jsonl").substringAfterLast('-').toIntOrNull() ?: 0 }
      return files.sortedWith(compareBy<File>({ it.lastModified() }, { seqOf(it) })).mapNotNull { f ->
        val pid = f.name.removePrefix("journal-").substringBefore('-').toIntOrNull()
        if (pid != null && (pid == ownPid || isAlive(pid))) return@mapNotNull null
        val lines = runCatching {
          f.takeIf { it.length() <= MAX_BYTES * 2 }?.readLines()
        }.getOrNull().orEmpty()
        f.delete()
        val parsed = lines.mapNotNull { line -> runCatching { org.json.JSONObject(line) }.getOrNull() }
        val context = parsed.firstOrNull()?.takeIf { it.has("sessionId") } ?: return@mapNotNull null
        val events = parsed.drop(1).filter { it.has("type") && it.has("timestamp") }
        if (events.isEmpty()) null else Orphan(context, events)
      }
    }
  }
}
