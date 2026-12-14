package ai.replayops.sdk

/**
 * How large a captured frame should be, and therefore the coordinate space the
 * whole recording speaks.
 *
 * A pure rule, deliberately kept out of the Android-only capturer: it decides
 * how a replay reads, and getting it wrong produces no crash — just a recording
 * whose text cannot be made out. Here it can be tested on the JVM.
 *
 * `configured` is a fraction of the screen's **density-independent pixels**,
 * matching the iOS SDK where 1.0 means one pixel per logical point. That is
 * what the player draws at, so the frame lands on its canvas without being
 * resampled. Working in raw device pixels instead would make the same number
 * mean three times the detail on a 3× phone as on a 1× one.
 */
internal object FrameScale {

  /**
   * The factor to multiply raw device pixels by, so a [widthPx]×[heightPx]
   * screen at [density] becomes the frame the player expects.
   *
   * [cap] limits the longest edge in pixels; it can only lower the result. A
   * cap of zero, or a degenerate screen, means no cap.
   */
  fun effective(configured: Float, widthPx: Int, heightPx: Int, density: Float, cap: Int): Float {
    val base = if (density > 0f) configured / density else configured
    val longest = maxOf(widthPx, heightPx)
    if (longest <= 0 || cap <= 0) return base
    return minOf(base, cap.toFloat() / longest)
  }
}
