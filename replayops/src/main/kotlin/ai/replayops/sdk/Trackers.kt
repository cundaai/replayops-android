package ai.replayops.sdk

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import android.view.Window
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
  private val onBack: (BackGate.By) -> Unit = {},
  /** Names what a finger touched; null when the SDK can't see it (Flutter). */
  private val names: TouchNames? = null,
  /** A window of the app came into view: the activity's, a dialog's. */
  private val onWindow: (View) -> Unit = {},
  /** The first activity of the process is on its way. */
  private val onFirstActivity: () -> Unit = {},
) : Application.ActivityLifecycleCallbacks {

  private var firstDrawSeen = false

  private var currentRef: WeakReference<Activity>? = null
  private var startedCount = 0
  val current: Activity? get() = currentRef?.get()
  private val screens = ScreenNames<Activity>()
  private val handler = android.os.Handler(android.os.Looper.getMainLooper())
  private var stopped = false

  override fun onActivityResumed(activity: Activity) {
    onFirstActivity()
    comeToFront(activity)
    onScreen(screens.nameOf(activity) ?: screenName(activity))
    if (!firstDrawSeen) watchFirstDraw(activity)
  }

  private fun comeToFront(activity: Activity) {
    currentRef = WeakReference(activity)
    screens.front(activity)
    watchWindows()
  }

  /** The app named the screen itself: the name stays with the activity on screen. */
  fun named(name: String) = screens.give(name)

  /** True while an adopted activity waits for the app to name its screen. */
  var awaitingName = false
    private set

  fun stop() {
    stopped = true
    handler.removeCallbacksAndMessages(null)
  }

  /**
   * Hooks the touches and field focus of every window the activity shows. Asked
   * before each frame and when a window's focus changes, since nothing announces
   * a dialog; one already hooked is left alone.
   */
  fun watchWindows() {
    val activity = current ?: return
    val decor = activity.window?.decorView ?: return
    hook(activity.window, decor, decor)
    if (names == null) return // the engine's frames don't show other windows
    for (over in AppWindows.of(activity).drop(1)) hook(AppWindows.windowOf(over.root), over.root, decor)
  }

  private fun hook(window: Window?, root: View, origin: View) {
    window?.let { wrapWindowCallback(it, root, origin) }
    watchFocus(root)
    onWindow(root)
  }

  /**
   * Takes over an activity that was already in front when recording started:
   * a React Native or Flutter app calls `start` from JavaScript or Dart, after
   * its one activity resumed, so the lifecycle callback that wraps the window
   * and names the screen has already gone by. Launch time can't be measured
   * then (the first frame is long drawn).
   *
   * Such an app has one activity and names its screens itself, usually within
   * milliseconds. "Main" is reported only when no name came: it used to be the
   * first step of every journey.
   */
  fun adopt(activity: Activity) {
    if (currentRef?.get() === activity) return
    firstDrawSeen = true
    startedCount = maxOf(startedCount, 1)
    comeToFront(activity)
    screens.nameOf(activity)?.let { return onScreen(it) }
    awaitingName = true
    handler.postDelayed({
      awaitingName = false
      if (!stopped && current === activity && screens.nameOf(activity) == null) onScreen(screenName(activity))
    }, NAME_WAIT_MS)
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
    onFirstActivity()
    screens.front(activity)
    if (startedCount == 0) onForeground()
    startedCount++
  }

  override fun onActivityStopped(activity: Activity) {
    startedCount--
    if (startedCount <= 0) onBackground()
  }

  override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
    onFirstActivity()
    screens.front(activity)
  }
  override fun onActivityPaused(activity: Activity) {
    // Finishing is leaving the screen backwards: the back key, the toolbar's
    // up arrow, or the app's own finish() after a cancel.
    if (activity.isFinishing) onBack(BackGate.By.LEAVING)
  }

  /**
   * Text fields gaining focus, for spotting forms left unfinished. Works for
   * EditText and for Compose (its view reports a text editor while a field is
   * focused). Only that a field was focused is recorded, never its content.
   */
  private fun watchFocus(decor: View) {
    if (decor.getTag(FOCUS_TAG) != null) return
    decor.setTag(FOCUS_TAG, true)
    decor.viewTreeObserver.addOnGlobalFocusChangeListener { _, newFocus ->
      if (newFocus != null && runCatching { newFocus.onCheckIsTextEditor() }.getOrDefault(false)) {
        onFieldFocus(names?.ofField(newFocus) ?: newFocus::class.java.simpleName)
      }
    }
  }
  override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
  override fun onActivityDestroyed(activity: Activity) {}

  /** Activity class name, minus the noise every Android app repeats. */
  private fun screenName(activity: Activity): String =
    activity::class.java.simpleName.removeSuffix("Activity").ifEmpty { activity::class.java.simpleName }

  private fun wrapWindowCallback(window: Window, root: View, origin: View) {
    val existing = window.callback ?: return
    // Left by an earlier recording (stop, then start): it reports to this one now.
    val ours = existing as? TouchObservingCallback
      ?: TouchObservingCallback(existing, root, origin).also { window.callback = it }
    ours.onTouch = onTouch
    ours.onBack = { onBack(BackGate.By.KEY) }
    ours.onFocus = { watchWindows() }
    ours.names = names
  }

  private companion object {
    const val NAME_WAIT_MS = 1_000L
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
  root: View,
  /** The activity's own root: touches in a dialog are reported in its space. */
  origin: View,
) : Window.Callback by delegate {
  private val rootRef = WeakReference(root)
  private val originRef = WeakReference(origin)
  var onTouch: (InteractionKind, Float, Float, Float?, Float?, String?) -> Unit = { _, _, _, _, _, _ -> }
  var onBack: () -> Unit = {}
  var onFocus: () -> Unit = {}
  var names: TouchNames? = null

  override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
    if (event.keyCode == android.view.KeyEvent.KEYCODE_BACK && event.action == android.view.KeyEvent.ACTION_UP) onBack()
    return delegate.dispatchKeyEvent(event)
  }

  /** A dialog that opens takes the focus from the window below it. */
  override fun onWindowFocusChanged(hasFocus: Boolean) {
    delegate.onWindowFocusChanged(hasFocus)
    runCatching { onFocus() }
  }

  // Kotlin's `by` passes on abstract methods only; these two have a default in
  // the interface, and the app's own would never be called.
  @android.annotation.TargetApi(24)
  override fun onProvideKeyboardShortcuts(data: MutableList<android.view.KeyboardShortcutGroup>?, menu: android.view.Menu?, deviceId: Int) =
    delegate.onProvideKeyboardShortcuts(data, menu, deviceId)

  @android.annotation.TargetApi(26)
  override fun onPointerCaptureChanged(hasCapture: Boolean) = delegate.onPointerCaptureChanged(hasCapture)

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
        val (dx, dy) = offset()
        onTouch(
          kind,
          dx + if (dragged) downX else event.x,
          dy + if (dragged) downY else event.y,
          if (dragged) dx + event.x else null,
          if (dragged) dy + event.y else null,
          rootRef.get()?.let { root -> runCatching { names?.at(root, event.rawX, event.rawY) }.getOrNull() },
        )
      }
    }
    return delegate.dispatchTouchEvent(event)
  }

  /** Where this window lies in the activity's: zero for the activity itself. */
  private fun offset(): Pair<Float, Float> {
    val root = rootRef.get()
    val origin = originRef.get()
    if (root == null || origin == null || root === origin) return 0f to 0f
    val a = IntArray(2).also { root.getLocationOnScreen(it) }
    val b = IntArray(2).also { origin.getLocationOnScreen(it) }
    return (a[0] - b[0]).toFloat() to (a[1] - b[1]).toFloat()
  }
}

/**
 * The name the app gave a screen (`setScreen`) stays with the activity that was
 * in front: an app with one activity came back from the background as "Main",
 * the activity's own name, until the next navigation.
 */
internal class ScreenNames<A : Any> {
  private val given = java.util.WeakHashMap<A, String>()
  private var front: WeakReference<A>? = null
  /** Given before there was an activity to keep it for. */
  private var early: String? = null

  /** [screen] was created, started or resumed: names given from now on are its own. */
  fun front(screen: A) {
    front = WeakReference(screen)
    early?.let { given[screen] = it }
    early = null
  }

  fun give(name: String) {
    val screen = front?.get()
    if (screen == null) early = name else given[screen] = name
  }

  fun nameOf(screen: A): String? = given[screen]
}

/**
 * One press of the back key is one step back. The key is seen first; the
 * activity finishing, or Flutter's navigator popping a page, is its effect.
 */
internal class BackGate {
  enum class By { KEY, LEAVING }

  private var keyAt = Long.MIN_VALUE

  fun record(by: By, now: Long): Boolean {
    if (by == By.KEY) { keyAt = now; return true }
    val effect = keyAt != Long.MIN_VALUE && now - keyAt <= EFFECT_MS
    keyAt = Long.MIN_VALUE
    return !effect
  }

  private companion object {
    const val EFFECT_MS = 1_000L
  }
}
