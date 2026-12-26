package ai.replayops.sdk

import org.junit.Assert.assertEquals
import org.junit.Test

/** Which of the process's windows belong to the activity on screen. */
class AppWindowsTest {
  private class W(val name: String, val token: Any?, val own: Any?)

  private fun owned(base: W, all: List<W>, baseToken: Any?) =
    AppWindows.owned(base, all, baseToken, { it.token }, { it.own }).map { it.name }

  @Test
  fun dialogsAndTheirPopupsInTheOrderTheyOpened() {
    val app = "activity-token"
    val base = W("activity", app, "w1")
    val dialog = W("dialog", app, "w2")
    val menuInDialog = W("menu in dialog", "w2", "w3")
    val menu = W("menu", "w1", "w4")
    assertEquals(
      listOf("dialog", "menu in dialog", "menu"),
      owned(base, listOf(base, dialog, menuInDialog, menu), app),
    )
  }

  @Test
  fun anotherActivitysWindowsAreLeftOut() {
    val base = W("activity", "a", "w1")
    val other = W("other activity", "b", "w5")
    val otherDialog = W("its dialog", "b", "w6")
    val toast = W("toast", null, "w7")
    assertEquals(emptyList<String>(), owned(base, listOf(other, base, otherDialog, toast), "a"))
  }
}
