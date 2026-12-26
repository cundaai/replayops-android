package ai.replayops.sdk

import android.graphics.RectF
import android.text.InputType
import android.view.View
import android.webkit.WebView
import android.view.ViewGroup
import android.widget.EditText
import android.widget.TextView
import java.util.Collections
import java.util.WeakHashMap
import kotlin.math.ceil
import kotlin.math.floor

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

  /**
   * The resource ids React Native tags a view's `testID` and `nativeID` with,
   * set by `@replayops/react-native` (this SDK doesn't know React Native); 0 = none.
   */
  @Volatile internal var testIdTag = 0
  @Volatile internal var nativeIdTag = 0

  /** What React Native draws `Text` in when it is no `TextView` (its default from 0.89). */
  @Volatile internal var reactText: Class<*>? = null

  private fun carriesText(view: View): Boolean =
    (view is TextView && !view.text.isNullOrEmpty()) || reactText?.isInstance(view) == true

  internal fun nativeId(view: View): String? =
    if (nativeIdTag == 0) null else view.getTag(nativeIdTag) as? String

  internal fun testId(view: View): String? =
    if (testIdTag == 0) null else view.getTag(testIdTag) as? String

  /**
   * `ReplayOpsMask` in React Native is known by its nativeID from the moment it
   * is attached; its [mask] call comes over the bridge, after it may have been drawn.
   */
  internal fun isMarked(view: View): Boolean =
    synchronized(marked) { marked.contains(view) } || nativeId(view)?.startsWith(REACT_MASK) == true

  /** The private views under a root, and what to cover: boxes in window coordinates, by view. */
  internal class Found(val views: List<View>, val boxes: Map<Long, Box>)

  /** Ids for views, so a view can be told apart without being kept alive. */
  private val ids = WeakHashMap<View, Int>()
  private var nextId = 1
  private fun keyOf(view: View): Long = ids.getOrPut(view) { nextId++ }.toLong() shl 32

  internal fun find(root: View, rules: MaskRules): Found {
    val views = mutableListOf<View>()
    val boxes = LinkedHashMap<Long, Box>()
    walk(root) { view ->
      if (view.visibility != View.VISIBLE || view.alpha < 0.01f) return@walk false
      // React Native lists a modal's content as children of the page it was
      // opened from. It is drawn in the modal's window, and masked there.
      if (view !== root && view.isAttachedToWindow && view.rootView !== root) return@walk false
      val sensitive = isMarked(view) ||
        isAlwaysSensitive(view) ||
        isOpaqueRenderer(view) ||
        (rules.maskWebViews && view is WebView) ||
        (rules.maskInputs && view is EditText) ||
        (rules.maskAllText && carriesText(view))
      if (!sensitive) {
        // A Compose screen is one View; its text fields are found in its
        // semantics tree. Its children (interop Views) are still walked.
        if (ComposeMasking.looksLikeComposeRoot(view)) {
          views.add(view)
          return@walk composeBoxes(view, root, rules, boxes)
        }
        return@walk true
      }
      views.add(view)
      boxOf(view, root)?.let { boxes[keyOf(view)] = it }
      false // already covered: no need to descend
    }
    return Found(views, boxes)
  }

  /**
   * Where the private views [known] from the last [find] are now: cheap enough
   * for every frame drawn. Compose fields need the whole semantics tree read,
   * so only while a frame is being taken ([withCompose]).
   */
  internal fun boxes(root: View, known: Collection<View>, rules: MaskRules, withCompose: Boolean): Map<Long, Box> {
    val out = LinkedHashMap<Long, Box>()
    for (view in known) {
      if (!isDrawn(view)) continue
      if (ComposeMasking.looksLikeComposeRoot(view) && !isMarked(view)) {
        if (withCompose) composeBoxes(view, root, rules, out)
      } else {
        boxOf(view, root)?.let { out[keyOf(view)] = it }
      }
    }
    return out
  }

  /** In the tree and visible all the way up. */
  private fun isDrawn(view: View): Boolean {
    if (!view.isAttachedToWindow) return false
    var v = view
    while (true) {
      if (v.visibility != View.VISIBLE || v.alpha < 0.01f) return false
      v = (v.parent ?: return false) as? View ?: return true
    }
  }

  /**
   * False when the tree could not be read and the view was covered whole. A
   * Compose the SDK can't read (a release that moved what it reads, or one
   * without the test hooks) gives no way to tell its password field from a
   * label, and an unmasked frame can't be taken back.
   */
  private fun composeBoxes(view: View, root: View, rules: MaskRules, out: MutableMap<Long, Box>): Boolean {
    val key = keyOf(view)
    val location = IntArray(2).also { root.getLocationInWindow(it) }
    val fields = if (ComposeMasking.available && ComposeMasking.isComposeRoot(view)) {
      runCatching { ComposeMasking.collect(view, location, rules.maskInputs, rules.maskAllText) }
        .onFailure { Log.debug("compose masking failed, view masked whole: $it") }
        .getOrNull()
    } else null
    if (fields == null) {
      boxOf(view, root)?.let { out[key] = it }
      return false
    }
    for ((node, box) in fields) out[key or ((node.toLong() + 1) and 0xffffffffL)] = box
    return true
  }

  internal fun boxIn(view: View, root: View): Box? = boxOf(view, root)

  /**
   * A view's outline in its window, through every scroll, move, scale and turn
   * on the way up: `getLocationInWindow` gives one corner, which is not enough
   * for a screen that zooms in.
   */
  private fun boxOf(view: View, root: View): Box? {
    if (view.width <= 1 || view.height <= 1) return null
    val r = RectF(0f, 0f, view.width.toFloat(), view.height.toFloat())
    var v = view
    while (v !== root) {
      if (!v.matrix.isIdentity) v.matrix.mapRect(r)
      r.offset(v.left.toFloat(), v.top.toFloat())
      val parent = v.parent as? View ?: break
      r.offset(-parent.scrollX.toFloat(), -parent.scrollY.toFloat())
      v = parent
    }
    return Box(floor(r.left).toInt(), floor(r.top).toInt(), ceil(r.right).toInt(), ceil(r.bottom).toInt())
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

  internal companion object {
    /** What `ReplayOpsMask` in React Native starts its nativeID with. */
    const val REACT_MASK = "replayops-mask-"
  }
}
