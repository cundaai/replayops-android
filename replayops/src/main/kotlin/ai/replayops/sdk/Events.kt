package ai.replayops.sdk

import org.json.JSONArray
import org.json.JSONObject

/**
 * Wire model, mirroring `@replayops/rrweb-schema` and the iOS SDK. The numbers
 * are the contract with the collector and the player — appended to, never
 * renumbered, so a recording outlives the SDK version that produced it.
 */
/** Plugin channels, matching the browser SDK so one pipeline serves both. */
internal object PluginName {
  const val NETWORK = "replayops/network"
  const val ERROR = "replayops/error"
  const val CONSOLE = "replayops/console"
  const val PERFORMANCE = "replayops/performance"
  const val WEB_VITALS = "replayops/webvitals"
}

internal object EventType {
  const val META = 4
  const val CUSTOM = 5
  const val NATIVE_FRAME = 7
  const val NATIVE_INTERACTION = 8
  const val PLUGIN = 6
}

/** What the user did between two frames. */
enum class InteractionKind(val wire: Int) {
  TAP(0),
  DOUBLE_TAP(1),
  LONG_PRESS(2),
  SCROLL(3),
  SWIPE(4),
  SCREEN_CHANGE(5),
  KEYBOARD_INPUT(6),
  BACK(7),
}

internal class ReplayEvent(val type: Int, val timestamp: Long, val data: JSONObject) {
  fun toJson(): JSONObject = JSONObject()
    .put("type", type)
    .put("timestamp", timestamp)
    .put("data", data)
}

internal data class DeviceInfo(
  val browser: String,
  val browserVersion: String,
  val osVersion: String,
  val deviceType: String,
  val userAgent: String,
) {
  fun toJson(): JSONObject = JSONObject()
    .put("browser", browser)
    .put("browserVersion", browserVersion)
    .put("os", "Android")
    .put("osVersion", osVersion)
    .put("deviceType", deviceType)
    .put("userAgent", userAgent)
    .put("platform", "android")
}

internal data class EventBatch(
  val projectId: String,
  val sessionId: String,
  val seq: Int,
  val anonymousId: String,
  val userId: String?,
  val userTraits: Map<String, Any>?,
  val events: List<ReplayEvent>,
  val entryScreen: String,
  val currentScreen: String,
  val device: DeviceInfo,
  val screenWidth: Int,
  val screenHeight: Int,
  val density: Double,
  val language: String,
  val timezone: String,
  val environment: String,
  val releaseVersion: String?,
  val sdkVersion: String,
) {
  fun toJson(): JSONObject {
    val meta = JSONObject()
      .put("entryUrl", screenUrl(entryScreen))
      .put("currentUrl", screenUrl(currentScreen))
      .put("referrer", "")
      .put("device", device.toJson())
      .put("screen", JSONObject().put("width", screenWidth).put("height", screenHeight).put("dpr", density))
      .put("language", language)
      .put("timezone", timezone)
      .put("environment", environment)
      .put("sdkVersion", sdkVersion)
    releaseVersion?.let { meta.put("releaseVersion", it) }

    val body = JSONObject()
      .put("v", SCHEMA_VERSION)
      .put("projectId", projectId)
      .put("sessionId", sessionId)
      .put("seq", seq)
      .put("anonymousId", anonymousId)
      .put("events", JSONArray(events.map { it.toJson() }))
      .put("meta", meta)
      .put("sentAt", System.currentTimeMillis())
    userId?.let { body.put("userId", it) }
    userTraits?.let { body.put("userTraits", JSONObject(it)) }
    return body
  }

  companion object {
    /** Wire schema version the collector validates against. */
    const val SCHEMA_VERSION = 1

    /**
     * Screens travel as `app://` URLs: the collector validates these fields as
     * URLs, and modelling a screen as one keeps journeys, funnels and path
     * analysis working with no server-side special case for mobile.
     */
    fun screenUrl(name: String): String {
      val safe = name.replace(" ", "%20").replace("/", "%2F")
      return "app://$safe"
    }
  }
}
