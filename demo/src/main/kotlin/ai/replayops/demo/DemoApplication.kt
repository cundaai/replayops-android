package ai.replayops.demo

import android.app.Application
import ai.replayops.sdk.ReplayOps
import ai.replayops.sdk.ReplayOpsConfig

/** Wires the SDK up the way a customer would; config is injected at build time. */
class DemoApplication : Application() {
  override fun onCreate() {
    super.onCreate()
    val config = ReplayOpsConfig(
      projectId = BuildConfig.RO_PROJECT,
      apiKey = BuildConfig.RO_KEY,
      endpoint = BuildConfig.RO_ENDPOINT,
    ).apply {
      minFrameIntervalMs = 500
      flushIntervalMs = 3_000
      debugLogging = true
    }
    ReplayOps.start(this, config)
    ReplayOps.identify("demo-user", mapOf("email" to "demo@example.com"))
    android.util.Log.d("ReplayOpsDemo", "session=${ReplayOps.sessionId}")
  }
}
