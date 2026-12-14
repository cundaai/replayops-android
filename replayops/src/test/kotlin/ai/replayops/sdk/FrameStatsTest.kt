package ai.replayops.sdk

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FrameStatsTest {
  private val at60 = 1000.0 / 60

  @Test fun onTimeFramesAreNeitherSlowNorFrozen() {
    val s = FrameStats()
    repeat(60) { s.record(at60, at60) }
    assertEquals(60, s.total)
    assertEquals(0, s.slow)
    assertEquals(0.0, s.slowPercent, 0.0)
  }

  @Test fun aStutterIsSlowAndAFreezeIsFrozen() {
    val s = FrameStats()
    s.record(50.0, at60)
    s.record(900.0, at60)
    s.record(at60, at60)
    s.record(at60, at60)
    assertEquals(1, s.slow)
    assertEquals(1, s.frozen)
    assertEquals(50.0, s.slowPercent, 0.0)
  }

  @Test fun a120HzScreenIsJudgedAt120Hz() {
    val s = FrameStats()
    s.record(at60, 1000.0 / 120)
    assertEquals(1, s.slow)
  }

  @Test fun timeAwayIsNotAFrame() {
    val s = FrameStats()
    s.record(12_000.0, at60)
    assertEquals(0, s.total)
  }

  @Test fun theFpsWindowResets() {
    val s = FrameStats()
    repeat(10) { s.record(at60, at60) }
    assertEquals(10, s.takeWindow())
    assertEquals(0, s.takeWindow())
  }

  @Test fun launchTimeOnlyForAForegroundColdStart() {
    assertEquals(1250L, FrameStats.launchDurationMs(1000, 2250, foregroundLaunch = true))
    assertNull(FrameStats.launchDurationMs(1000, 2250, foregroundLaunch = false)) // started for a broadcast
    assertNull(FrameStats.launchDurationMs(1000, 45_000, foregroundLaunch = true))
    assertNull(FrameStats.launchDurationMs(null, 2250, foregroundLaunch = true)) // API < 24
  }
}
