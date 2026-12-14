package ai.replayops.sdk

import android.graphics.Rect
import android.text.InputType
import android.view.View
import android.webkit.WebView
import android.view.ViewGroup
import android.widget.EditText
import android.widget.TextView
import java.util.Collections
import java.util.WeakHashMap

/**
 * Which parts of the screen must never be captured.
 *
 * The web SDK masks with `data-mask` attributes; the native equivalent is
 * marking a view. Password fields are masked whatever the configuration says,
 * so a misconfiguration can't turn one into a recording.
 */
class PrivacyRegistry {
  /** Weak, so marking a view never keeps a destroyed screen alive. */
  private val marked: MutableSet<View> =
    Collections.newSetFromMap(WeakHashMap<View, Boolean>())

  fun mask(view: View) {
    synchronized(marked) { marked.add(view) }
  }

  fun unmask(view: View) {
    synchronized(marked) { marked.remove(view) }
  }

  private fun isMarked(view: View): Boolean = synchronized(marked) { marked.contains(view) }

  /** Rects (in window coordinates) to paint over before the frame is encoded. */
  internal fun maskedRects(
    root: View,
    maskInputs: Boolean,
    maskAllText: Boolean,
    maskWebViews: Boolean = true,
  ): List<Rect> {
    val out = mutableListOf<Rect>()
    val rootLocation = IntArray(2).also { root.getLocationInWindow(it) }
    val compose = ComposeMasking.available
    walk(root) { view ->
      if (view.visibility != View.VISIBLE || view.alpha < 0.01f) return@walk false
      val sensitive = isMarked(view) ||
        isAlwaysSensitive(view) ||
        isOpaqueRenderer(view) ||
        (maskWebViews && view is WebView) ||
        (maskInputs && view is EditText) ||
        (maskAllText && view is TextView && !view.text.isNullOrEmpty())
      if (!sensitive) {
        // A Compose screen is one View; its text fields are found in its
        // semantics tree. Its children (interop Views) are still walked.
        if (ComposeMasking.looksLikeComposeRoot(view)) {
          // A Compose the SDK can't read (a release that moved what it reads,
          // or one without the test hooks) is covered whole: there is no
          // telling its password field from a label, and an unmasked frame
          // can't be taken back.
          val read = compose && ComposeMasking.isComposeRoot(view) &&
            runCatching { ComposeMasking.collect(view, rootLocation, maskInputs, maskAllText, out) }
              .onFailure { Log.debug("compose masking failed, view masked whole: $it") }
              .getOrDefault(false)
          if (!read) {
            out.add(rectOf(view, rootLocation))
            return@walk false
          }
        }
        return@walk true
      }

      val rect = rectOf(view, rootLocation)
      if (rect.width() > 1 && rect.height() > 1) out.add(rect)
      false // already covered — no need to descend
    }
    return out
  }

  private fun rectOf(view: View, rootLocation: IntArray): Rect {
    val loc = IntArray(2).also { view.getLocationInWindow(it) }
    return Rect(
      loc[0] - rootLocation[0],
      loc[1] - rootLocation[1],
      loc[0] - rootLocation[0] + view.width,
      loc[1] - rootLocation[1] + view.height,
    )
  }

  /**
   * Views another engine draws into (Flutter), holding text fields this walk
   * can't find. Covered whole: without the engine's own plugin there is no way
   * to tell a label from a password field. The Flutter plugin replaces window
   * capture with frames it masks itself.
   */
  private fun isOpaqueRenderer(view: View): Boolean {
    var cls: Class<*>? = view.javaClass
    while (cls != null && cls != View::class.java) {
      if (cls.name == "io.flutter.embedding.android.FlutterView") return true
      cls = cls.superclass
    }
    return false
  }

  /**
   * Masked no matter how the SDK is configured — the counterpart of the web
   * SDK's password/card floor.
   */
  private fun isAlwaysSensitive(view: View): Boolean {
    if (view !is EditText) return false
    val variation = view.inputType and InputType.TYPE_MASK_VARIATION
    val cls = view.inputType and InputType.TYPE_MASK_CLASS
    val isPassword = variation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
      variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD ||
      variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD ||
      (cls == InputType.TYPE_CLASS_NUMBER &&
        variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD)
    return isPassword
  }

  /** Depth-first walk; the visitor returns false to skip a subtree. */
  private fun walk(view: View, visit: (View) -> Boolean) {
    if (!visit(view)) return
    if (view is ViewGroup) {
      for (i in 0 until view.childCount) walk(view.getChildAt(i), visit)
    }
  }
}
