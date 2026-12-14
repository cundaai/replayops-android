package ai.replayops.demo

import ai.replayops.sdk.ReplayOps
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.app.Activity

/** Exercises the SDK: readable text, a marked label, a typed field, a list. */
class CartActivity : Activity() {
  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    val root = LinearLayout(this).apply {
      orientation = LinearLayout.VERTICAL
      setBackgroundColor(Color.rgb(226, 232, 240))
      setPadding(32, 96, 32, 32)
    }

    root.addView(TextView(this).apply {
      text = "Your cart"
      textSize = 26f
      setTextColor(Color.BLACK)
    })

    // A value that must never be recorded: a plain label, so the app has to say
    // so — exactly the case ReplayOps.mask(view) exists for.
    val card = TextView(this).apply {
      text = "4242 4242 4242 4242"
      textSize = 18f
      setTextColor(Color.DKGRAY)
    }
    root.addView(card)
    ReplayOps.mask(card)

    // Typed input is masked without anyone asking.
    root.addView(EditText(this).apply {
      setText("SECRET-PROMO-2026")
      inputType = InputType.TYPE_CLASS_TEXT
      contentDescription = "PromoField"
    })

    val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    repeat(20) { i ->
      list.addView(TextView(this).apply {
        text = "Item ${i + 1} — 149 TL"
        textSize = 16f
        setPadding(0, 24, 0, 24)
        setTextColor(Color.BLACK)
      })
    }
    root.addView(ScrollView(this).apply {
      addView(list)
      layoutParams = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT, 0
      ).apply { weight = 1f }
    })

    root.addView(Button(this).apply {
      text = "Checkout"
      contentDescription = "CheckoutButton"
      setBackgroundColor(Color.rgb(45, 212, 191))
      setOnClickListener { checkout() }
    })

    setContentView(root)
    autopilot(root)
  }

  /** One call that works and one that can't resolve, for the Network panel. */
  private fun exerciseNetwork() {
    Thread {
      listOf("https://replayops.ai/healthz", "https://definitely-not-a-real-host.invalid/api")
        .forEach { url ->
          val started = System.currentTimeMillis()
          try {
            val c = java.net.URL(url).openConnection() as java.net.HttpURLConnection
            c.connectTimeout = 5_000
            val status = c.responseCode
            c.disconnect()
            ReplayOps.recordRequest("GET", url, status, System.currentTimeMillis() - started)
          } catch (e: Exception) {
            ReplayOps.recordRequest("GET", url, 0, System.currentTimeMillis() - started, e.message)
          }
        }
    }.start()
  }

  /** Deliberate crash, used to verify retracing end to end. */
  private fun crashOnPurpose(): Nothing = throw IllegalStateException("cart is empty")

  private fun checkout() {
    exerciseNetwork()
    if (System.getenv("RO_CRASH") == "1" || BuildConfig.RO_CRASH) {
      android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({ crashOnPurpose() }, 1_500)
    }
    ReplayOps.track("checkout_started", mapOf("items" to 3))
    startActivity(Intent(this, CheckoutActivity::class.java))
  }

  /** Self-driving, so a verification run needs no UI automation. */
  private fun autopilot(root: LinearLayout) {
    if (!BuildConfig.RO_AUTOPILOT) return
    val handler = Handler(Looper.getMainLooper())
    val scroll = root.children().filterIsInstance<ScrollView>().firstOrNull()
    handler.postDelayed({ scroll?.smoothScrollTo(0, 600) }, 2_000)
    handler.postDelayed({ checkout() }, 4_500)
  }

  private fun LinearLayout.children(): List<android.view.View> =
    (0 until childCount).map { getChildAt(it) }
}
