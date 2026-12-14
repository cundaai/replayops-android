package ai.replayops.sdk

import android.graphics.Rect
import android.view.View
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ViewRootForTest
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
   * Adds the rects (relative to the captured root) of every node that must be
   * masked. False when the tree could not be read, and the caller masks the
   * whole view instead.
   */
  fun collect(view: View, rootLocation: IntArray, maskInputs: Boolean, maskAllText: Boolean, out: MutableList<Rect>): Boolean {
    val root = (view as ViewRootForTest).semanticsOwner.unmergedRootSemanticsNode
    val found = mutableListOf<Rect>()
    walk(root, rootLocation, maskInputs, maskAllText, found, 0)
    out.addAll(found) // only once the whole tree was read
    return true
  }

  private fun walk(
    node: SemanticsNode, rootLocation: IntArray, maskInputs: Boolean, maskAllText: Boolean,
    out: MutableList<Rect>, depth: Int,
  ) {
    if (depth > 200) return
    val config = node.config
    val sensitive = config.contains(SemanticsProperties.Password) ||
      config.getOrNull(ReplayOpsMaskKey) == true ||
      (maskInputs && config.contains(SemanticsProperties.EditableText)) ||
      (maskAllText && (config.contains(SemanticsProperties.Text) || config.contains(SemanticsProperties.EditableText)))
    if (sensitive) {
      val b = node.boundsInWindow
      val r = Rect(
        b.left.toInt() - rootLocation[0], b.top.toInt() - rootLocation[1],
        kotlin.math.ceil(b.right).toInt() - rootLocation[0], kotlin.math.ceil(b.bottom).toInt() - rootLocation[1],
      )
      if (r.width() > 1 && r.height() > 1) out.add(r)
      return // covered whole
    }
    for (child in node.children) walk(child, rootLocation, maskInputs, maskAllText, out, depth + 1)
  }
}
