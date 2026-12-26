package ai.replayops.sdk

import android.view.View
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.SemanticsPropertyKey
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.semantics.semantics

/** Marks a composable as private: it is never captured. */
val ReplayOpsMaskKey = SemanticsPropertyKey<Boolean>("ReplayOpsMask")

/**
 * Never capture this composable's pixels: the Compose counterpart of
 * `ReplayOps.mask(view)`. Text fields are masked without it.
 */
fun Modifier.replayOpsMask(): Modifier = semantics { this[ReplayOpsMaskKey] = true }

/**
 * Jetpack Compose draws a whole screen inside one View, so the View walk that
 * finds an `EditText` sees no text field at all: a Compose `TextField`, even a
 * password one, was captured as typed. The semantics tree is what Compose
 * exposes to accessibility services and tests, and it says which nodes are
 * editable text, passwords or plain text, with their bounds. Datadog and
 * Sentry mask Compose the same way.
 *
 * Compose is a compile-only dependency: apps without it never load this class
 * (callers check [available] first).
 */
internal object ComposeMasking {
  /**
   * Everything read here is public, unmangled Compose API (`ViewRootForTest`,
   * `SemanticsOwner`, `SemanticsNode`), so it is not hit by the renames of
   * Compose's internal names that break masking built on `LayoutNode`
   * (Compose 1.13 renamed them again). Checked on the emulator with Compose UI
   * 1.7.5 and 1.13.1 (mobile/android/compose-latest).
   */
  val available: Boolean by lazy {
    runCatching {
      Class.forName("androidx.compose.ui.platform.ViewRootForTest")
      Class.forName("androidx.compose.ui.semantics.SemanticsNode")
      true
    }.getOrDefault(false)
  }

  fun isComposeRoot(view: View): Boolean = view is ViewRootForTest

  /**
   * By class name, so it holds without the classes above: Compose's root view
   * is `androidx.compose.ui.platform.AndroidComposeView` in every release.
   */
  fun looksLikeComposeRoot(view: View): Boolean {
    if (available && runCatching { isComposeRoot(view) }.getOrDefault(false)) return true
    return view.javaClass.name == "androidx.compose.ui.platform.AndroidComposeView"
  }

  /**
   * Where every node that must be masked is, relative to the captured root, by
   * the node's id. Throws when the tree can't be read; the caller masks the
   * whole view then.
   */
  fun collect(view: View, rootLocation: IntArray, maskInputs: Boolean, maskAllText: Boolean): Map<Int, Box> {
    val root = (view as ViewRootForTest).semanticsOwner.unmergedRootSemanticsNode
    val found = LinkedHashMap<Int, Box>()
    walk(root, rootLocation, maskInputs, maskAllText, found, 0)
    return found
  }

  private fun walk(
    node: SemanticsNode, rootLocation: IntArray, maskInputs: Boolean, maskAllText: Boolean,
    out: MutableMap<Int, Box>, depth: Int,
  ) {
    if (depth > 200) return
    val config = node.config
    val sensitive = config.contains(SemanticsProperties.Password) ||
      config.getOrNull(ReplayOpsMaskKey) == true ||
      (maskInputs && config.contains(SemanticsProperties.EditableText)) ||
      (maskAllText && (config.contains(SemanticsProperties.Text) || config.contains(SemanticsProperties.EditableText)))
    if (sensitive) {
      val b = node.boundsInWindow
      val r = Box(
        b.left.toInt() - rootLocation[0], b.top.toInt() - rootLocation[1],
        kotlin.math.ceil(b.right).toInt() - rootLocation[0], kotlin.math.ceil(b.bottom).toInt() - rootLocation[1],
      )
      if (r.right - r.left > 1 && r.bottom - r.top > 1) out[node.id] = r
      return // covered whole
    }
    for (child in node.children) walk(child, rootLocation, maskInputs, maskAllText, out, depth + 1)
  }

  /**
   * What the developer called the node at a point of the window: its test tag,
   * else the description or text of the control around it, else its role. Null
   * when there is nothing to say. Never what was typed, and nothing readable
   * from a masked node or with [readable] off.
   */
  fun nameAt(view: View, x: Float, y: Float, readable: Boolean): String? {
    val root = (view as ViewRootForTest).semanticsOwner.unmergedRootSemanticsNode
    val path = ArrayList<SemanticsNode>()
    var node: SemanticsNode? = root
    while (node != null && path.size < 200) {
      path.add(node)
      node = node.children.lastOrNull { val b = it.boundsInWindow; x >= b.left && x < b.right && y >= b.top && y < b.bottom }
    }
    val masked = path.any { it.config.getOrNull(ReplayOpsMaskKey) == true }
    for (n in path.asReversed()) {
      n.config.getOrNull(SemanticsProperties.TestTag)?.takeIf { it.isNotBlank() }?.let { return it }
      if (isField(n)) return "TextField"
      if (!n.config.contains(SemanticsActions.OnClick) && !n.config.contains(SemanticsProperties.Role)) continue
      if (readable && !masked) labelOf(n, 0)?.let { return it.take(80) }
      return n.config.getOrNull(SemanticsProperties.Role)?.toString()
    }
    if (!readable || masked) return null
    return path.last().config.getOrNull(SemanticsProperties.ContentDescription)?.firstOrNull { it.isNotBlank() }?.take(80)
  }

  private fun isField(node: SemanticsNode) =
    node.config.contains(SemanticsProperties.EditableText) || node.config.contains(SemanticsProperties.Password)

  private fun labelOf(node: SemanticsNode, depth: Int): String? {
    if (depth > 20 || isField(node) || node.config.getOrNull(ReplayOpsMaskKey) == true) return null
    node.config.getOrNull(SemanticsProperties.ContentDescription)?.firstOrNull { it.isNotBlank() }?.let { return it }
    node.config.getOrNull(SemanticsProperties.Text)?.firstOrNull { it.text.isNotBlank() }?.let { return it.text }
    return node.children.firstNotNullOfOrNull { labelOf(it, depth + 1) }
  }
}
