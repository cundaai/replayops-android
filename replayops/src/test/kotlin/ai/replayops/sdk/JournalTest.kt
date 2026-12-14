package ai.replayops.sdk

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class JournalTest {
  @get:Rule val tmp = TemporaryFolder()

  private fun event(n: Int) = JSONObject().put("type", 8).put("timestamp", 1000L + n).put("data", JSONObject().put("n", n)).toString()

  @Test fun aBatchCutButNotYetSafeIsStillRecovered() {
    val dir = tmp.newFolder("j")
    val journal = Journal(dir, pid = 111)
    journal.context = JSONObject().put("sessionId", "s1").put("screen", "Cart")
    journal.append(event(1))
    journal.append(event(2))
    journal.cut(nextSeq = 1) // batch 0 is in flight
    journal.append(event(3))
    journal.awaitIdle(2_000)

    // The process dies here: neither batch was confirmed.
    val orphans = Journal.takeOrphans(dir, ownPid = 222) { false }
    assertEquals(2, orphans.size)
    assertEquals(listOf(0, 1), orphans.map { it.context.getInt("seq") })
    assertEquals("s1", orphans[0].context.getString("sessionId"))
    assertEquals(listOf(1, 2), orphans[0].events.map { it.getJSONObject("data").getInt("n") })
    assertEquals(listOf(3), orphans[1].events.map { it.getJSONObject("data").getInt("n") })
    assertTrue(dir.listFiles()!!.isEmpty())
  }

  @Test fun aDeliveredBatchLeavesNothingBehind() {
    val dir = tmp.newFolder("j")
    val journal = Journal(dir, pid = 111)
    journal.context = JSONObject().put("sessionId", "s1")
    journal.append(event(1))
    journal.cut(nextSeq = 1)
    journal.release(0)
    journal.awaitIdle(2_000)
    assertTrue(Journal.takeOrphans(dir, ownPid = 222) { false }.isEmpty())
  }

  @Test fun aRunningProcessKeepsItsJournal() {
    val dir = tmp.newFolder("j")
    val journal = Journal(dir, pid = 111)
    journal.context = JSONObject().put("sessionId", "s1")
    journal.append(event(1))
    journal.awaitIdle(2_000)
    assertTrue(Journal.takeOrphans(dir, ownPid = 111) { false }.isEmpty())
    assertTrue(Journal.takeOrphans(dir, ownPid = 222) { it == 111 }.isEmpty())
    assertEquals(1, Journal.takeOrphans(dir, ownPid = 222) { false }.size)
  }

  @Test fun aTornLastLineIsSkipped() {
    val dir = tmp.newFolder("j")
    val journal = Journal(dir, pid = 111)
    journal.context = JSONObject().put("sessionId", "s1")
    journal.append(event(1))
    journal.awaitIdle(2_000)
    journal.segment(0).appendText("{\"type\":7,\"timest")
    val orphan = Journal.takeOrphans(dir, ownPid = 222) { false }.single()
    assertEquals(1, orphan.events.size)
  }

  @Test fun optOutRemovesTheSegments() {
    val dir = tmp.newFolder("j")
    val journal = Journal(dir, pid = 111)
    journal.context = JSONObject().put("sessionId", "s1")
    journal.append(event(1))
    journal.awaitIdle(2_000)
    journal.discard()
    assertTrue(dir.listFiles()!!.isEmpty())
  }
}
