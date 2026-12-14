package ai.replayops.sdk

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The operator's chat during Live: read from the socket, kept short on screen. */
class LiveChatTest {
  @Test fun readsTheOperatorsMessageAndNothingElse() {
    assertEquals("Tap Pay once more?", chatText(JSONObject("""{"t":"chat","text":"Tap Pay once more?"}""")))
    assertNull(chatText(JSONObject("""{"t":"chat","text":""}""")))
    assertNull(chatText(JSONObject("""{"t":"control-cmd","cmd":{}}""")))
    assertNull(chatText(JSONObject("""{"t":"watch","on":true}""")))
  }

  @Test fun thePanelKeepsTheLatestLines() {
    repeat(10) { LiveChatPanel.append(it % 2 == 0, "line $it") }
    val lines = LiveChatPanel.lines()
    assertEquals(LiveChatPanel.MAX_LINES, lines.size)
    assertEquals(false to "line 9", lines.last())
  }
}
