package ai.replayops.sdk

import java.io.IOException
import java.net.MalformedURLException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** A recording that never arrives says why, without debugLogging. */
class UploadTroubleTest {
  private val http = "http://replay.bank.local"

  @Test
  fun cleartextIsNamed() {
    val t = UploadTrouble.of(http, 0, IOException("Cleartext HTTP traffic to replay.bank.local not permitted"))
    assertEquals(UploadTrouble.Kind.CLEARTEXT, t.kind)
    assertTrue(t.message, t.message.contains("network_security_config") && t.message.contains(http))
  }

  @Test
  fun theOtherCauses() {
    assertEquals(UploadTrouble.Kind.ENDPOINT, UploadTrouble.of("replayops.ai", 0, MalformedURLException("no protocol")).kind)
    assertEquals(UploadTrouble.Kind.NETWORK, UploadTrouble.of(http, 0, IOException("timeout")).kind)
    val rejected = UploadTrouble.of(http, 401, null, "unknown key")
    assertEquals(UploadTrouble.Kind.REJECTED, rejected.kind)
    assertTrue(rejected.message.endsWith("answered 401: unknown key"))
  }

  @Test
  fun eachKindIsSaidOnce() {
    val said = mutableListOf<String>()
    val troubles = UploadTroubles { said.add(it) }
    repeat(5) { troubles.report(UploadTrouble.of(http, 0, IOException("timeout"))) }
    repeat(5) { troubles.report(UploadTrouble.of(http, 0, IOException("Cleartext HTTP traffic not permitted"))) }
    assertEquals(2, said.size)
  }
}
