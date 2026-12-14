package ai.replayops.sdk

import org.junit.Assert.assertEquals
import org.junit.Test

class ThreadWatchdogTest {
  private var nowMs = 0L
  private val hangs = mutableListOf<Long>()
  private val watchdog = ThreadWatchdog(2_000, clock = { nowMs * 1_000_000 }) { hangs.add(it) }

  private fun beatAt(ms: Long) { nowMs = ms; watchdog.beat() }

  @Test fun steadyBeatsAreNotAHang() {
    for (t in 0L..10_000L step 250) beatAt(t)
    assertEquals(emptyList<Long>(), hangs)
  }

  @Test fun aLongGapIsReportedWithItsLengthWhenTheThreadRecovers() {
    beatAt(0); beatAt(250)
    beatAt(250 + 3_250) // blocked about 3 s
    assertEquals(listOf(3_000L), hangs)
  }

  @Test fun aGapJustUnderTheThresholdIsNot() {
    beatAt(0); beatAt(2_000)
    assertEquals(emptyList<Long>(), hangs)
  }

  @Test fun theBackgroundIsNotAHang() {
    beatAt(0)
    watchdog.pause()
    beatAt(60_000) // first beat after coming back
    beatAt(60_250)
    assertEquals(emptyList<Long>(), hangs)
  }

  @Test fun aFrozenProcessStartsTheCountOver() {
    beatAt(0)
    nowMs = 30_000; watchdog.processResumed()
    beatAt(30_200)
    assertEquals(emptyList<Long>(), hangs)
  }
}

class HangArbiterTest {
  private val later = mutableListOf<() -> Unit>()
  private val emitted = mutableListOf<Triple<String, Long, String>>()
  private val arbiter = HangArbiter(schedule = { _, block -> later.add(block) }) { t, ms, stack -> emitted.add(Triple(t, ms, stack)) }

  private fun settle() { later.toList().also { later.clear() }.forEach { it() } }

  @Test fun oneFreezeSeenByBothWatchdogsIsOneReportWithTheDartNameAndTheMainStack() {
    arbiter.submit("main thread", endMs = 10_000, durationMs = 3_000, stack = "at Looper")
    arbiter.submit("Dart UI isolate", endMs = 10_040, durationMs = 2_750, stack = "")
    settle()
    assertEquals(listOf(Triple("Dart UI isolate", 3_000L, "at Looper")), emitted)
  }

  @Test fun aMainThreadHangAloneKeepsItsName() {
    arbiter.submit("main thread", endMs = 10_000, durationMs = 3_000, stack = "at Foo")
    settle()
    assertEquals(listOf(Triple("main thread", 3_000L, "at Foo")), emitted)
  }

  @Test fun separateFreezesAreSeparateReports() {
    arbiter.submit("main thread", endMs = 10_000, durationMs = 3_000, stack = "at Foo")
    arbiter.submit("JS thread", endMs = 20_000, durationMs = 2_500, stack = "")
    settle()
    assertEquals(listOf("main thread", "JS thread"), emitted.map { it.first })
  }
}
