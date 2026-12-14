package ai.replayops.demo

import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.LinearLayout
import android.widget.TextView

class CheckoutActivity : Activity() {
  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    setContentView(LinearLayout(this).apply {
      orientation = LinearLayout.VERTICAL
      setBackgroundColor(Color.rgb(254, 226, 226))
      setPadding(32, 120, 32, 32)
      addView(TextView(context).apply {
        text = "Payment"
        textSize = 24f
        setTextColor(Color.BLACK)
      })
    })
    if (BuildConfig.RO_AUTOPILOT) {
      Handler(Looper.getMainLooper()).postDelayed({ finish() }, 3_000)
    }
  }
}
