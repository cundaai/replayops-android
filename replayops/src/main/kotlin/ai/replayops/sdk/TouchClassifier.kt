package ai.replayops.sdk

import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Decides what a finger did, from the geometry of the gesture alone.
 *
 * Free of Android types so the rule is unit-testable on the JVM: the touch
 * listener that feeds it has no logic in it. Deliberately identical to the iOS
 * classifier — the same gesture must read the same way on both platforms, or
 * the analytics built on top of it aren't comparable.
 */
object TouchClassifier {
  /** A drag shorter than this (in pixels) is a tap that wobbled, not a scroll. */
  const val MOVE_THRESHOLD = 24.0
  /** Held longer than this without moving is a long press. */
  const val LONG_PRESS_MS = 500L

  fun classify(dx: Double, dy: Double, durationMs: Long, tapCount: Int): InteractionKind {
    val distance = sqrt(dx * dx + dy * dy)
    if (distance > MOVE_THRESHOLD) {
      // Vertical drags are almost always scrolling a list; horizontal ones are
      // navigation. Both matter, and they read differently in a replay.
      return if (abs(dy) > abs(dx)) InteractionKind.SCROLL else InteractionKind.SWIPE
    }
    if (durationMs > LONG_PRESS_MS) return InteractionKind.LONG_PRESS
    return if (tapCount >= 2) InteractionKind.DOUBLE_TAP else InteractionKind.TAP
  }
}
