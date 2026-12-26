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
    onRequest?.invoke(method, redacted(url), status, durationMs, error?.let(::redactedText))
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
   * The URL as it is recorded: the names of its query parameters and none of
   * their values (`?email=***&page=***`). An address, a token or a search term
   * is as private there as in a text field, and which one it is can't be told
   * from here. A user name and password in front of the host go as well.
   */
  fun redacted(url: String): String {
    val plain = CREDENTIALS.replace(url, "://")
    val q = plain.indexOf('?')
    if (q < 0) return plain
    val fragment = plain.indexOf('#', q).let { if (it < 0) plain.length else it }
    val params = plain.substring(q + 1, fragment)
    if (params.isEmpty()) return plain
    return plain.substring(0, q + 1) +
      params.split('&').joinToString("&") { if ('=' in it) it.substringBefore('=') + "=***" else it } +
      plain.substring(fragment)
  }

  /** An error message as it is recorded: Dart's and Java's repeat the address. */
  fun redactedText(text: String): String = ADDRESS.replace(text) { redacted(it.value) }

  private val CREDENTIALS = Regex("://[^/?#@\\s]*@")
  private val ADDRESS = Regex("[a-zA-Z][a-zA-Z0-9+.-]*://[^\\s\"'<>]+")

  private fun parse(url: String): URI? = runCatching { URI(url) }.getOrNull()

  private fun effectivePort(uri: URI): Int? = when {
    uri.port != -1 -> uri.port
    uri.scheme.equals("https", true) || uri.scheme.equals("wss", true) -> 443
    uri.scheme.equals("http", true) || uri.scheme.equals("ws", true) -> 80
    else -> null
  }
}
