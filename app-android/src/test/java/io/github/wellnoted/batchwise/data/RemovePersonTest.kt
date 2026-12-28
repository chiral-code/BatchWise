package io.github.wellnoted.batchwise.data

import io.github.wellnoted.batchwise.core.nutrition.Nutrients
import io.github.wellnoted.batchwise.core.household.Attendee
import io.github.wellnoted.batchwise.core.recipe.DrinkPairing
import io.github.wellnoted.batchwise.core.household.MealSource
import io.github.wellnoted.batchwise.core.household.PlanEntry
import io.github.wellnoted.batchwise.core.household.PlannedDrink
import io.github.wellnoted.batchwise.core.people.Person
import io.github.wellnoted.batchwise.core.people.PersonKind
import io.github.wellnoted.batchwise.core.state.Change
import io.github.wellnoted.batchwise.core.state.PeopleChanges
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class RemovePersonTest {
    private val today = "2026-10-20"
    private fun person(id: String, trip: String? = null, kind: PersonKind = PersonKind.MEMBER) = Person(id, id.replaceFirstChar { it.uppercase() }, kind, kcalOverride = 2000.0, tripId = trip)
    private fun meal(id: String, date: String, vararg who: String) = PlanEntry(id, date, "dinner", MealSource.External("Pizza", Nutrients(kcal = 700.0)), who.map { Attendee(it) })

    private fun store(vararg people: Person) = memoryStore().apply { commit("People", people.map { Change.UpsertPerson(it) }) }
    private fun Store.meals() = planEntries("2026-10-01", "2026-10-31").associate { e -> e.id to e.attendees.map { it.personId } }

    @Test
    fun theyComeOffWhatsAheadAndTheirHistoryStaysAndItUndoesAsOne() {
        val s = store(person("sam"), person("alex"))
        s.commit("Plan", listOf(
            meal("past", "2026-10-19", "sam", "alex"), meal("eaten", today, "sam", "alex"), meal("shared", "2026-10-21", "sam", "alex"),
            meal("alone", "2026-10-22", "alex"), meal("sams", "2026-10-22", "sam"),
        ).map { Change.UpsertPlanEntry(it) } +
            listOf("d1" to listOf("sam", "alex"), "d2" to listOf("alex")).map { (id, who) -> Change.UpsertPlannedDrink(PlannedDrink(id, "2026-10-21", "dinner", DrinkPairing("Tea"), who)) })
        s.setEaten(meal("eaten", today, "sam", "alex"), "alex", true)
        ThisPhone.set(s, "alex")
        val meals = s.meals()

        val id = assertNotNull(s.removePerson("alex", today))
        assertEquals(listOf("sam"), s.household()!!.people.map { it.id })
        assertEquals(mapOf("past" to listOf("sam", "alex"), "eaten" to listOf("sam", "alex"), "shared" to listOf("sam"), "sams" to listOf("sam")), s.meals())
        assertEquals(mapOf("d1" to listOf("sam")), s.plannedDrinks(today, "2026-10-31").associate { it.id to it.people })
        assertNull(ThisPhone.personId(s))
        assertEquals("Remove Alex", s.recentChanges(1).single().summary)

        s.undo(id)
        assertEquals(setOf("sam", "alex"), s.household()!!.people.map { it.id }.toSet())
        assertEquals(meals, s.meals())
        assertEquals(mapOf("d1" to listOf("sam", "alex"), "d2" to listOf("alex")), s.plannedDrinks(today, "2026-10-31").associate { it.id to it.people })
        assertEquals("alex", ThisPhone.personId(s))
    }

    @Test
    fun aTripEndsWithItsLastTraveler() {
        val s = store(person("sam"), person("alex", "trip-1"), person("guest-a", "trip-1", PersonKind.GUEST), person("robin", "trip-1", PersonKind.FRIEND))
        s.removePerson("alex", today)
        assertEquals(mapOf("sam" to null, "robin" to null), s.household()!!.people.associate { it.id to it.tripId })
    }

    @Test
    fun theLastMemberStays() {
        val s = store(person("sam"), person("robin", kind = PersonKind.FRIEND))
        assertEquals("Sam is the only person in the household. Add someone else first.", PeopleChanges.whyNot(s.household()!!, "sam"))
        assertFailsWith<IllegalArgumentException> { s.removePerson("sam", today) }
        s.removePerson("robin", today)
        assertEquals(listOf("sam"), s.household()!!.people.map { it.id })
    }
}
