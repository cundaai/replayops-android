package ai.replayops.sdk

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** The SDK's own traffic stays out of the app's network log, and no recorded URL carries a `key`. */
class NetworkCaptureTest {
  private val recorded = mutableListOf<String>()

  @Before
  fun setUp() {
    NetworkCapture.onRequest = { _, url, _, _, _ -> recorded += url }
    NetworkCapture.ownEndpoint = "https://replayops.example"
  }

  @After
  fun tearDown() {
    NetworkCapture.onRequest = null
    NetworkCapture.ownEndpoint = null
  }

  @Test
  fun appRequestsAreRecorded() {
    NetworkCapture.record("GET", "https://api.shop.example/cart?id=4", 200, 12)
    NetworkCapture.record("GET", "http://10.0.2.2:8080/health", 200, 3)
    assertEquals(listOf("https://api.shop.example/cart?id=4", "http://10.0.2.2:8080/health"), recorded)
  }

  @Test
  fun theSdksOwnTrafficIsNot() {
    assertTrue(NetworkCapture.isOwn("https://replayops.example/v1/collect"))
    assertTrue(NetworkCapture.isOwn("https://REPLAYOPS.example:443/api/anything"))
    assertTrue(NetworkCapture.isOwn("ws://10.0.2.2:4100/ws/live?key=ro_live_secret"))
    assertTrue(NetworkCapture.isOwn("https://collector.other.example/v1/collect"))
    NetworkCapture.record("GET", "wss://replayops.example/ws/live?key=ro_live_secret", 101, 5)
    assertTrue(recorded.isEmpty())
  }

  @Test
  fun sameHostOnAnotherPortIsTheApps() {
    NetworkCapture.ownEndpoint = "http://10.0.2.2:4100"
    assertTrue(NetworkCapture.isOwn("http://10.0.2.2:4100/anything"))
    assertFalse(NetworkCapture.isOwn("http://10.0.2.2:3000/api/orders"))
    assertFalse(NetworkCapture.isOwn("http://10.0.2.2/api/orders"))
  }

  @Test
  fun recordedUrlsDropTheKeyParameter() {
    assertEquals("https://api.shop.example/search?q=shoes&page=2",
      NetworkCapture.redacted("https://api.shop.example/search?q=shoes&KEY=abc&page=2"))
    assertEquals("https://maps.example/geo", NetworkCapture.redacted("https://maps.example/geo?key=abc"))
    assertEquals("https://maps.example/geo#top", NetworkCapture.redacted("https://maps.example/geo?key=abc#top"))
    assertEquals("https://api.shop.example/a?monkey=1", NetworkCapture.redacted("https://api.shop.example/a?monkey=1"))
    NetworkCapture.record("GET", "https://maps.example/geo?key=abc&q=x", 200, 9)
    assertEquals(listOf("https://maps.example/geo?q=x"), recorded)
  }

  @Test
  fun nothingIsRecordedWhileNotRecording() {
    NetworkCapture.onRequest = null
    NetworkCapture.record("GET", "https://api.shop.example/cart", 200, 1)
    assertTrue(recorded.isEmpty())
  }
}
