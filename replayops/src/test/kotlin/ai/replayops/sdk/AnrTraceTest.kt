package ai.replayops.sdk

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AnrTraceTest {
  private val trace = """
    ----- pid 4242 at 2026-12-11 09:41:02.123 -----
    Cmd line: com.example.app

    "Signal Catcher" daemon prio=10 tid=5 Runnable
      | group="system" sCount=0
      at java.lang.Object.wait(Native method)

    "main" prio=5 tid=1 Blocked
      | group="main" sCount=1 ucsCount=0 flags=1 obj=0x72a1f0b8 self=0xb400007
      | sysTid=4242 nice=-10 cgrp=top-app sched=0/0 handle=0x7f8
      at com.example.app.CartRepository.load(CartRepository.kt:42)
      - waiting to lock <0x0a1b2c3d> (a java.lang.Object) held by thread 17
      at com.example.app.CartActivity.onResume(CartActivity.kt:30)
      at android.app.Activity.performResume(Activity.java:8422)

    "OkHttp Dispatcher" prio=5 tid=17 Sleeping
      at java.lang.Thread.sleep(Native method)
  """.trimIndent()

  @Test fun keepsOnlyTheMainThreadsFrames() {
    assertEquals(
      listOf(
        "at com.example.app.CartRepository.load(CartRepository.kt:42)",
        "- waiting to lock <0x0a1b2c3d> (a java.lang.Object) held by thread 17",
        "at com.example.app.CartActivity.onResume(CartActivity.kt:30)",
        "at android.app.Activity.performResume(Activity.java:8422)",
      ),
      AnrTrace.mainThreadStack(trace).lines(),
    )
  }

  @Test fun saysWhatStateTheMainThreadWasIn() {
    assertEquals("Blocked", AnrTrace.mainThreadState(trace))
  }

  @Test fun aTraceWithoutAMainThreadGivesNothing() {
    assertEquals("", AnrTrace.mainThreadStack("\"worker\" prio=5\n  at a.b(C.kt:1)"))
  }

  /** 45 system frames on top of the app's own: the report had no line of the app. */
  @Test
  fun theAppsFramesSurviveALongNativeStack() {
    val trace = buildString {
      append("\"main\" prio=5 tid=1 Native\n")
      repeat(45) { append("  native: #%02d pc 0001 /system/lib64/libart.so\n".format(it)) }
      append("  at com.shop.PricingEngine.total(PricingEngine.kt:41)\n  - locked <0x01> (a java.lang.Object)\n")
      append("  at android.os.Looper.loop(Looper.java:294)\n\n")
    }
    val stack = AnrTrace.mainThreadStack(trace).lines()
    assertTrue(stack.any { it.contains("PricingEngine.kt:41") })
    assertTrue(stack.last().contains("Looper"))
    assertTrue(stack.first().startsWith("native: #00") && stack.size <= 40)
  }
}
