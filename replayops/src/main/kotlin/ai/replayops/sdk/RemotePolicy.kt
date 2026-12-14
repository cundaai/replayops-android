package ai.replayops.sdk

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * The privacy setting the project's organization chose in the ReplayOps panel
 * (Security → Privacy → mask what users type), read from `/v1/config` at start:
 * the same endpoint and the same rule as the web SDK. The panel's choice wins
 * over [ReplayOpsConfig.maskInputs], so an admin can turn input masking on or
 * off without a new app release.
 *
 * Until the answer arrives every text field is masked, whatever the code says,
 * so a slow network can only ever hide more, never show more. If the endpoint
 * cannot be reached, the app's own `maskInputs` applies. Password fields and
 * web views are not affected: they stay masked as configured.
 */
internal class RemotePolicy {
  private sealed class State {
    object Pending : State()
    class Loaded(val maskInputs: Boolean) : State()
    object Unavailable : State()
  }

  @Volatile private var state: State = State.Pending

  /** Whether text fields are masked right now. */
  fun maskInputs(configured: Boolean): Boolean = when (val s = state) {
    State.Pending -> true
    is State.Loaded -> s.maskInputs
    State.Unavailable -> configured
  }

  /** Applies a `/v1/config` response body. Visible for tests. */
  fun apply(body: String?) {
    val value = runCatching { JSONObject(body ?: "") }.getOrNull()
      ?.takeIf { it.has("maskInputs") }
      ?.opt("maskInputs") as? Boolean
    state = if (value != null) State.Loaded(value) else State.Unavailable
  }

  fun markUnavailable() {
    state = State.Unavailable
  }

  /** Fetches the setting once on a background thread. Never throws. */
  fun fetch(config: ReplayOpsConfig) {
    Thread({
      var connection: HttpURLConnection? = null
      try {
        connection = URL("${config.endpoint.trimEnd('/')}/v1/config").openConnection() as HttpURLConnection
        connection.connectTimeout = 4_000
        connection.readTimeout = 4_000
        connection.setRequestProperty("x-api-key", config.apiKey)
        if (connection.responseCode == 200) apply(connection.inputStream.bufferedReader().readText())
        else markUnavailable()
      } catch (e: Exception) {
        markUnavailable()
      } finally {
        connection?.disconnect()
      }
      Log.debug("policy maskInputs=${maskInputs(config.maskInputs)}")
    }, "replayops-policy").apply { isDaemon = true }.start()
  }
}
