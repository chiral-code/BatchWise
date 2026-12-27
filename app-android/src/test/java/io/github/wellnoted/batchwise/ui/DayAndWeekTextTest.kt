package io.github.wellnoted.batchwise.ui

import io.github.wellnoted.batchwise.data.EntryView
import io.github.wellnoted.batchwise.data.Planning
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** What the Day screen's rows and total say, and which days the Week screen folds away. */
class DayAndWeekTextTest {
    private fun meal(cook: Boolean, recipe: String? = "stew", minutes: Int? = 30, logged: Boolean = false, readyToEat: Boolean = false) =
        EntryView(Planning.entry("2026-10-26", "dinner", "stew", emptyList()), recipe, "Quillon stew", null, minutes, emptyMap(), cook, logged, readyToEat)

    @Test
    fun aMealsRowSaysWhatThereIsToDo() {
        assertEquals("cook today, 30 min", mealState(meal(cook = true), eaten = false, today = true))
        assertEquals("cook, 30 min", mealState(meal(cook = true), eaten = false, today = false))
        assertEquals("cook today", mealState(meal(cook = true, minutes = null), eaten = false, today = true))
        assertEquals("leftovers", mealState(meal(cook = false), eaten = false, today = true))
        assertEquals("eaten", mealState(meal(cook = true), eaten = true, today = true))
        assertEquals("logged", mealState(meal(cook = true, recipe = null, logged = true), eaten = true, today = true))
        assertNull(mealState(meal(cook = true, readyToEat = true), eaten = false, today = true))
    }

    @Test
    fun plannedCaloriesSayWhatsLeftToPlan() {
        assertEquals("1,925 kcal planned, 375 left to plan", plannedText(1925.0, 2300.0, gone = false))
        assertEquals("2,400 kcal planned, 100 over", plannedText(2400.0, 2300.0, gone = false))
        assertEquals("2,300 kcal planned", plannedText(2300.2, 2300.0, gone = false))
        assertEquals("1,925 kcal planned", plannedText(1925.0, 2300.0, gone = true), "nothing is left to plan on a day that's over")
        assertEquals("1,925 kcal planned", plannedText(1925.0, 0.0, gone = false))
    }

    @Test
    fun onlyThisWeeksPastDaysFold() {
        val monday = LocalDate.parse("2026-10-26")
        assertEquals(listOf("2026-10-26", "2026-10-27"), goneDays(monday, LocalDate.parse("2026-10-28")).map { it.toString() })
        assertEquals(6, goneDays(monday, LocalDate.parse("2026-11-01")).size, "Sunday is still in the week")
        assertEquals(emptyList(), goneDays(monday, monday))
        assertEquals(emptyList(), goneDays(monday, LocalDate.parse("2026-11-04")), "last week shows whole")
        assertEquals(emptyList(), goneDays(monday, LocalDate.parse("2026-10-21")), "next week too")
    }
}
