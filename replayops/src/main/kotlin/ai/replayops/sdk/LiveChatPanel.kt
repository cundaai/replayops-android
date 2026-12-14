package ai.replayops.sdk

import android.app.Activity
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView

/**
 * The chat panel a user sees when an operator writes to them during Live.
 *
 * It is added to the current activity's content view, on top of the app, so
 * the operator sees it in the stream too. The reply field is an ordinary
 * EditText, masked like any other text field.
 */
internal object LiveChatPanel {
  /** Lines shown: the latest few, enough to follow a short exchange. */
  const val MAX_LINES = 6

  private val lines = ArrayDeque<Pair<Boolean, String>>()
  private var root: View? = null
  private var lineBox: LinearLayout? = null
  private var onSend: ((String) -> Unit)? = null

  /** The lines kept, oldest first; `true` = from the operator. Exposed for tests. */
  fun lines(): List<Pair<Boolean, String>> = lines.toList()

  fun append(fromOperator: Boolean, text: String) {
    lines.addLast(fromOperator to text.take(1_000))
    while (lines.size > MAX_LINES) lines.removeFirst()
  }

  /** Shows the panel in [activity] with one more operator line. Call on the main thread. */
  fun show(activity: Activity, operatorMessage: String, send: (String) -> Unit) {
    onSend = send
    append(true, operatorMessage)
    val content = activity.findViewById<ViewGroup>(android.R.id.content) ?: return
    if (root?.parent !== content) build(activity, content)
    root?.visibility = View.VISIBLE
    root?.bringToFront()
    render(activity)
  }

  fun dismiss() {
    root?.visibility = View.GONE
  }

  private fun dp(activity: Activity, v: Int) = (v * activity.resources.displayMetrics.density).toInt()

  private fun build(activity: Activity, content: ViewGroup) {
    (root?.parent as? ViewGroup)?.removeView(root)
    val pad = dp(activity, 12)
    val panel = LinearLayout(activity).apply {
      orientation = LinearLayout.VERTICAL
      setPadding(pad, pad, pad, pad)
      background = GradientDrawable().apply {
        cornerRadius = dp(activity, 14).toFloat()
        setColor(Color.parseColor("#F2F2F7"))
      }
      elevation = dp(activity, 8).toFloat()
      contentDescription = "replayops-live-chat"
    }
    val header = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
    header.addView(TextView(activity).apply { text = "Support"; textSize = 16f; setTextColor(Color.BLACK) },
      LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
    header.addView(Button(activity).apply { text = "✕"; setOnClickListener { dismiss() } })
    val box = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    val row = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
    val input = EditText(activity).apply {
      hint = "Reply"
      setSingleLine()
      imeOptions = EditorInfo.IME_ACTION_SEND
    }
    val submit = {
      val t = input.text.toString().trim()
      if (t.isNotEmpty()) {
        input.setText("")
        append(false, t)
        render(activity)
        onSend?.invoke(t)
      }
    }
    input.setOnEditorActionListener { _, action, _ -> if (action == EditorInfo.IME_ACTION_SEND) { submit(); true } else false }
    row.addView(input, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
    row.addView(Button(activity).apply { text = "Send"; setOnClickListener { submit() } })
    panel.addView(header)
    panel.addView(box)
    panel.addView(row)
    content.addView(panel, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM).apply {
      setMargins(pad, pad, pad, pad)
    })
    root = panel
    lineBox = box
  }

  private fun render(activity: Activity) {
    val box = lineBox ?: return
    box.removeAllViews()
    for ((fromOperator, text) in lines) {
      box.addView(TextView(activity).apply {
        this.text = text
        textSize = 14f
        gravity = if (fromOperator) Gravity.START else Gravity.END
        setTextColor(if (fromOperator) Color.BLACK else Color.DKGRAY)
      })
    }
  }
}
