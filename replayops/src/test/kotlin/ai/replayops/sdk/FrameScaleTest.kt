package ai.replayops.sdk

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The scale rule decides how a replay reads, and it is the single number that
 * frames, mask rectangles and touch positions all have to agree on. Getting it
 * wrong is not a crash — it is a stretched recording, or a touch ring drawn
 * where the user never pressed.
 */
class FrameScaleTest {
  @Test fun `one pixel per dp on a 3x phone`() {
    // 1080x2400 at density 3 is a 360x800 dp screen: the frame should be 360
    // wide, which is what the player draws at.
    val s = FrameScale.effective(configured = 1.0f, widthPx = 1080, heightPx = 2400, density = 3f, cap = 1200)
    assertEquals(1f / 3f, s, 0.0001f)
    assertEquals(360, (1080 * s).toInt())
  }

  @Test fun `density is honoured, so the same setting means the same detail`() {
    val threeX = FrameScale.effective(1.0f, 1080, 2400, 3f, 0)
    val twoX = FrameScale.effective(1.0f, 720, 1600, 2f, 0)
    assertEquals(360, (1080 * threeX).toInt())
    assertEquals(360, (720 * twoX).toInt())
  }

  @Test fun `a large screen is capped so frames stay affordable`() {
    // A 2560px-tall tablet at density 2 would otherwise encode 1280 tall.
    val s = FrameScale.effective(1.0f, 1600, 2560, 2f, 1200)
    assertEquals(1200, (2560 * s).toInt())
  }

  @Test fun `the cap never raises a scale the customer lowered`() {
    val s = FrameScale.effective(0.5f, 1080, 2400, 3f, 1200)
    assertEquals(0.5f / 3f, s, 0.0001f)
  }

  @Test fun `zero cap means no cap`() {
    assertEquals(1f / 3f, FrameScale.effective(1.0f, 4000, 4000, 3f, 0), 0.0001f)
  }

  @Test fun `a degenerate screen is not divided by`() {
    assertEquals(1f / 3f, FrameScale.effective(1.0f, 0, 0, 3f, 1200), 0.0001f)
  }

  @Test fun `density of zero falls back to the raw fraction`() {
    assertEquals(1.0f, FrameScale.effective(1.0f, 100, 100, 0f, 0), 0.0001f)
  }
}
