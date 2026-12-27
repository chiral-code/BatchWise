package io.github.wellnoted.batchwise.core.planning

import io.github.wellnoted.batchwise.core.household.Attendee
import io.github.wellnoted.batchwise.core.household.IsoDates
import io.github.wellnoted.batchwise.core.household.PlanEntry
import io.github.wellnoted.batchwise.core.recipe.PrepStyle
import io.github.wellnoted.batchwise.core.recipe.Recipe
import io.github.wellnoted.batchwise.core.recipe.RecipeIngredient
import io.github.wellnoted.batchwise.core.recipe.Role
import io.github.wellnoted.batchwise.core.units.MeasureUnit
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class CookDaysTest {
    // Monday 26 October to Sunday 1 November, and on.
    private val mon = "2026-10-26"
    private fun day(n: Int) = IsoDates.plusDays(mon, n)

    private val chili = Recipe("chili", "Chili", 4.0, listOf(RecipeIngredient("Beans", "beans", 400.0, MeasureUnit.G, role = Role.PROTEIN)))
    private val salad = chili.copy(id = "salad", title = "Salad", prep = PrepStyle.FRESH)
    private val recipes = mapOf("chili" to chili, "salad" to salad)

    private fun meal(n: Int, recipe: String = "chili", cookOn: Int? = null, cookedOn: Int? = null) =
        PlanEntry.ofRecipe(day(n), "dinner", recipe, listOf(Attendee("t"))).copy(cookOn = cookOn?.let(::day), cookedOn = cookedOn?.let(::day))

    /** Cook day of each meal, as days from Monday. */
    private fun cookDays(vararg plan: PlanEntry, among: List<PlanEntry> = plan.toList()): List<Int> {
        val days = CookDays.of(plan.toList(), recipes::get)
        return among.map { IsoDates.daysBetween(mon, days.getValue(it.id)) }
    }

    @Test
    fun mondayOfAWeek() {
        assertEquals(mon, IsoDates.monday(mon))
        assertEquals(mon, IsoDates.monday(day(6)))
        assertEquals(day(7), IsoDates.monday(day(7)))
        assertEquals("1969-12-29", IsoDates.monday("1970-01-01"))
        assertEquals("1969-12-22", IsoDates.monday("1969-12-28"))
    }

    @Test
    fun batchesBackToBackAreEachCookedOnTheirFirstDay() {
        // Monday to Wednesday, then a second batch from Thursday, though the first would still keep.
        assertEquals(listOf(0, 0, 0, 3, 3), cookDays(meal(0, cookOn = 0), meal(1, cookOn = 0), meal(2, cookOn = 0), meal(3, cookOn = 3), meal(4, cookOn = 3)))
    }

    @Test
    fun aBatchIsCookedOnTheFirstDayItStillHasAMeal() {
        assertEquals(listOf(1, 1), cookDays(meal(1, cookOn = 0), meal(2, cookOn = 0)))
    }

    @Test
    fun cookedAndFreshMealsKeepTheirOwnDay() {
        assertEquals(listOf(1, 1), cookDays(meal(1, cookOn = 0, cookedOn = 1), meal(2, cookOn = 0, cookedOn = 1)))
        assertEquals(listOf(0, 1), cookDays(meal(0, "salad", cookOn = 0), meal(1, "salad", cookOn = 0)))
    }

    @Test
    fun mealsWithNoBatchAreEatenFromTheLastCookWhileItKeeps() {
        // Chili keeps 4 days (leftovers' usual), so the sixth day is a new cook.
        assertEquals(listOf(0, 0, 0, 5, 5), cookDays(meal(0), meal(2), meal(4), meal(5), meal(6)))
        // One added after a planned batch joins it.
        assertEquals(listOf(0, 0, 0), cookDays(meal(0, cookOn = 0), meal(1, cookOn = 0), meal(3)))
    }

    @Test
    fun aDayAndItsWeekReadThePlanFromTheSameDay() {
        assertEquals(CookDays.window(mon, day(6)).first, CookDays.window(day(5), day(5)).first)
    }

    @Test
    fun savingOneRecipeOnSeveralDaysMakesItABatch() {
        assertEquals(listOf(day(1), day(1)), CookDays.asBatch(listOf(meal(2), meal(1)), recipes::get).map { it.cookOn })
        assertEquals(listOf(null), CookDays.asBatch(listOf(meal(2)), recipes::get).map { it.cookOn })
        assertEquals(listOf(null, null), CookDays.asBatch(listOf(meal(1, "salad"), meal(2, "salad")), recipes::get).map { it.cookOn })
        assertEquals(listOf(null, null), CookDays.asBatch(listOf(meal(1), meal(2, "salad")), recipes::get).map { it.cookOn })
    }

    @Test
    fun aMealWithNoBatchLooksTheSameToOlderApps() {
        assertFalse("cookOn" in Json.encodeToString(PlanEntry.serializer(), meal(1)))
        val saved = Json.encodeToString(PlanEntry.serializer(), meal(1, cookOn = 0))
        assertEquals(meal(1, cookOn = 0), Json.decodeFromString(PlanEntry.serializer(), saved))
    }

    @Test
    fun aBatchsIngredientsAreUsedTheDayItsCooked() {
        val batch = listOf(meal(0, cookOn = 0), meal(2, cookOn = 0), meal(3, cookOn = 0))
        fun used(today: Int) = CookDays.usedOn(batch, day(today), recipes::get).let { on -> batch.map { IsoDates.daysBetween(mon, on(it)) } }
        assertEquals(listOf(0, 0, 0), used(today = -1))
        // Late, it's cooked today at the earliest, and never counted after the meal itself.
        assertEquals(listOf(0, 2, 2), used(today = 2))
        val fresh = listOf(meal(0, "salad"), meal(2, "salad"))
        assertEquals(listOf(day(0), day(2)), fresh.map(CookDays.usedOn(fresh, day(-1), recipes::get)))
    }
}
