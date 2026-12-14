package ai.replayops.sdk

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class OutboxTest {
  @get:Rule val tmp = TemporaryFolder()

  @Test fun batchesComeBackOldestFirst() {
    val box = Outbox(tmp.newFolder("o"))
    box.save("a"); Thread.sleep(2); box.save("b")
    assertEquals(listOf("a", "b"), box.list().map { it.readText() })
  }

  @Test fun aLongOfflineStretchKeepsTheNewest() {
    val box = Outbox(tmp.newFolder("o"), maxFiles = 3)
    for (i in 0 until 5) { box.save("$i"); Thread.sleep(2) }
    assertEquals(listOf("2", "3", "4"), box.list().map { it.readText() })
  }

  @Test fun aSentBatchIsRemoved() {
    val box = Outbox(tmp.newFolder("o"))
    box.remove(box.save("x")!!)
    assertTrue(box.list().isEmpty())
  }

  @Test fun onlyTransientFailuresAreRetried() {
    assertTrue(Transport.isRetriable(0, failed = true))
    assertTrue(Transport.isRetriable(503, failed = false))
    assertTrue(Transport.isRetriable(429, failed = false))
    assertFalse(Transport.isRetriable(401, failed = false))
    assertFalse(Transport.isRetriable(202, failed = false))
  }

  @Test fun aCrashStackKeepsItsCause() {
    val e = IllegalStateException("checkout failed", IllegalArgumentException("price < 0"))
    val stack = CrashStore.stackOf(e)
    assertTrue(stack.lines().first().startsWith("\tat ai.replayops.sdk.OutboxTest"))
    assertTrue(stack.contains("Caused by: java.lang.IllegalArgumentException: price < 0"))
  }
}

class OutboxBackoffTest {
  @get:Rule val tmp = TemporaryFolder()

  @Test fun aFailingBatchWaitsLongerEachTime() {
    var now = 1_000_000_000_000L
    val box = Outbox(tmp.newFolder("o"), clock = { now })
    val file = java.io.File(box.directory, "%013d-a.json".format(now)).apply { writeText("x") }
    assertEquals(listOf(file), box.due(10_000))
    box.failed(file)
    now += 5_000; assertTrue(box.due(10_000).isEmpty())          // within the first pause
    now += 5_000; assertEquals(listOf(file), box.due(10_000))    // 10 s later: due
    box.failed(file)
    now += 15_000; assertTrue(box.due(10_000).isEmpty())         // second pause is 20 s
    now += 5_000; assertEquals(listOf(file), box.due(10_000))
  }

  @Test fun aBatchOlderThanThreeDaysIsLetGo() {
    var now = 1_000_000_000_000L
    val box = Outbox(tmp.newFolder("o"), clock = { now })
    java.io.File(box.directory, "%013d-a.json".format(now)).writeText("x")
    now += 3 * 24 * 3_600_000L + 1
    assertTrue(box.due(10_000).isEmpty())
    assertTrue(box.list().isEmpty())
  }
}
