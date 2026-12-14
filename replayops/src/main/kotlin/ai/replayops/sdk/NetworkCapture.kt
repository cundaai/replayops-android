package ai.replayops.sdk

import java.net.URI

/**
 * Records the app's HTTP traffic as the same Network plugin events the browser
 * SDK emits, so the replay's DevTools panel, the Error Inbox and the
 * frustration score treat a mobile request exactly like a web one.
 *
 * Android has no equivalent of iOS's URLProtocol — nothing sees every request
 * an app makes — so capture is explicit. Apps on OkHttp (which is most of them,
 * since Retrofit sits on it) add one interceptor; anything else calls
 * [ReplayOps.recordRequest] where it already logs.
 *
 * Only method, URL, status and duration are recorded — never bodies or headers,
 * which is where tokens and personal data live.
 */
internal object NetworkCapture {
  /** Set while a recording is active; null otherwise, which disables capture. */
  @Volatile
  var onRequest: ((method: String, url: String, status: Int, durationMs: Long, error: String?) -> Unit)? = null

  /**
   * The collector the SDK talks to (`config.endpoint`), set at start. Requests
   * to it are the SDK's own and are never recorded.
   */
  @Volatile
  var ownEndpoint: String? = null

  fun record(method: String, url: String, status: Int, durationMs: Long, error: String? = null) {
    // The SDK's own traffic must not be recorded: an upload would grow the next
    // batch with a description of the previous one, forever, and the Live
    // socket's address carries the project key. The SDK's Live socket and
    // uploads bypass OkHttp, but an app may route its client (or a debugging
    // proxy) through the same collector.
    if (isOwn(url)) return
    onRequest?.invoke(method, redacted(url), status, durationMs, error)
  }

  fun isOwn(url: String): Boolean {
    val uri = parse(url)
    val path = uri?.rawPath ?: url.substringBefore('?')
    if (path.contains("/v1/collect") || path.endsWith("/ws/live")) return true
    val own = ownEndpoint?.let(::parse) ?: return false
    val host = uri?.host ?: return false
    val ownHost = own.host ?: return false
    // `https://x` and `https://x:443` are the same collector.
    return host.equals(ownHost, ignoreCase = true) && effectivePort(uri) == effectivePort(own)
  }

  /**
   * The URL as it is recorded: without a `key` query parameter. ReplayOps
   * addresses carry the project key there, and an app may pass its own API key
   * the same way; neither belongs in a replay.
   */
  fun redacted(url: String): String {
    val q = url.indexOf('?')
    if (q < 0) return url
    val fragment = url.indexOf('#', q).let { if (it < 0) url.length else it }
    val params = url.substring(q + 1, fragment).split('&')
    val kept = params.filter { it.substringBefore('=').lowercase() != "key" }
    if (kept.size == params.size) return url
    val base = url.substring(0, q)
    val rest = url.substring(fragment)
    return if (kept.isEmpty()) base + rest else base + "?" + kept.joinToString("&") + rest
  }

  private fun parse(url: String): URI? = runCatching { URI(url) }.getOrNull()

  private fun effectivePort(uri: URI): Int? = when {
    uri.port != -1 -> uri.port
    uri.scheme.equals("https", true) || uri.scheme.equals("wss", true) -> 443
    uri.scheme.equals("http", true) || uri.scheme.equals("ws", true) -> 80
    else -> null
  }
}
