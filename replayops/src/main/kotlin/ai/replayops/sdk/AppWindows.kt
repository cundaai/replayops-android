package ai.replayops.sdk

import android.app.Activity
import android.os.Build
import android.view.View
import android.view.Window
import android.view.WindowManager
import android.view.inspector.WindowInspector

/** One window of the app on screen: the activity's own, a dialog's, a popup's. */
internal class AppWindow(val root: View, val params: WindowManager.LayoutParams?) {
  /** How dark the window makes everything under it (0 = not at all). */
  val dim: Float
    get() = params?.takeIf { it.flags and WindowManager.LayoutParams.FLAG_DIM_BEHIND != 0 }?.dimAmount?.coerceIn(0f, 1f) ?: 0f
  val alpha: Float get() = params?.alpha?.coerceIn(0f, 1f) ?: 1f
}

/**
 * The windows an activity shows, bottom to top. A dialog, a React Native
 * `Modal`, a bottom sheet or a menu is a window of its own: the activity's
 * window doesn't contain it, and there is no callback when one opens.
 *
 * Reading the process's window list for this is the approach of Square's
 * Curtains (Apache-2.0); this is our own, smaller implementation. Android 10
 * made the list public (`WindowInspector`); before that it is read by
 * reflection, and when that fails only the activity's window is seen.
 */
internal object AppWindows {
  /** The activity's window first, then the visible ones over it in the order they were added. */
  fun of(activity: Activity): List<AppWindow> {
    val decor = activity.window?.decorView ?: return emptyList()
    val over = runCatching {
      owned(
        base = decor,
        all = roots(),
        baseToken = activity.window.attributes?.token,
        tokenOf = { paramsOf(it)?.token },
        ownToken = { it.windowToken },
      ).filter(::isVisible)
    }.getOrDefault(emptyList())
    return listOf(AppWindow(decor, null)) + over.map { AppWindow(it, paramsOf(it)) }
  }

  /**
   * The windows that belong to [base]: a dialog carries its activity's token, a
   * popup the token of the window it was opened from (which may be a dialog).
   */
  fun <T : Any> owned(base: T, all: List<T>, baseToken: Any?, tokenOf: (T) -> Any?, ownToken: (T) -> Any?): List<T> {
    val family = mutableSetOf<Any>()
    baseToken?.let(family::add)
    ownToken(base)?.let(family::add)
    val out = mutableListOf<T>()
    for (window in all) {
      if (window === base) continue
      if ((tokenOf(window) ?: continue) !in family) continue
      out.add(window)
      ownToken(window)?.let(family::add)
    }
    return out
  }

  /** Whether the process shows anything: false in one woken for a broadcast or a job. */
  fun anyOpen(): Boolean = runCatching { roots().any { it.isShown } }.getOrDefault(false)

  /** The `Window` behind a root view; null for a popup, which has none. */
  fun windowOf(root: View): Window? = runCatching {
    decorWindow?.takeIf { it.declaringClass.isInstance(root) }?.get(root) as? Window
  }.getOrNull()

  private val decorWindow by lazy {
    runCatching {
      Class.forName("com.android.internal.policy.DecorView").getDeclaredField("mWindow").apply { isAccessible = true }
    }.getOrNull()
  }

  private fun paramsOf(root: View) = root.layoutParams as? WindowManager.LayoutParams

  private fun isVisible(root: View): Boolean {
    if (!root.isShown || root.windowVisibility != View.VISIBLE || root.width <= 0 || root.height <= 0) return false
    // Media windows lie under the one they belong to, which has a hole there.
    val type = paramsOf(root)?.type ?: return false
    return type != WindowManager.LayoutParams.TYPE_APPLICATION_MEDIA && type <= WindowManager.LayoutParams.LAST_SUB_WINDOW
  }

  private fun roots(): List<View> =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) WindowInspector.getGlobalWindowViews() else rootsByReflection()

  private fun rootsByReflection(): List<View> {
    val global = Class.forName("android.view.WindowManagerGlobal")
    val views = global.getDeclaredField("mViews").apply { isAccessible = true }
      .get(global.getMethod("getInstance").invoke(null))
    return when (views) {
      is List<*> -> views.filterIsInstance<View>()
      is Array<*> -> views.filterIsInstance<View>()
      else -> emptyList()
    }
  }
}
