package ai.replayops.sdk

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** A field stays covered for as long as the window may still show it. */
class MaskLedgerTest {
  private val email = 1L
  private val password = 2L
  private val card = 3L
  private val iban = 4L
  private fun box(y: Int) = Box(10, y, 110, y + 40)

  /** The 0.6.0 leak: the login fields left the tree, the picture still showed them. */
  @Test
  fun aFieldThatLeftIsCoveredUntilALaterFrameIsInTheWindow() {
    val ledger = MaskLedger()
    ledger.drew(mapOf(email to box(100)))
    ledger.look(emptyMap()) // removed, nothing drawn since
    assertEquals(listOf(box(100)), ledger.masks())
    val without = ledger.drew(emptyMap())
    assertEquals("drawn, but not known to have arrived", listOf(box(100)), ledger.masks())
    ledger.commit(without)
    assertTrue(ledger.isEmpty)
  }

  /** Counting views missed this one: two fields before, two fields after. */
  @Test
  fun anotherScreenWithAsManyFieldsDoesNotReplaceTheOldPlaces() {
    val ledger = MaskLedger()
    ledger.drew(mapOf(email to box(100), password to box(200)))
    ledger.look(mapOf(card to box(400), iban to box(500)))
    assertEquals(setOf(box(100), box(200), box(400), box(500)), ledger.masks().toSet())
    ledger.commit(ledger.drew(mapOf(card to box(400), iban to box(500))))
    assertEquals(setOf(box(400), box(500)), ledger.masks().toSet())
  }

  @Test
  fun anEarlierFrameArrivingForgetsNothing() {
    val ledger = MaskLedger()
    val first = ledger.drew(mapOf(email to box(100)))
    ledger.drew(emptyMap())
    ledger.commit(first)
    assertEquals(listOf(box(100)), ledger.masks())
  }

  @Test
  fun whileACopyIsUnderWayNothingIsForgotten() {
    val ledger = MaskLedger()
    ledger.drew(mapOf(email to box(100)))
    ledger.pin()
    ledger.commit(ledger.drew(emptyMap()))
    assertEquals("the copy may hold the older frame", listOf(box(100)), ledger.masks())
    ledger.pin()
    ledger.unpin()
    assertEquals("another copy is still running", 1, ledger.masks().size)
    ledger.unpin()
    assertTrue(ledger.masks().isEmpty())
  }

  @Test
  fun aMovingFieldIsCoveredOverTheWholeWayAndAStepFurther() {
    val ledger = MaskLedger()
    ledger.drew(mapOf(email to box(100)))
    ledger.drew(mapOf(email to box(130)))
    assertEquals(listOf(Box(10, 70, 110, 200)), ledger.masks())
    ledger.commit(ledger.drew(mapOf(email to box(130))))
    assertEquals(listOf(box(130)), ledger.masks())
  }

  @Test
  fun aLongAnimationKeepsEveryPlaceInABoundedList() {
    val ledger = MaskLedger()
    for (y in 0..500) ledger.drew(mapOf(email to box(y)))
    val mask = ledger.masks().single()
    assertTrue(mask.top <= 0 && mask.bottom >= 540)
  }

  @Test
  fun aFieldThatStandsStillOnAnIdleScreenStaysCovered() {
    val ledger = MaskLedger()
    ledger.commit(ledger.drew(mapOf(email to box(100))))
    repeat(3) { ledger.pin(); ledger.look(mapOf(email to box(100))); ledger.unpin() }
    assertEquals(listOf(box(100)), ledger.masks())
  }

  /** The audit's slivers: the animation was over, its last step still in the window. */
  @Test
  fun anAnimationsLastFrameStaysUntrustedUntilTheNextOneArrives() {
    val ledger = MaskLedger()
    val moving = ledger.drew(mapOf(email to box(100)), blind = true)
    val still = ledger.drew(mapOf(email to box(100)))
    ledger.commit(moving)
    assertTrue(ledger.blind)
    ledger.commit(still)
    assertTrue(!ledger.blind)
    assertEquals(1L, ledger.blindDraws)
  }

  @Test
  fun anAnimationThatEndsOnItsLastFrameIsNotUntrustedForever() {
    val ledger = MaskLedger()
    ledger.commit(ledger.drew(emptyMap(), blind = true))
    assertTrue(!ledger.blind)
  }
}
