package ai.replayops.sdk

import kotlin.math.abs

/** A rectangle in window coordinates. Not `android.graphics.Rect`, so the rules below run on the JVM. */
internal data class Box(val left: Int, val top: Int, val right: Int, val bottom: Int) {
  fun union(o: Box) = Box(minOf(left, o.left), minOf(top, o.top), maxOf(right, o.right), maxOf(bottom, o.bottom))
}

/**
 * Where every private view may still be visible in the window's last buffer.
 *
 * A copied frame shows the last frame the window drew, not the view tree as it
 * is now: a card field that left the tree a moment ago is still in the pixels
 * (0.6.0 masked the new screen over a picture of the old one, and card numbers
 * were readable). So a position is not forgotten when the view leaves or moves,
 * but when a later frame is known to have reached the window.
 *
 * Views are told apart by a key, never by how many there are: a login form with
 * two fields followed by a checkout with two fields is four places, not two.
 *
 * Main thread only.
 */
internal class MaskLedger {
  private class Spot(val box: Box, var lastDraw: Long)

  private val spots = LinkedHashMap<Long, MutableList<Spot>>()
  /** Frames drawn so far. */
  var drawn = 0L
    private set
  /** The newest frame known to be in the window. */
  private var committed = 0L
  private var pins = 0

  /** The last frame that showed a private view somewhere its position doesn't tell; 0 = none. */
  private var blindDraw = 0L

  /**
   * True while the window may still show such a frame. An animation that has
   * ended says nothing about the picture: its last step is in the window until
   * the next frame arrives (5 to 8 pixels of a card field stuck out).
   */
  val blind: Boolean get() = blindDraw > 0
  /** How many such frames were drawn in all: tells whether one came by during a copy. */
  var blindDraws = 0L
    private set

  val isEmpty: Boolean get() = spots.isEmpty() && !blind
  /** True while a capture is under way. */
  val pinned: Boolean get() = pins > 0

  /** The window draws a frame with the private views at [now]; returns its number. */
  fun drew(now: Map<Long, Box>, blind: Boolean = false): Long {
    drawn++
    if (blind) {
      blindDraw = drawn
      blindDraws++
    }
    note(now)
    return drawn
  }

  /** The tree as it stands between two frames. */
  fun look(now: Map<Long, Box>) = note(now)

  private fun note(now: Map<Long, Box>) {
    for ((key, box) in now) {
      val known = spots.getOrPut(key) { ArrayList(2) }
      val last = known.lastOrNull()
      if (last != null && last.box == box) {
        last.lastDraw = drawn
        continue
      }
      known.add(Spot(box, drawn))
      if (known.size > MAX_SPOTS) {
        val joined = Spot(known[0].box.union(known[1].box), maxOf(known[0].lastDraw, known[1].lastDraw))
        known.removeAt(0)
        known[0] = joined
      }
    }
  }

  /** Frame [number], or a later one, is in the window: what only older frames showed is gone. */
  fun commit(number: Long) {
    if (number > committed) committed = number
    // Nothing drawn since: that frame was the animation's last, and stands still.
    if (committed > blindDraw || (committed == blindDraw && drawn == blindDraw)) blindDraw = 0
    prune()
  }

  /** Nothing is forgotten until [unpin]: a copy is under way, and which frame it holds is not known. */
  fun pin() { pins++ }

  fun unpin() {
    if (pins > 0) pins--
    prune()
  }

  private fun prune() {
    if (pins > 0) return
    val each = spots.values.iterator()
    while (each.hasNext()) {
      val known = each.next()
      known.removeAll { it.lastDraw < committed }
      if (known.isEmpty()) each.remove()
    }
  }

  /**
   * What to cover. A view on the move is covered over the whole way it went and
   * a step further on every side: where in between the copy caught it is not known.
   */
  fun masks(): List<Box> = spots.values.map { known ->
    var box = known[0].box
    var dx = 0
    var dy = 0
    for (i in 1 until known.size) {
      val a = known[i - 1].box
      val b = known[i].box
      box = box.union(b)
      dx = maxOf(dx, abs(a.left - b.left), abs(a.right - b.right))
      dy = maxOf(dy, abs(a.top - b.top), abs(a.bottom - b.bottom))
    }
    Box(box.left - dx, box.top - dy, box.right + dx, box.bottom + dy)
  }

  private companion object {
    const val MAX_SPOTS = 32
  }
}
