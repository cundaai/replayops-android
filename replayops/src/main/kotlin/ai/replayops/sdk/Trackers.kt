package ai.replayops.sdk

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import android.view.Window
import android.widget.TextView
import java.lang.ref.WeakReference

/**
 * Follows the app: which activity is in front, and every touch it receives.
 *
 * Touches are read by wrapping the window's callback rather than attaching
 * listeners, so one hook sees the whole app — Views, Compose (which delivers
 * touches through the same window) and third-party screens alike — without the
 * host app wiring anything up.
 */
internal class AppTracker(
  private val onScreen: (String) -> Unit,
  private val onTouch: (InteractionKind, Float, Float, Float?, Float?, String?) -> Unit,
  private val onForeground: () -> Unit,
  private val onBackground: () -> Unit,
  private val onFirstDraw: (Activity) -> Unit = {},
  /** A text field gained focus (never what is typed); its id or class. */
  private val onFieldFocus: (String?) -> Unit = {},
  /** The user went back: the back key, or an activity finishing. */
  private val onBack: () -> Unit = {},
) : Application.ActivityLifecycleCallbacks {

  private var firstDrawSeen = false

  private var currentRef: WeakReference<Activity>? = null
  private var startedCount = 0
  val current: Activity? get() = currentRef?.get()

  override fun onActivityResumed(activity: Activity) {
    currentRef = WeakReference(activity)
    wrapWindowCallback(activity.window)
    watchFocus(activity)
    onScreen(screenName(activity))
    if (!firstDrawSeen) watchFirstDraw(activity)
  }

  /**
   * Takes over an activity that was already in front when recording started:
   * a React Native or Flutter app calls `start` from JavaScript or Dart, after
   * its one activity resumed, so the lifecycle callback that wraps the window
   * and names the screen has already gone by. Launch time can't be measured
   * then (the first frame is long drawn).
   */
  fun adopt(activity: Activity) {
    if (currentRef?.get() === activity) return
    firstDrawSeen = true
    startedCount = maxOf(startedCount, 1)
    onActivityResumed(activity)
  }

  /** The first frame of the first activity: where a cold launch ends. */
  private fun watchFirstDraw(activity: Activity) {
    firstDrawSeen = true
    val decor = activity.window?.decorView ?: return
    val handler = android.os.Handler(android.os.Looper.getMainLooper())
    val listener = object : android.view.ViewTreeObserver.OnDrawListener {
      var done = false
      override fun onDraw() {
        if (done) return
        done = true
        handler.postAtFrontOfQueue {
          onFirstDraw(activity)
          decor.viewTreeObserver.removeOnDrawListener(this)
        }
      }
    }
    decor.viewTreeObserver.addOnDrawListener(listener)
  }

  override fun onActivityStarted(activity: Activity) {
    if (startedCount == 0) onForeground()
    startedCount++
  }

  override fun onActivityStopped(activity: Activity) {
    startedCount--
    if (startedCount <= 0) onBackground()
  }

  override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
  override fun onActivityPaused(activity: Activity) {
    // Finishing is leaving the screen backwards: the back key, the toolbar's
    // up arrow, or the app's own finish() after a cancel.
    if (activity.isFinishing) onBack()
  }

  /**
   * Text fields gaining focus, for spotting forms left unfinished. Works for
   * EditText and for Compose (its view reports a text editor while a field is
   * focused). Only that a field was focused is recorded, never its content.
   */
  private fun watchFocus(activity: Activity) {
    val decor = activity.window?.decorView ?: return
    if (decor.getTag(FOCUS_TAG) != null) return
    decor.setTag(FOCUS_TAG, true)
    decor.viewTreeObserver.addOnGlobalFocusChangeListener { _, newFocus ->
      if (newFocus != null && runCatching { newFocus.onCheckIsTextEditor() }.getOrDefault(false)) {
        onFieldFocus(
          runCatching { newFocus.resources.getResourceEntryName(newFocus.id) }.getOrNull()
            ?: newFocus::class.java.simpleName,
        )
      }
    }
  }
  override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
  override fun onActivityDestroyed(activity: Activity) {}

  /** Activity class name, minus the noise every Android app repeats. */
  private fun screenName(activity: Activity): String =
    activity::class.java.simpleName.removeSuffix("Activity").ifEmpty { activity::class.java.simpleName }

  private fun wrapWindowCallback(window: Window) {
    val existing = window.callback
    if (existing is TouchObservingCallback) return
    window.callback = TouchObservingCallback(existing, onTouch, onBack)
  }

  private companion object {
    /** Any id unique to this SDK; tags a decor view whose focus is already watched. */
    val FOCUS_TAG = "ai.replayops.focus".hashCode()
  }
}

/**
 * `ReplayOps.pauseTouchTracking()`. Global rather than per recording, so a PIN
 * screen that pauses before a recording starts stays paused when it does.
 */
internal object TouchPause {
  @Volatile var paused = false
}

/**
 * Decides per gesture: one that began or ends while paused is dropped whole,
 * because half of a gesture still says where the finger was (the PIN key).
 */
internal class GestureGate {
  private var dropped = false

  fun down() { dropped = TouchPause.paused }

  /** True when the gesture that just ended may be recorded. */
  fun up(): Boolean {
    val record = !dropped && !TouchPause.paused
    dropped = false
    return record
  }
}

/**
 * Delegates everything to the app's own window callback and only *observes* the
 * touch stream on the way through — the app's behaviour must not change because
 * it is being recorded.
 */
internal class TouchObservingCallback(
  private val delegate: Window.Callback,
  private val onTouch: (InteractionKind, Float, Float, Float?, Float?, String?) -> Unit,
  private val onBack: () -> Unit = {},
) : Window.Callback by delegate {

  override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
    if (event.keyCode == android.view.KeyEvent.KEYCODE_BACK && event.action == android.view.KeyEvent.ACTION_UP) onBack()
    return delegate.dispatchKeyEvent(event)
  }

  private var downX = 0f
  private var downY = 0f
  private var downAt = 0L
  private val gate = GestureGate()

  override fun dispatchTouchEvent(event: MotionEvent): Boolean {
    when (event.actionMasked) {
      MotionEvent.ACTION_DOWN -> {
        downX = event.x
        downY = event.y
        downAt = event.eventTime
        gate.down()
      }
      MotionEvent.ACTION_UP -> if (gate.up()) {
        val kind = TouchClassifier.classify(
          dx = (event.x - downX).toDouble(),
          dy = (event.y - downY).toDouble(),
          durationMs = event.eventTime - downAt,
          tapCount = 1,
        )
        val dragged = kind == InteractionKind.SCROLL || kind == InteractionKind.SWIPE
        onTouch(
          kind,
          if (dragged) downX else event.x,
          if (dragged) downY else event.y,
          if (dragged) event.x else null,
          if (dragged) event.y else null,
          describeTarget(event),
        )
      }
    }
    return delegate.dispatchTouchEvent(event)
  }

  /**
   * What was touched. This is the native stand-in for a DOM selector: it is
   * what tells a dead tap (nothing happened) from a live one.
   */
  private fun describeTarget(event: MotionEvent): String? {
    val root = (delegate as? Activity)?.window?.decorView ?: return null
    val hit = findDeepest(root, event.rawX, event.rawY) ?: return null
    hit.contentDescription?.takeIf { it.isNotEmpty() }?.let { return it.toString() }
    runCatching { hit.resources.getResourceEntryName(hit.id) }.getOrNull()?.let { return it }
    if (hit is TextView && !hit.text.isNullOrEmpty()) return hit::class.java.simpleName
    return hit::class.java.simpleName
  }

  private fun findDeepest(view: View, x: Float, y: Float): View? {
    val loc = IntArray(2).also { view.getLocationOnScreen(it) }
    val inside = x >= loc[0] && x <= loc[0] + view.width && y >= loc[1] && y <= loc[1] + view.height
    if (!inside || view.visibility != View.VISIBLE) return null
    if (view is android.view.ViewGroup) {
      for (i in view.childCount - 1 downTo 0) {
        findDeepest(view.getChildAt(i), x, y)?.let { return it }
      }
    }
    return view
  }
}
