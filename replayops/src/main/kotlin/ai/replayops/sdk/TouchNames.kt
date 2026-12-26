package ai.replayops.sdk

import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.TextView

/**
 * What was touched, the native stand-in for a DOM selector: the name the
 * developer gave it, else the title of the control around the finger, else its
 * class. The view under a finger is often a button's inner image or label, so
 * the walk goes up to the control. The same rules as the iOS SDK.
 *
 * Never what somebody typed; never any text of a view marked private, or with
 * `maskAllText`.
 */
internal class TouchNames(private val privacy: PrivacyRegistry, private val maskAllText: Boolean) {

  fun at(root: View, rawX: Float, rawY: Float): String? {
    val hit = deepest(root, rawX, rawY) ?: return null
    val path = generateSequence(hit) { it.parent as? View }.toList()
    val readable = !maskAllText && path.none { privacy.isMarked(it) }
    // A Compose screen is one view; its semantics know the buttons. Its own
    // helper views lie over it as direct children (told by their place: R8
    // renames them); a platform view (AndroidView) lies deeper and is a view
    // like any other.
    val compose = path.take(2).firstOrNull { ComposeMasking.looksLikeComposeRoot(it) }
    if (compose != null) {
      if (!ComposeMasking.available) return null
      val origin = IntArray(2).also { root.getLocationOnScreen(it) }
      return runCatching { ComposeMasking.nameAt(compose, rawX - origin[0], rawY - origin[1], readable) }
        .onFailure { Log.debug("Compose touch has no name: $it") }.getOrNull()
    }
    for (view in path.take(MAX_LEVELS)) {
      if (view === root) break
      developerId(view)?.let { return it }
      if (view is EditText) return resourceName(view) ?: className(view)
      if (!view.isClickable && !view.isLongClickable) continue
      if (readable) described(view)?.let { return it }
      resourceName(view)?.let { return it }
      if (readable) title(view)?.let { return it }
      return className(view)
    }
    if (readable) described(hit)?.let { return it }
    return resourceName(hit) ?: className(hit)
  }

  /** A text field, by the ids given to it only: a description may repeat its content. */
  fun ofField(view: View): String = developerId(view) ?: resourceName(view) ?: className(view)

  /** React Native's `testID`, else its `nativeID`. */
  private fun developerId(view: View): String? =
    privacy.testId(view)?.takeIf { it.isNotEmpty() }
      ?: privacy.nativeId(view)?.takeIf { it.isNotEmpty() && !it.startsWith(PrivacyRegistry.REACT_MASK) }

  private fun described(view: View): String? = view.contentDescription?.toString()?.takeIf { it.isNotBlank() }?.take(MAX_TITLE)

  private fun resourceName(view: View): String? =
    if (view.id == View.NO_ID) null else runCatching { view.resources.getResourceEntryName(view.id) }.getOrNull()

  private fun className(view: View): String = view::class.java.simpleName

  /** The first text shown inside a control. */
  private fun title(control: View): String? {
    val queue = ArrayDeque<View>().apply { add(control) }
    while (queue.isNotEmpty()) {
      val view = queue.removeFirst()
      if (view.visibility != View.VISIBLE || view is EditText || privacy.isMarked(view)) continue
      if (view is TextView) view.text?.toString()?.takeIf { it.isNotBlank() }?.let { return it.trim().take(MAX_TITLE) }
      if (view is ViewGroup) for (i in 0 until view.childCount) view.getChildAt(i)?.let(queue::add)
    }
    return null
  }

  private fun deepest(view: View, x: Float, y: Float): View? {
    val loc = IntArray(2).also { view.getLocationOnScreen(it) }
    val inside = x >= loc[0] && x <= loc[0] + view.width && y >= loc[1] && y <= loc[1] + view.height
    if (!inside || view.visibility != View.VISIBLE) return null
    if (view is ViewGroup) {
      for (i in view.childCount - 1 downTo 0) {
        view.getChildAt(i)?.let { deepest(it, x, y) }?.let { return it }
      }
    }
    return view
  }

  private companion object {
    const val MAX_LEVELS = 8
    const val MAX_TITLE = 80
  }
}
