package ai.replayops.sdk

import java.io.BufferedInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.net.URI
import java.security.SecureRandom
import java.util.Base64
import javax.net.ssl.SSLSocketFactory

/**
 * A minimal WebSocket client, enough to talk to ReplayOps' own collector.
 *
 * Android ships no WebSocket client (`java.net.http` isn't available), so the
 * choice is between adding a networking library to every host app or writing
 * the part we need. The transport already avoids OkHttp for that reason — a
 * version conflict with the app's own networking is a real cost to a customer —
 * and this is bounded: both ends are ours, only text frames are used, and the
 * client side of the protocol is a handshake plus masked framing.
 *
 * Not a general-purpose implementation: no extensions, no continuation frames
 * on send (our messages are small JSON), and a received close ends the socket.
 */
internal class WebSocketConnection(
  private val uri: URI,
  private val onText: (String) -> Unit,
) {
  private lateinit var socket: Socket
  private lateinit var input: InputStream
  private lateinit var output: OutputStream
  @Volatile private var open = false

  private val random = SecureRandom()

  fun connect() {
    val secure = uri.scheme == "wss" || uri.scheme == "https"
    val port = if (uri.port != -1) uri.port else if (secure) 443 else 80
    socket = if (secure) {
      SSLSocketFactory.getDefault().createSocket(uri.host, port)
    } else {
      Socket(uri.host, port)
    }
    socket.soTimeout = 0 // the server pushes; a read may idle for a long time
    input = BufferedInputStream(socket.getInputStream())
    output = socket.getOutputStream()

    val key = ByteArray(16).also(random::nextBytes).let { Base64.getEncoder().encodeToString(it) }
    val path = (uri.rawPath ?: "/") + (uri.rawQuery?.let { "?$it" } ?: "")
    val request = buildString {
      append("GET $path HTTP/1.1\r\n")
      append("Host: ${uri.host}\r\n")
      append("Upgrade: websocket\r\n")
      append("Connection: Upgrade\r\n")
      append("Sec-WebSocket-Key: $key\r\n")
      append("Sec-WebSocket-Version: 13\r\n\r\n")
    }
    output.write(request.toByteArray())
    output.flush()

    val status = readHandshake()
    require(status.startsWith("HTTP/1.1 101")) { "handshake refused: $status" }
    open = true
  }

  /** Reads frames until the socket ends, then reports why. */
  fun listen(onClosed: () -> Unit) {
    Thread({
      try {
        while (open) {
          val frame = readFrame() ?: break
          when (frame.opcode) {
            OPCODE_TEXT -> onText(String(frame.payload, Charsets.UTF_8))
            OPCODE_PING -> writeFrame(OPCODE_PONG, frame.payload)
            OPCODE_CLOSE -> break
            else -> Unit // binary and continuations aren't part of our protocol
          }
        }
      } catch (e: Exception) {
        Log.debug("live socket ended: ${e.message}")
      } finally {
        close()
        onClosed()
      }
    }, "replayops-live-rx").apply { isDaemon = true }.start()
  }

  fun sendText(text: String) {
    if (!open) return
    writeFrame(OPCODE_TEXT, text.toByteArray(Charsets.UTF_8))
  }

  fun close() {
    if (!open) return
    open = false
    runCatching { writeFrame(OPCODE_CLOSE, ByteArray(0)) }
    runCatching { socket.close() }
  }

  // ── framing ──

  private class Frame(val opcode: Int, val payload: ByteArray)

  private fun readHandshake(): String {
    val header = StringBuilder()
    var last = 0
    while (true) {
      val b = input.read()
      if (b == -1) break
      header.append(b.toChar())
      if (last == '\r'.code && b == '\n'.code && header.endsWith("\r\n\r\n")) break
      last = b
    }
    return header.toString().lineSequence().firstOrNull() ?: ""
  }

  private fun readFrame(): Frame? {
    val first = input.read()
    if (first == -1) return null
    val opcode = first and 0x0F

    val second = input.read()
    if (second == -1) return null
    val masked = (second and 0x80) != 0
    var length = (second and 0x7F).toLong()
    if (length == 126L) {
      length = ((input.read() shl 8) or input.read()).toLong()
    } else if (length == 127L) {
      length = 0
      repeat(8) { length = (length shl 8) or input.read().toLong() }
    }

    // A server never masks, but honour the bit rather than corrupting the body.
    val mask = if (masked) ByteArray(4).also { readFully(it) } else null
    val payload = ByteArray(length.toInt()).also { readFully(it) }
    if (mask != null) for (i in payload.indices) payload[i] = (payload[i].toInt() xor mask[i % 4].toInt()).toByte()
    return Frame(opcode, payload)
  }

  private fun readFully(buffer: ByteArray) {
    var read = 0
    while (read < buffer.size) {
      val n = input.read(buffer, read, buffer.size - read)
      if (n == -1) throw IllegalStateException("socket closed mid-frame")
      read += n
    }
  }

  /** Client frames must be masked — servers reject unmasked ones. */
  @Synchronized
  private fun writeFrame(opcode: Int, payload: ByteArray) {
    val out = output
    out.write(0x80 or opcode) // FIN + opcode
    val mask = ByteArray(4).also(random::nextBytes)
    when {
      payload.size < 126 -> out.write(0x80 or payload.size)
      payload.size <= 0xFFFF -> {
        out.write(0x80 or 126)
        out.write((payload.size shr 8) and 0xFF)
        out.write(payload.size and 0xFF)
      }
      else -> {
        out.write(0x80 or 127)
        for (shift in 56 downTo 0 step 8) out.write(((payload.size.toLong() shr shift) and 0xFF).toInt())
      }
    }
    out.write(mask)
    val masked = ByteArray(payload.size) { i -> (payload[i].toInt() xor mask[i % 4].toInt()).toByte() }
    out.write(masked)
    out.flush()
  }

  private companion object {
    const val OPCODE_TEXT = 0x1
    const val OPCODE_CLOSE = 0x8
    const val OPCODE_PING = 0x9
    const val OPCODE_PONG = 0xA
  }
}
