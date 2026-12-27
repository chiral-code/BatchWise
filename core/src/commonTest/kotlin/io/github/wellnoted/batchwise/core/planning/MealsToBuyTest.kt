package io.github.wellnoted.batchwise.core.planning

import io.github.wellnoted.batchwise.core.household.Attendee
import io.github.wellnoted.batchwise.core.household.IsoDates
import io.github.wellnoted.batchwise.core.household.MealSource
import io.github.wellnoted.batchwise.core.household.PlanEntry
import io.github.wellnoted.batchwise.core.recipe.PrepStyle
import io.github.wellnoted.batchwise.core.recipe.Recipe
import io.github.wellnoted.batchwise.core.recipe.RecipeIngredient
import io.github.wellnoted.batchwise.core.recipe.Role
import io.github.wellnoted.batchwise.core.units.MeasureUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class MealsToBuyTest {
    private val mon = "2026-10-26"
    private fun day(n: Int) = IsoDates.plusDays(mon, n)

    private val chili = Recipe("chili", "Chili", 4.0, listOf(RecipeIngredient("Beans", "beans", 400.0, MeasureUnit.G, role = Role.PROTEIN)))
    private val recipes = mapOf("chili" to chili, "salad" to chili.copy(id = "salad", prep = PrepStyle.FRESH))

    private fun meal(n: Int, cookOn: Int? = null, cookedOn: Int? = null, recipe: String = "chili") =
        PlanEntry.ofRecipe(day(n), "dinner", recipe, listOf(Attendee("t"))).copy(cookOn = cookOn?.let(::day), cookedOn = cookedOn?.let(::day))

    private fun pick(plan: List<PlanEntry>, from: Int, to: Int, today: Int, eaten: Set<String> = emptySet(), everything: Boolean = false) =
        MealsToBuy.pick(plan, day(from), day(to), day(today), recipes::get, eaten, everything)

    private fun List<PlanEntry>.days() = map { IsoDates.daysBetween(mon, it.date) }

    @Test
    fun mealsOnDaysAlreadyGoneAreLeftOut() {
        val plan = listOf(meal(0), meal(3), meal(5))
        val p = pick(plan, 0, 6, today = 3)
        assertEquals(listOf(3, 5), p.meals.days())
        assertEquals(listOf(0), p.leftOut.days())
        assertEquals(1, p.notes(day(6)).size)
        // Asked for, they're bought too.
        assertEquals(listOf(0, 3, 5), pick(plan, 0, 6, today = 3, everything = true).meals.days())
        assertTrue(pick(plan, 0, 6, today = 0).notes(day(6)).isEmpty())
    }

    @Test
    fun mealsWithNothingToBuyArentCounted() {
        val out = PlanEntry("out", day(0), "dinner", MealSource.External("Pizza place"), listOf(Attendee("t")))
        assertEquals(MealsToBuy.Pick(emptyList()), pick(listOf(out), 0, 6, today = 3))
    }

    @Test
    fun aWeekThatsOverKeepsEveryMeal() {
        val p = pick(listOf(meal(0), meal(3), meal(6, cookOn = 6), meal(7, cookOn = 6)), 0, 6, today = 20)
        assertEquals(listOf(0, 3, 6), p.meals.days())
        assertTrue(p.leftOut.isEmpty())
    }

    @Test
    fun aBatchIsBoughtWholeOnceWithTheWeekItsCookedIn() {
        // Cooked on Sunday, eaten to Tuesday.
        val plan = listOf(meal(6, cookOn = 6), meal(7, cookOn = 6), meal(8, cookOn = 6), meal(10))
        val week = pick(plan, 0, 6, today = 2)
        assertEquals(listOf(6, 7, 8), week.meals.days())
        assertEquals(2, week.after(day(6)))
        val next = pick(plan, 7, 13, today = 2)
        assertEquals(listOf(10), next.meals.days())
        assertEquals(listOf(7, 8), next.leftOut.days())
    }

    @Test
    fun theRestOfABatchAlreadyMadeIsntBoughtAgain() {
        val batch = listOf(meal(0, cookOn = 0), meal(1, cookOn = 0), meal(2, cookOn = 0))
        // Nothing says it was made: it may only be late.
        assertEquals(listOf(1, 2), pick(batch, 0, 6, today = 1).meals.days())
        assertTrue(pick(batch, 0, 6, today = 1, eaten = setOf(batch[0].id)).meals.isEmpty())
        val cooked = listOf(batch[0].copy(cookedOn = day(0))) + batch.drop(1)
        assertTrue(pick(cooked, 0, 6, today = 1).meals.isEmpty())
        assertEquals(listOf(1, 2), pick(cooked, 0, 6, today = 1, everything = true).meals.days(), "cooked meals are never bought for")
    }

    @Test
    fun aRecipeMadeFreshIsBoughtDayByDay() {
        val plan = listOf(meal(6, cookOn = 6, recipe = "salad"), meal(7, cookOn = 6, recipe = "salad"))
        assertEquals(listOf(6), pick(plan, 0, 6, today = 0).meals.days())
        assertEquals(listOf(7), pick(plan, 7, 13, today = 0).meals.days())
    }
}
