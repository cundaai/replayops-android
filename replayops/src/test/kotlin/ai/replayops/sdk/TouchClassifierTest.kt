package ai.replayops.sdk

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The rule that turns finger geometry into something a reviewer sees on the
 * timeline, and the one place iOS and Android must agree: the same gesture has
 * to read the same way, or cross-platform analytics compare different things.
 */
class TouchClassifierTest {
  @Test fun `short quick touch is a tap`() {
    assertEquals(InteractionKind.TAP, TouchClassifier.classify(4.0, 6.0, 80, 1))
  }

  @Test fun `wobble within the threshold is still a tap`() {
    // A finger never lands perfectly still; drift must not become a scroll.
    assertEquals(InteractionKind.TAP, TouchClassifier.classify(14.0, 16.0, 100, 1))
  }

  @Test fun `second tap is a double tap`() {
    assertEquals(InteractionKind.DOUBLE_TAP, TouchClassifier.classify(0.0, 0.0, 100, 2))
  }

  @Test fun `held in place is a long press`() {
    assertEquals(InteractionKind.LONG_PRESS, TouchClassifier.classify(2.0, 2.0, 900, 1))
  }

  @Test fun `vertical drag is a scroll`() {
    assertEquals(InteractionKind.SCROLL, TouchClassifier.classify(8.0, -320.0, 300, 1))
  }

  @Test fun `horizontal drag is a swipe`() {
    assertEquals(InteractionKind.SWIPE, TouchClassifier.classify(400.0, 20.0, 300, 1))
  }

  @Test fun `a long hold that moves is still a drag`() {
    assertEquals(InteractionKind.SCROLL, TouchClassifier.classify(0.0, 240.0, 1400, 1))
  }
}

/** Screens travel as URLs so the server needs no mobile special case. */
class ScreenUrlTest {
  @Test fun `screen becomes an app url`() {
    assertEquals("app://CheckoutScreen", EventBatch.screenUrl("CheckoutScreen"))
  }

  @Test fun `spaces and slashes are encoded`() {
    assertEquals("app://Order%20Detail", EventBatch.screenUrl("Order Detail"))
  }
}
