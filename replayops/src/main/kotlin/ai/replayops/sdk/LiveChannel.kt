package ai.replayops.sdk

import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import java.net.URI
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * Puts the session on the operator's Live screen and streams it while someone is
 * watching.
 *
 * The wire protocol is the browser SDK's, unchanged — `hello`, `ping` and `evt`
 * over the collector's visitor socket — so a mobile visitor appears in the same
 * list as a web one with no server-side special case.
 *
 * Frames go over the wire **only while an operator is actually watching**:
 * recording already uploads them in batches, and streaming continuously as well
 * would double a visitor's data cost for something nobody is looking at.
 *
 * The WebSocket is hand-rolled on a raw socket rather than pulled from a
 * library, for the same reason the transport uses HttpURLConnection: an SDK
 * that drags OkHttp (or Java-WebSocket) into every host app invites version
 * conflicts with the app's own dependencies.
 */
internal class LiveChannel(
  private val config: ReplayOpsConfig,
  private val sessionId: String,
  private val identity: () -> JSONObject,
  private val meta: () -> JSONObject,
  private val currentScreen: () -> String,
) {
  /** Proves a reconnect comes from this same app instance. */
  private val claim = UUID.randomUUID().toString()

  private val worker: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
    Thread(r, "replayops-live").apply { isDaemon = true }
  }
  private var socket: WebSocketConnection? = null
  private var closed = false
  private var reconnectDelaySec = 3L

  /** True while an operator is co-watching. Everything else stays off the wire. */
  @Volatile
  var watching = false
    private set

  /** Called when watching starts, so a frame can be pushed immediately. */
  var onWatchStart: (() -> Unit)? = null

  /** A chat message from the operator, on the main thread. */
  var onChat: ((String) -> Unit)? = null

  fun start() {
    worker.execute { connect() }
  }

  fun stop() {
    closed = true
    watching = false
    runCatching { socket?.close() }
    socket = null
    worker.shutdownNow()
  }

  /** Forwards a recorded event to the watching operator; a no-op otherwise. */
  fun feed(event: ReplayEvent) {
    if (!watching) return
    send(JSONObject().put("t", "evt").put("e", event.toJson()))
  }

  fun navigated(screen: String) {
    send(JSONObject().put("t", "nav").put("url", EventBatch.screenUrl(screen)))
  }

  // ── connection ──

  private fun connect() {
    if (closed) return
    try {
      val base = config.endpoint.trimEnd('/')
      val uri = URI("$base/ws/live?key=${config.apiKey}")
      val conn = WebSocketConnection(uri) { text -> handle(text) }
      conn.connect()
      socket = conn
      reconnectDelaySec = 3
      Log.debug("live connected, announcing session $sessionId")

      send(
        JSONObject()
          .put("t", "hello")
          .put("sessionId", sessionId)
          .put("claim", claim)
          .put("url", EventBatch.screenUrl(currentScreen()))
          .put("identity", identity())
          .put("meta", meta())
      )
      worker.scheduleWithFixedDelay(
        { if (socket != null) send(JSONObject().put("t", "ping")) },
        10, 10, TimeUnit.SECONDS,
      )
      conn.listen { scheduleReconnect() }
    } catch (e: Exception) {
      Log.debug("live connect failed: ${e.message}")
      scheduleReconnect()
    }
  }

  private fun handle(text: String) {
    val msg = runCatching { JSONObject(text) }.getOrNull() ?: return
    when (msg.optString("t")) {
      "watch" -> {
        watching = msg.optBoolean("on", false)
        Log.debug("operator ${if (watching) "started" else "stopped"} watching")
        if (watching) Handler(Looper.getMainLooper()).post { onWatchStart?.invoke() }
      }
      "chat" -> chatText(msg)?.let { text -> Handler(Looper.getMainLooper()).post { onChat?.invoke(text) } }
      // Remote control is web-only: a phone cannot be driven from outside the
      // app. Ignoring it keeps the socket alive rather than treating an unknown
      // message as an error.
      else -> Unit
    }
  }

  private fun scheduleReconnect() {
    socket = null
    watching = false
    if (closed || worker.isShutdown) return
    val delay = reconnectDelaySec
    // Back off, so a collector that is down isn't hammered by every device at
    // once. Recording is unaffected either way.
    reconnectDelaySec = (reconnectDelaySec * 2).coerceAtMost(60)
    runCatching { worker.schedule({ connect() }, delay, TimeUnit.SECONDS) }
  }

  /**
   * Writes go through the worker, never the caller's thread: `feed` and
   * `navigated` are called from the UI thread, and Android kills a socket write
   * there with NetworkOnMainThreadException — whose message is null, so the
   * failure reads as "live send failed: null" and the operator simply sees a
   * frozen screen.
   */
  /** The user's reply to the operator, shown in the operator's chat. */
  fun sendChat(text: String) {
    val t = text.take(4_000)
    if (t.isNotEmpty()) send(JSONObject().put("t", "chat").put("text", t))
  }

  private fun send(payload: JSONObject) {
    if (socket == null) return
    val text = payload.toString()
    runCatching {
      worker.execute {
        val conn = socket ?: return@execute
        runCatching { conn.sendText(text) }
          .onFailure { Log.debug("live send failed: ${it.message}") }
      }
    }
  }
}

/** The text of an operator chat message, or null when there is none. */
internal fun chatText(msg: JSONObject): String? = msg.optString("text", "").takeIf { msg.optString("t") == "chat" && it.isNotEmpty() }
