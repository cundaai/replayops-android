package ai.replayops.sdk

/**
 * Reads the native-crash record Android keeps for an app (API 31+), handed out
 * by `ApplicationExitInfo.getTraceInputStream()` as a protobuf `Tombstone`
 * (AOSP `system/core/debuggerd/proto/tombstone.proto`).
 *
 * This is how a crash inside C/C++ code (the app's own .so, or a library such
 * as a game engine or a video codec) reaches ReplayOps without the SDK shipping
 * a native signal handler and an NDK build: the system already wrote down the
 * signal and the crashing thread's stack. Only the few fields worth showing are
 * decoded, by a minimal protobuf reader, so no protobuf runtime is pulled into
 * the host app. Field numbers follow the AOSP definition.
 */
internal data class Tombstone(
  val signal: String,
  val code: String,
  val faultAddress: Long?,
  val abortMessage: String?,
  val threadName: String?,
  val frames: List<Frame>,
) {
  data class Frame(
    val relPc: Long,
    val functionName: String?,
    val functionOffset: Long,
    val fileName: String?,
    val buildId: String?,
  )

  /** "SIGSEGV (SEGV_MAPERR) at 0x0", or the abort message for an abort. */
  val message: String
    get() {
      val head = if (code.isNotEmpty()) "$signal ($code)" else signal
      val tail = when {
        !abortMessage.isNullOrBlank() -> ": ${abortMessage.lineSequence().first().take(300)}"
        faultAddress != null -> " at 0x${java.lang.Long.toHexString(faultAddress)}"
        else -> ""
      }
      return "Native crash: $head$tail"
    }

  /** The crashing thread in the layout of a logcat tombstone. */
  val stack: String
    get() = frames.mapIndexed { i, f ->
      buildString {
        append("#%02d pc %016x  %s".format(i, f.relPc, f.fileName ?: "<unknown>"))
        if (!f.functionName.isNullOrEmpty()) append(" (${f.functionName}+${f.functionOffset})")
        if (!f.buildId.isNullOrEmpty()) append(" (BuildId: ${f.buildId})")
      }
    }.joinToString("\n")

  companion object {
    fun parse(bytes: ByteArray): Tombstone? = runCatching {
      var crashingTid = -1L
      var signal = "SIGNAL"
      var code = ""
      var fault: Long? = null
      var abort: String? = null
      val threads = mutableMapOf<Long, Pair<String?, List<Frame>>>()

      Proto(bytes).forEachField { f ->
        when (f.number) {
          6 -> crashingTid = f.varint
          10 -> {
            var hasFault = false
            var faultValue = 0L
            Proto(f.bytes!!).forEachField { s ->
              when (s.number) {
                2 -> signal = s.string()
                4 -> code = s.string()
                8 -> hasFault = s.varint != 0L
                9 -> faultValue = s.varint
              }
            }
            if (hasFault) fault = faultValue
          }
          14 -> abort = f.string()
          16 -> {
            var key = -1L
            var thread: Pair<String?, List<Frame>>? = null
            Proto(f.bytes!!).forEachField { e ->
              when (e.number) {
                1 -> key = e.varint
                2 -> thread = parseThread(e.bytes!!)
              }
            }
            thread?.let { threads[key] = it }
          }
        }
      }
      val (name, frames) = threads[crashingTid] ?: threads.values.firstOrNull() ?: (null to emptyList())
      Tombstone(signal, code, fault, abort, name, frames)
    }.getOrNull()

    private fun parseThread(bytes: ByteArray): Pair<String?, List<Frame>> {
      var name: String? = null
      val frames = mutableListOf<Frame>()
      Proto(bytes).forEachField { t ->
        when (t.number) {
          2 -> name = t.string()
          4 -> {
            var relPc = 0L
            var fn: String? = null
            var off = 0L
            var file: String? = null
            var build: String? = null
            Proto(t.bytes!!).forEachField { fr ->
              when (fr.number) {
                1 -> relPc = fr.varint
                4 -> fn = fr.string()
                5 -> off = fr.varint
                6 -> file = fr.string()
                8 -> build = fr.string()
              }
            }
            if (frames.size < 64) frames.add(Frame(relPc, fn, off, file, build))
          }
        }
      }
      return name to frames
    }
  }
}

/** Just enough protobuf: varints and length-delimited fields; the rest skipped. */
internal class Proto(private val buf: ByteArray) {
  class Field(val number: Int, val varint: Long, val bytes: ByteArray?) {
    fun string(): String = bytes?.toString(Charsets.UTF_8) ?: ""
  }

  private var pos = 0

  fun forEachField(visit: (Field) -> Unit) {
    while (pos < buf.size) {
      val key = varint()
      val number = (key ushr 3).toInt()
      when ((key and 7).toInt()) {
        0 -> visit(Field(number, varint(), null))
        1 -> skip(8)
        2 -> {
          val len = varint().toInt()
          require(len >= 0 && pos + len <= buf.size) { "truncated" }
          visit(Field(number, 0, buf.copyOfRange(pos, pos + len)))
          pos += len
        }
        5 -> skip(4)
        else -> throw IllegalArgumentException("unsupported wire type")
      }
    }
  }

  private fun skip(n: Int) {
    require(pos + n <= buf.size) { "truncated" }
    pos += n
  }

  private fun varint(): Long {
    var shift = 0
    var result = 0L
    while (true) {
      require(pos < buf.size && shift < 64) { "bad varint" }
      val b = buf[pos++].toInt() and 0xff
      result = result or ((b and 0x7f).toLong() shl shift)
      if (b and 0x80 == 0) return result
      shift += 7
    }
  }
}

/**
 * The main thread's stack out of an ANR trace (`ApplicationExitInfo` for
 * REASON_ANR): the system dumps every thread when it declares the app not
 * responding; the main thread's section says what it was stuck on.
 */
internal object AnrTrace {
  private const val NATIVE_LINES = 6

  /**
   * At most [maxLines] lines, the app's own first in line for the room there is:
   * the system's native frames come first in a trace and can fill it alone.
   */
  fun mainThreadStack(trace: String, maxLines: Int = 40): String {
    val lines = trace.lines()
    val start = lines.indexOfFirst { it.startsWith("\"main\"") }
    if (start < 0) return ""
    val stack = lines.drop(start + 1)
      .takeWhile { it.isNotBlank() }
      .map { it.trim() }
      .filter { it.startsWith("at ") || it.startsWith("native:") || it.startsWith("- ") }
    val java = stack.count { !it.startsWith("native:") }
    // The top few native frames say what it was waiting in.
    var native = maxOf(maxLines - java, minOf(NATIVE_LINES, maxLines))
    return stack.filter { !it.startsWith("native:") || native-- > 0 }.take(maxLines).joinToString("\n")
  }

  /** "Blocked", "Native", "Sleeping": the main thread's state when dumped. */
  fun mainThreadState(trace: String): String? {
    val line = trace.lineSequence().firstOrNull { it.startsWith("\"main\"") } ?: return null
    return line.substringAfterLast(' ').takeIf { it.isNotBlank() }
  }
}
