package io.github.wellnoted.batchwise.core.cooking

import io.github.wellnoted.batchwise.core.household.Attendee
import io.github.wellnoted.batchwise.core.household.Household
import io.github.wellnoted.batchwise.core.household.MealSource
import io.github.wellnoted.batchwise.core.household.PlanEntry
import io.github.wellnoted.batchwise.core.people.Person
import io.github.wellnoted.batchwise.core.people.PersonKind
import io.github.wellnoted.batchwise.core.recipe.PrepStyle
import io.github.wellnoted.batchwise.core.recipe.Recipe
import io.github.wellnoted.batchwise.core.recipe.RecipeIngredient
import io.github.wellnoted.batchwise.core.recipe.Role
import io.github.wellnoted.batchwise.core.units.MeasureUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class CookingAudienceTest {
    private val household = Household(
        people = listOf(Person("t", "Thomas", kcalOverride = 2000.0), Person("s", "Sam", kcalOverride = 2000.0), Person("a", "Alex", kcalOverride = 2000.0), Person("g", "Guest", kcalOverride = 2000.0, kind = PersonKind.GUEST)),
    )
    private val today = "2026-10-30"

    private fun entry(id: String, date: String, recipe: String, vararg who: Attendee) =
        PlanEntry(id, date, "dinner", MealSource.FromRecipe(recipe), who.toList())

    private fun a(id: String) = Attendee(id)

    // Pizza is made on the day; chili is cooked once for the days it's planned.
    private val pizza = Recipe("pizza", "Pizza", 4.0, listOf(RecipeIngredient("Dough", "dough", 400.0, MeasureUnit.G, role = Role.CARB)), prep = PrepStyle.FRESH)
    private val recipes = mapOf("pizza" to pizza, "chili" to pizza.copy(id = "chili", title = "Chili", prep = PrepStyle.BULK))

    private fun choose(recipe: String, plan: List<PlanEntry>, household: Household = this.household, on: String? = null) =
        CookingAudience.choose(recipe, plan, today, household, recipes::get, on)

    @Test
    fun notPlannedMeansNoAudience() {
        assertNull(choose("pizza", emptyList(), household))
        assertNull(choose("pizza", listOf(entry("e", today, "soup", a("t"))), household))
    }

    @Test
    fun oneAttendeeIsThatPersonsPortion() {
        val e = entry("e", today, "pizza", a("s"))
        val c = choose("pizza", listOf(e), household)!!
        assertEquals("Sam's portion", c.label)
        assertEquals(listOf(e), c.entries)
    }

    @Test
    fun severalPeopleAreNamed() {
        val c = choose("pizza", listOf(entry("e", today, "pizza", a("t"), a("s"), a("a"))), household.copy(people = household.people + Person("x", "Zed", kcalOverride = 2000.0)))!!
        assertEquals("Thomas, Sam and Alex", c.label)
        assertEquals("Thomas and Sam", choose("pizza", listOf(entry("e", today, "pizza", a("t"), a("s"))), household)!!.label)
    }

    @Test
    fun theWholeHouseholdIsEveryoneWhateverGuestsThereAre() {
        val c = choose("pizza", listOf(entry("e", today, "pizza", a("t"), a("s"), a("a"))), household)!!
        assertEquals("everyone", c.label)
    }

    @Test
    fun onePersonWithSeveralPortionsIsCountedInPortions() {
        val c = choose("pizza", listOf(entry("e", today, "pizza", a("t"), a("t"))), household)!!
        assertEquals("2 portions", c.label)
    }

    @Test
    fun aMealOnAnotherDayIsUsedOnlyWhenNothingIsPlannedToday() {
        val later = entry("later", "2026-11-02", "pizza", a("s"))
        val nearer = entry("nearer", "2026-10-31", "pizza", a("t"), a("s"))
        val past = entry("past", "2026-10-01", "pizza", a("a"))
        val todays = entry("today", today, "pizza", a("a"))
        assertEquals("Thomas and Sam", choose("pizza", listOf(later, nearer, past), household)!!.label)
        assertEquals(listOf(todays), choose("pizza", listOf(later, nearer, todays), household)!!.entries)
        // A meal that was only planned in the past doesn't decide who it's for.
        assertNull(choose("pizza", listOf(past), household))
    }

    @Test
    fun severalMealsOnTheSameDayAreCookedTogether() {
        val lunch = entry("l", today, "pizza", a("t"))
        val dinner = entry("d", today, "pizza", a("s"))
        val c = choose("pizza", listOf(lunch, dinner), household)!!
        assertEquals(listOf(lunch, dinner), c.entries)
        assertEquals("Thomas and Sam", c.label)
    }

    private fun chili(day: String, cookOn: String? = null, cookedOn: String? = null) =
        entry("chili-$day", day, "chili", a("t"), a("s"), a("a")).copy(cookOn = cookOn, cookedOn = cookedOn)

    @Test
    fun aBatchIsCookedForAllItsDays() {
        val batch = listOf("2026-10-30", "2026-10-31", "2026-11-01").map { chili(it, cookOn = "2026-10-30") }
        val next = listOf("2026-11-02", "2026-11-03").map { chili(it, cookOn = "2026-11-02") }
        val c = choose("chili", batch + next)!!
        assertEquals(batch, c.entries)
        assertEquals("everyone, 3 days", c.label)
        // Opened on a meal of the second batch, that's the one being cooked.
        assertEquals(next, choose("chili", batch + next, on = "2026-11-03")!!.entries)
    }

    @Test
    fun cookingAheadOfTheWeekFindsTheBatchItsFor() {
        // Friday today: the next chili is Monday to Wednesday.
        val batch = listOf("2026-11-02", "2026-11-03", "2026-11-04").map { chili(it, cookOn = "2026-11-02") }
        assertEquals(batch, choose("chili", batch)!!.entries)
    }

    @Test
    fun aLateBatchIsCookedForTheDaysLeft() {
        val batch = listOf("2026-10-29", "2026-10-30", "2026-10-31").map { chili(it, cookOn = "2026-10-29") }
        assertEquals(batch.drop(1), choose("chili", batch)!!.entries)
    }

    @Test
    fun mealsAlreadyCookedAreLeftOut() {
        val cooked = chili(today, cookOn = today, cookedOn = today)
        val next = chili("2026-11-05", cookOn = "2026-11-05")
        assertEquals(listOf(next), choose("chili", listOf(cooked, next))!!.entries)
        // With nothing left to cook, the steps still show what was made.
        assertEquals(listOf(cooked), choose("chili", listOf(cooked))!!.entries)
    }

    @Test
    fun onePersonsBatchIsCountedInPortions() {
        val batch = listOf(today, "2026-10-31").map { entry("c-$it", it, "chili", a("t")).copy(cookOn = today) }
        assertEquals("2 portions", choose("chili", batch)!!.label)
    }
}
