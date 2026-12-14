package ai.replayops.sdk

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The panel's input-masking choice, read from /v1/config. */
class RemotePolicyTest {
  @Test fun masksEverythingUntilThePanelAnswers() {
    val p = RemotePolicy()
    assertTrue(p.maskInputs(configured = false))
    assertTrue(p.maskInputs(configured = true))
  }

  @Test fun thePanelChoiceWinsOverTheCode() {
    val off = RemotePolicy().apply { apply("""{"maskInputs":false,"live":true}""") }
    assertFalse(off.maskInputs(configured = true))
    val on = RemotePolicy().apply { apply("""{"maskInputs":true}""") }
    assertTrue(on.maskInputs(configured = false))
  }

  @Test fun fallsBackToTheCodeWhenThePanelCannotBeRead() {
    val unreadable = RemotePolicy().apply { apply("not json") }
    assertFalse(unreadable.maskInputs(configured = false))
    assertTrue(unreadable.maskInputs(configured = true))
    val missing = RemotePolicy().apply { apply("""{"live":true}""") }
    assertFalse(missing.maskInputs(configured = false))
    val down = RemotePolicy().apply { markUnavailable() }
    assertFalse(down.maskInputs(configured = false))
  }
}
