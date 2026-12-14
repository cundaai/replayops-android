package ai.replayops.sdk;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.Collections;
import org.junit.Test;

/**
 * The SDK as a Java app sees it: a config from the three required values with
 * setters for the rest, and static calls without Kotlin's companion syntax.
 * Compiling this file is most of the test.
 */
public class JavaInteropTest {
  @Test
  public void configFromJavaKeepsKotlinDefaults() {
    ReplayOpsConfig config = new ReplayOpsConfig("p", "ro_live_k", "https://replayops.ai");
    ReplayOpsConfig kotlin = new ReplayOpsConfig("p", "ro_live_k", "https://replayops.ai", 1.0);
    assertEquals(kotlin, config);
    assertTrue(config.getMaskInputs());
    assertEquals(400L, config.getMinFrameIntervalMs());

    config.setMaskAllText(true);
    config.setSamplingRate(0.25);
    config.setEnvironment("staging");
    assertTrue(config.getMaskAllText());
    assertEquals(0.25, config.getSamplingRate(), 0.0);
  }

  @Test
  public void staticCallsWorkBeforeStart() {
    ReplayOps.log("hello");
    ReplayOps.log("careful", "warn");
    ReplayOps.track("checkout");
    ReplayOps.track("checkout", Collections.<String, Object>singletonMap("step", 2));
    ReplayOps.identify("u1");
    ReplayOps.setScreen("Cart");
    ReplayOps.captureError(new IllegalStateException("caught"));
    ReplayOps.captureError(new IllegalStateException("caught"), "while paying");
    assertNull(ReplayOps.getSessionId());
  }

  @Test
  public void touchTrackingPausesFromJava() {
    ReplayOps.pauseTouchTracking();
    assertTrue(ReplayOps.isTouchTrackingPaused());
    ReplayOps.resumeTouchTracking();
    assertFalse(ReplayOps.isTouchTrackingPaused());
  }
}
