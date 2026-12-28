package io.github.wellnoted.batchwise.data

import io.github.wellnoted.batchwise.agent.bridgeProblem
import io.github.wellnoted.batchwise.core.units.MeasureUnit
import io.github.wellnoted.batchwise.core.units.Quantity
import io.github.wellnoted.batchwise.ui.Measures
import io.github.wellnoted.batchwise.ui.WeightUnits
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class UnitsAndErrorsTest {
    @Test
    fun bridgeErrorsSayWhatToDo() {
        val claude = bridgeProblem("claude-code", "HTTP 502 from /assistant/turn: {\n    \"error\": \"Claude Code didn't finish the turn: Failed to authenticate: OAuth session expired and could not be refreshed\"\n}")
        assertTrue(claude.startsWith("Claude Code on your computer is signed out"), claude)
        assertTrue("/login" in claude)
        val codex = bridgeProblem("codex", "HTTP 502 from /assistant/turn: {\n    \"error\": \"Codex exited early: no output\"\n}")
        assertTrue("npm install -g @openai/codex@latest" in codex, codex)
        assertEquals("Codex on your computer couldn't answer: something else", bridgeProblem("codex", """HTTP 502: {"error": "something else"}"""))
    }

    @Test
    fun theShoppingListSaysWhatToBuy() {
        fun us(n: Double, u: MeasureUnit, grams: Double? = null) = Measures.buying(Quantity(n, u), grams, WeightUnits.OUNCES)
        fun metric(n: Double, u: MeasureUnit, grams: Double? = null) = Measures.buying(Quantity(n, u), grams, WeightUnits.GRAMS)
        // Oil: 13⅝ tbsp is a little over ¾ cup.
        assertEquals("1 cup", us(13.625, MeasureUnit.TBSP, 185.0))
        assertEquals("210 ml", metric(13.625, MeasureUnit.TBSP, 185.0))
        // Broth comes by the quart.
        assertEquals("3¾ qt", us(14.2, MeasureUnit.CUP, 3400.0))
        assertEquals("3.4 L", metric(14.2, MeasureUnit.CUP, 3400.0))
        // Lentils come by weight.
        assertEquals("1.9 lb", us(4.4, MeasureUnit.CUP, 845.0))
        assertEquals("850 g", metric(4.4, MeasureUnit.CUP, 845.0))
        // Never less than what's needed.
        assertEquals("1¼ cups", us(1.1, MeasureUnit.CUP))
        assertEquals("1 cup", us(1.0, MeasureUnit.CUP), "an exact amount isn't pushed up")
        // A few spoons, and herbs too light to weigh, stay as they're measured.
        assertEquals("1½ tsp", us(1.4, MeasureUnit.TSP, 4.0))
        assertEquals("2½ tbsp", us(2.2, MeasureUnit.TBSP, 20.0))
        assertEquals("½ cup", us(0.5, MeasureUnit.CUP, 8.0))
        // What isn't known to be a liquid stays in cups.
        assertEquals("6 cups", us(6.0, MeasureUnit.CUP))
        assertEquals("2", us(1.9, MeasureUnit.ITEM))
        assertEquals("1.1 lb", us(500.0, MeasureUnit.G, 500.0))
    }

    @Test
    fun amountsFollowTheChosenSystem() {
        assertEquals("1.1 lb", Measures.amount(Quantity(500.0, MeasureUnit.G), WeightUnits.OUNCES))
        assertEquals("1 kg", Measures.amount(Quantity(1000.0, MeasureUnit.G), WeightUnits.GRAMS))
        assertEquals("454 g", Measures.amount(Quantity(1.0, MeasureUnit.LB), WeightUnits.GRAMS))
        assertTrue(Measures.amount(Quantity(1.0, MeasureUnit.L), WeightUnits.OUNCES).endsWith("fl oz"))
        assertEquals("237 ml", Measures.amount(Quantity(1.0, MeasureUnit.CUP), WeightUnits.GRAMS))
        assertEquals(Measures.amount(Quantity(2.0, MeasureUnit.TBSP), WeightUnits.GRAMS), Measures.amount(Quantity(2.0, MeasureUnit.TBSP), WeightUnits.OUNCES), "spoons stay spoons")

        val store = memoryStore()
        WeightUnits.set(store, WeightUnits.OUNCES)
        assertEquals(WeightUnits.OUNCES, WeightUnits.of(store))
    }
}
