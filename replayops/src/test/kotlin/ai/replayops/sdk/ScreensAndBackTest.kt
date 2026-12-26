package ai.replayops.sdk

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreensAndBackTest {
  /** Back from the background, a Flutter or React Native app was "Main" again. */
  @Test
  fun aGivenNameStaysWithItsActivity() {
    val names = ScreenNames<Any>()
    val main = Any()
    names.front(main)
    assertNull(names.nameOf(main))
    names.give("login")
    names.give("checkout")
    names.front(main) // resumed again
    assertEquals("checkout", names.nameOf(main))
  }

  @Test
  fun aNameGivenInOnCreateBelongsToTheNewActivity() {
    val names = ScreenNames<Any>()
    val list = Any()
    val detail = Any()
    names.front(list); names.give("Products")
    names.front(detail) // created, not resumed yet
    names.give("Product 7")
    assertEquals("Products", names.nameOf(list))
    assertEquals("Product 7", names.nameOf(detail))
  }

  @Test
  fun aNameGivenBeforeAnyActivityGoesToTheFirst() {
    val names = ScreenNames<Any>()
    names.give("Splash")
    val first = Any()
    names.front(first)
    val second = Any()
    names.front(second)
    assertEquals("Splash", names.nameOf(first))
    assertNull(names.nameOf(second))
  }

  /** The key, then Flutter's didPop (or the activity finishing): one step back. */
  @Test
  fun onePressOfBackIsOneMarker() {
    val gate = BackGate()
    assertTrue(gate.record(BackGate.By.KEY, 10_000))
    assertFalse(gate.record(BackGate.By.LEAVING, 10_180))
    assertTrue("the toolbar arrow, right after", gate.record(BackGate.By.LEAVING, 10_400))
    assertTrue(gate.record(BackGate.By.KEY, 11_000))
    assertTrue("much later: not its effect", gate.record(BackGate.By.LEAVING, 13_000))
    assertTrue(gate.record(BackGate.By.KEY, 14_000))
    assertTrue(gate.record(BackGate.By.KEY, 14_100))
  }
}
