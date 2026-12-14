package ai.replayops.demo

import ai.replayops.sdk.ReplayOps
import ai.replayops.sdk.replayOpsMask
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.webkit.WebView
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.border
import androidx.compose.foundation.text.BasicSecureTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView

/**
 * Verification screen for 0.2.0: a Compose form (its text fields must be
 * masked), a composable marked private, a WebView (masked whole), and
 * triggers for the failures the SDK now reports.
 *
 * Driven from adb for an unattended run:
 *   adb shell am start -n ai.replayops.demo/.DiagnosticsActivity --es action hang|crash|native|fill
 */
class DiagnosticsActivity : ComponentActivity() {
  private val main = Handler(Looper.getMainLooper())

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    ReplayOps.setScreen("Diagnostics")
    val prefill = intent.getStringExtra("action") == "fill"
    setContent {
      MaterialTheme {
        Column(Modifier.padding(16.dp)) {
          Text("Diagnostics (Compose)", style = MaterialTheme.typography.headlineSmall)
          var email by remember { mutableStateOf(if (prefill) "jane@example.com" else "") }
          var password by remember { mutableStateOf(if (prefill) "hunter2-secret" else "") }
          OutlinedTextField(email, { email = it }, label = { Text("Email") }, modifier = Modifier.fillMaxWidth())
          OutlinedTextField(
            password, { password = it }, label = { Text("Password") },
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            modifier = Modifier.fillMaxWidth(),
          )
          // The state-based secure field (foundation 1.7+): masked as a password.
          val pin = rememberTextFieldState(if (prefill) "424242" else "")
          BasicSecureTextField(
            pin,
            Modifier.fillMaxWidth().padding(vertical = 8.dp).border(1.dp, Color.Gray).padding(12.dp),
          )
          Text(
            "IBAN TR12 0006 1005 1978 6457 8413 26",
            Modifier.padding(vertical = 8.dp).background(Color(0xFFFFF3C4)).padding(8.dp).replayOpsMask(),
          )
          Text("Plain label: stays readable")
          AndroidView(
            factory = { ctx ->
              WebView(ctx).apply {
                loadDataWithBaseURL(null, "<h2>Web content</h2><input value='typed in a web view'>", "text/html", "utf-8", null)
              }
            },
            modifier = Modifier.fillMaxWidth().height(120.dp),
          )
          Row {
            Button(onClick = { hang() }) { Text("Hang 3 s") }
            Button(onClick = { crash() }, Modifier.padding(start = 8.dp)) { Text("Crash") }
            Button(onClick = { nativeCrash() }, Modifier.padding(start = 8.dp)) { Text("Native") }
            Button(
              onClick = { startActivity(android.content.Intent(this@DiagnosticsActivity, PinPadActivity::class.java)) },
              Modifier.padding(start = 8.dp),
            ) { Text("PIN") }
          }
        }
      }
    }
    when (intent.getStringExtra("action")) {
      "hang" -> main.postDelayed({ hang() }, 1_500)
      "crash" -> main.postDelayed({ crash() }, 1_500)
      "native" -> main.postDelayed({ nativeCrash() }, 1_500)
    }
  }

  /** Blocks the main thread: the hang detector should report it with this frame on top. */
  private fun hang() {
    ReplayOps.log("about to block the main thread", "warn")
    val until = System.currentTimeMillis() + 3_000
    @Suppress("ControlFlowWithEmptyBody")
    while (System.currentTimeMillis() < until) { }
  }

  private fun crash() {
    throw IllegalStateException("Diagnostics: deliberate JVM crash")
  }

  /**
   * A fatal signal, which the system's crash handler (debuggerd) turns into a
   * tombstone, read back on the next launch through ApplicationExitInfo.
   */
  private fun nativeCrash() {
    Process.sendSignal(Process.myPid(), 11)
  }
}
