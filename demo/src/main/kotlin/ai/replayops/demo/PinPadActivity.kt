package ai.replayops.demo

import ai.replayops.sdk.ReplayOps
import ai.replayops.sdk.replayOpsMask
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/**
 * A PIN keypad (0.5.0): where a finger lands is the PIN, so touch recording is
 * paused while it is in front. Frames keep coming, with the dots masked.
 *
 *   adb shell am start -n ai.replayops.demo/.PinPadActivity
 */
class PinPadActivity : ComponentActivity() {
  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    ReplayOps.setScreen("PinPad")
    setContent {
      MaterialTheme {
        var digits by remember { mutableStateOf("") }
        Column(
          Modifier.fillMaxSize().padding(24.dp),
          horizontalAlignment = Alignment.CenterHorizontally,
          verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
          Text("Enter PIN", style = MaterialTheme.typography.headlineSmall)
          Text("●".repeat(digits.length) + "○".repeat(maxOf(0, 4 - digits.length)),
            style = MaterialTheme.typography.headlineMedium, modifier = Modifier.replayOpsMask())
          for (row in listOf(listOf(1, 2, 3), listOf(4, 5, 6), listOf(7, 8, 9))) {
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
              for (n in row) {
                Button(onClick = { if (digits.length < 4) digits += n }, Modifier.size(80.dp)) { Text("$n") }
              }
            }
          }
        }
      }
    }
  }

  override fun onResume() {
    super.onResume()
    ReplayOps.pauseTouchTracking()
  }

  override fun onPause() {
    ReplayOps.resumeTouchTracking()
    super.onPause()
  }
}
