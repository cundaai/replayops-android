package ai.replayops.sdk

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** PIN and OTP screens: while paused, no gesture is recorded, not even half of one. */
class TouchPauseTest {
  @After fun resume() = ReplayOps.resumeTouchTracking()

  @Test
  fun gesturesAreRecordedUntilPaused() {
    val gate = GestureGate()
    gate.down(); assertTrue(gate.up())
    ReplayOps.pauseTouchTracking()
    gate.down(); assertFalse(gate.up())
    ReplayOps.resumeTouchTracking()
    gate.down(); assertTrue(gate.up())
  }

  @Test
  fun aGestureThatBeganWhilePausedIsDroppedAfterResuming() {
    val gate = GestureGate()
    ReplayOps.pauseTouchTracking()
    gate.down()
    ReplayOps.resumeTouchTracking()
    assertFalse("its start point is the PIN key", gate.up())
    gate.down(); assertTrue(gate.up())
  }

  @Test
  fun aGestureThatEndsWhilePausedIsDropped() {
    val gate = GestureGate()
    gate.down()
    ReplayOps.pauseTouchTracking()
    assertFalse(gate.up())
  }

  @Test
  fun thePauseOutlivesRecordings() {
    assertFalse(ReplayOps.isTouchTrackingPaused)
    ReplayOps.pauseTouchTracking()
    ReplayOps.stop() // nothing recording: no-op, the pause stays
    assertTrue(ReplayOps.isTouchTrackingPaused)
    assertEquals(true, TouchPause.paused)
  }
}
