package ai.replayops.sdk

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

/**
 * A native crash only reaches ReplayOps through the tombstone Android keeps.
 * The bytes here are built field by field after AOSP's tombstone.proto, so the
 * test also documents which fields are read.
 */
class TombstoneTest {
  private class Msg {
    val out = ByteArrayOutputStream()
    private fun varint(v: Long) { var x = v; while (true) { if (x and 0x7fL.inv() == 0L) { out.write(x.toInt()); return }; out.write(((x and 0x7f) or 0x80).toInt()); x = x ushr 7 } }
    fun int(field: Int, v: Long) = apply { varint((field shl 3).toLong()); varint(v) }
    fun bytes(field: Int, b: ByteArray) = apply { varint(((field shl 3) or 2).toLong()); varint(b.size.toLong()); out.write(b) }
    fun str(field: Int, s: String) = bytes(field, s.toByteArray())
    fun msg(field: Int, m: Msg) = bytes(field, m.out.toByteArray())
    fun fixed64(field: Int) = apply { varint(((field shl 3) or 1).toLong()); repeat(8) { out.write(0) } }
    fun build(): ByteArray = out.toByteArray()
  }

  private fun frame(relPc: Long, fn: String?, off: Long, file: String) =
    Msg().int(1, relPc).int(2, relPc + 0x7000000000).apply { fn?.let { str(4, it) } }.int(5, off).str(6, file).str(8, "abc123")

  private fun tombstone(abort: String? = null): ByteArray {
    val crashing = Msg().int(1, 4242).str(2, "RenderThread")
      .msg(4, frame(0x4f2a4, "Java_com_app_Native_crash", 36, "/data/app/com.app/lib/arm64/libapp.so"))
      .msg(4, frame(0x1234, null, 0, "/apex/com.android.runtime/lib64/bionic/libc.so"))
    val other = Msg().int(1, 1).str(2, "main").msg(4, frame(0x10, "nativePollOnce", 8, "libandroid_runtime.so"))
    val signal = Msg().int(1, 11).str(2, "SIGSEGV").int(3, 1).str(4, "SEGV_MAPERR").int(8, 1).int(9, 0x10)
    return Msg()
      .str(2, "google/sdk_gphone64_arm64/emu64a:14")
      .int(5, 4242).int(6, 4242)
      .fixed64(30) // an unknown fixed64 field must be skipped, not choke the reader
      .msg(10, signal)
      .apply { abort?.let { str(14, it) } }
      .msg(16, Msg().int(1, 1).msg(2, other))
      .msg(16, Msg().int(1, 4242).msg(2, crashing))
      .build()
  }

  @Test fun readsTheSignalAndTheCrashingThread() {
    val t = Tombstone.parse(tombstone())!!
    assertEquals("SIGSEGV", t.signal)
    assertEquals("SEGV_MAPERR", t.code)
    assertEquals(0x10L, t.faultAddress)
    assertEquals("RenderThread", t.threadName)
    assertEquals(2, t.frames.size)
    assertEquals("Native crash: SIGSEGV (SEGV_MAPERR) at 0x10", t.message)
  }

  @Test fun printsFramesTheWayLogcatDoes() {
    val lines = Tombstone.parse(tombstone())!!.stack.lines()
    assertEquals(
      "#00 pc 000000000004f2a4  /data/app/com.app/lib/arm64/libapp.so (Java_com_app_Native_crash+36) (BuildId: abc123)",
      lines[0],
    )
    assertTrue(lines[1].startsWith("#01 pc 0000000000001234  /apex/com.android.runtime/lib64/bionic/libc.so"))
  }

  @Test fun anAbortSaysWhy() {
    val t = Tombstone.parse(tombstone(abort = "Check failed: buffer != nullptr\nmore detail"))!!
    assertEquals("Native crash: SIGSEGV (SEGV_MAPERR): Check failed: buffer != nullptr", t.message)
  }

  @Test fun garbageIsNotACrash() {
    assertNull(Tombstone.parse(byteArrayOf(0x0a, 0x7f)))
    assertNotNull(Tombstone.parse(ByteArray(0)))
  }
}
