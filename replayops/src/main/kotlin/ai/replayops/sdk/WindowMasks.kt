package ai.replayops.sdk

import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.WeakHashMap

/** Which views count as private, as configured right now. */
internal data class MaskRules(val maskInputs: Boolean, val maskAllText: Boolean, val maskWebViews: Boolean)

/**
 * Follows the private views of one window (the activity's, a dialog's) through
 * every frame it draws, and keeps the [MaskLedger] of where they may be seen.
 *
 * Only observes: the listeners change nothing, and hold neither the window nor
 * its views (weak references), so a closed screen is freed as before.
 */
internal class WindowMasks(
  root: View,
  private val registry: PrivacyRegistry,
  private val rules: () -> MaskRules,
) {
  private val rootRef = WeakReference(root)
  private val handler = Handler(Looper.getMainLooper())
  private val ledger = MaskLedger()
  /** The private views of the last walk. */
  private val known: MutableSet<View> = Collections.newSetFromMap(WeakHashMap<View, Boolean>())
  /**
   * Private views that were there and are not any more, with when and where.
   * A transition takes a view out of the tree (or makes it GONE) and puts it
   * back into an overlay to fade or slide it out, so a view is not forgotten
   * the moment it leaves.
   */
  private class Gone(val since: Long, val box: Box?)
  private val gone = WeakHashMap<View, Gone>()
  private var lastDrawAt = 0L
  private var lastWalk = 0L
  private var walkPosted = false

  /**
   * True while a private view may be in the picture somewhere its position
   * doesn't tell: removed from the tree but still on its way out (a fragment's
   * exit animation), or moved by an old-style `Animation`, which changes the
   * pixels and not the view's position.
   */
  val untraceable: Boolean get() = ledger.blind || tracked().any { isLeaving(it) || isAnimated(it) }

  /**
   * True for up to [REMEMBER_MS] after a private view left while the window
   * keeps drawing: a transition may be showing a *picture* of it, which nothing
   * tells from any other image. Ends by itself, unlike [untraceable].
   */
  val settling: Boolean
    get() {
      val now = SystemClock.uptimeMillis()
      return now - lastDrawAt < STILL_MS && gone.values.any { now - it.since < REMEMBER_MS }
    }

  /** Frames drawn so far with a private view in such a place. */
  val blindDraws: Long get() = ledger.blindDraws

  private fun tracked(): List<View> = known.toList() + gone.keys

  private val onLayout = ViewTreeObserver.OnGlobalLayoutListener { runCatching { layoutChanged() } }
  private val onPreDraw = ViewTreeObserver.OnPreDrawListener { runCatching { aboutToDraw() }; true }
  private val onDraw = ViewTreeObserver.OnDrawListener { runCatching { drawing() } }

  init {
    root.viewTreeObserver.apply {
      addOnGlobalLayoutListener(onLayout)
      addOnPreDrawListener(onPreDraw)
      addOnDrawListener(onDraw)
    }
  }

  fun detach() {
    val observer = rootRef.get()?.viewTreeObserver?.takeIf { it.isAlive } ?: return
    runCatching {
      observer.removeOnGlobalLayoutListener(onLayout)
      observer.removeOnPreDrawListener(onPreDraw)
      observer.removeOnDrawListener(onDraw)
    }
  }

  fun pin() = ledger.pin()
  fun unpin() = ledger.unpin()
  /** What to cover; where a view was is covered too while the window is [settling]. */
  fun masks(): List<Box> {
    val now = SystemClock.uptimeMillis()
    val left = if (settling) gone.values.mapNotNull { g -> g.box?.takeIf { now - g.since < REMEMBER_MS } } else emptyList()
    return ledger.masks() + left
  }

  /** Finds the private views again and notes where they are. */
  fun refresh() {
    val root = rootRef.get() ?: return
    val now = SystemClock.uptimeMillis()
    lastWalk = now
    val found = registry.find(root, rules())
    val there = found.views.toSet()
    for (view in known) if (view !in there && view !in gone) gone[view] = Gone(now, boxes[view])
    gone.keys.removeAll(there)
    gone.entries.removeAll { (view, g) -> now - g.since > FORGET_MS && !isLeaving(view) }
    known.clear()
    known.addAll(there)
    // A Compose screen counts by its fields, not as a whole.
    for (view in there) if (!ComposeMasking.looksLikeComposeRoot(view)) registry.boxIn(view, root)?.let { boxes[view] = it }
    ledger.look(found.boxes)
  }

  /** Where each private view was last seen. */
  private val boxes = WeakHashMap<View, Box>()

  /**
   * Views come and go with a layout. Looking then, and not only when a frame is
   * taken, is what makes a field known that opens and closes between two frames.
   */
  private fun layoutChanged() {
    val wait = lastWalk + WALK_EVERY_MS - SystemClock.uptimeMillis()
    if (wait <= 0) return refresh()
    if (walkPosted) return
    walkPosted = true
    handler.postDelayed({ walkPosted = false; runCatching { refresh() } }, wait)
  }

  /** No private view, and none was here a moment ago: a screen like that costs nothing. */
  private val idle: Boolean get() = known.isEmpty() && gone.isEmpty() && ledger.isEmpty

  private fun drawing() {
    val root = rootRef.get() ?: return
    lastDrawAt = SystemClock.uptimeMillis()
    if (idle) return
    val views = tracked()
    val number = ledger.drew(
      registry.boxes(root, views, rules(), withCompose = ledger.pinned),
      blind = views.any { isLeaving(it) || isAnimated(it) },
    )
    // Before Android 10 the system doesn't say when a frame reached the window.
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) reached(number, UNCONFIRMED_MS)
  }

  private fun aboutToDraw() {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
    if (idle) return
    val observer = rootRef.get()?.viewTreeObserver ?: return
    // A draw another listener cancels carries this over to the next one, which
    // shows the same or newer content: the number still holds.
    val number = ledger.drawn + 1
    observer.registerFrameCommitCallback { handler.post { reached(number, GRACE_MS) } }
  }

  private var reachedNumber = 0L
  private var commitPosted = false

  /** One pending message at most, however many frames an animation draws. */
  private fun reached(number: Long, wait: Long) {
    reachedNumber = maxOf(reachedNumber, number)
    if (commitPosted) return
    commitPosted = true
    val upTo = reachedNumber
    handler.postDelayed({
      commitPosted = false
      ledger.commit(upTo)
      if (reachedNumber > upTo) reached(reachedNumber, wait)
    }, wait)
  }

  /** Removed from its parent, yet drawn until its animation ends. */
  private fun isLeaving(view: View): Boolean {
    if (!view.isAttachedToWindow) return false
    var v = view
    while (true) {
      if (v.visibility != View.VISIBLE) return false
      // A list keeps the rows it scrolled away attached but without a parent,
      // and doesn't draw them; only an animation keeps a removed view on screen.
      // (or a transition's overlay, a group outside the tree).
      val parent = v.parent ?: return v.animation != null || v.javaClass.name == OVERLAY
      if (parent !is ViewGroup) return false
      if (parent.indexOfChild(v) < 0) return true
      v = parent
    }
  }

  /** Set and not over: one that is about to start moves the very next frame. */
  private fun isAnimated(view: View): Boolean {
    if (!view.isAttachedToWindow || !view.isShown) return false
    var v: View? = view
    while (v != null) {
      if (v.animation?.hasEnded() == false) return true
      v = v.parent as? View
    }
    return false
  }

  private companion object {
    const val OVERLAY = "android.view.ViewOverlay\$OverlayViewGroup"
    const val WALK_EVERY_MS = 100L
    /** The renderer may drop a frame it was given and draw it a refresh or two later. */
    const val GRACE_MS = 100L
    const val UNCONFIRMED_MS = 500L
    /** Longer than the system's transitions (300 ms). */
    const val REMEMBER_MS = 500L
    const val STILL_MS = 100L
    /** When a view that left is dropped for good, unless it is still leaving. */
    const val FORGET_MS = 2_000L
  }
}
