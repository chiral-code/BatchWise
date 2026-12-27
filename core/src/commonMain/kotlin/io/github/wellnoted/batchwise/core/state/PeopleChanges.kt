package io.github.wellnoted.batchwise.core.state

import io.github.wellnoted.batchwise.core.household.IsoDate
import io.github.wellnoted.batchwise.core.household.Household
import io.github.wellnoted.batchwise.core.household.PlanEntry
import io.github.wellnoted.batchwise.core.household.PlannedDrink
import io.github.wellnoted.batchwise.core.people.Person
import io.github.wellnoted.batchwise.core.people.PersonKind

/** The edits behind taking someone out of the household, as one set of [Change]s that undo together. */
object PeopleChanges {
    /** Why [personId] can't be removed, or null when they can. */
    fun whyNot(h: Household, personId: String): String? {
        val p = h.person(personId) ?: return "They're no longer in the household."
        return if (p.kind == PersonKind.MEMBER && h.people.count { it.kind == PersonKind.MEMBER } == 1) "${p.name} is the only person in the household. Add someone else first." else null
    }

    /**
     * Removes [personId]. From [today] on they come off the meals and drinks in [plan] and [drinks] that they haven't
     * had yet, and one planned only for them goes. What's past or already had stays as it was recorded, since what
     * they ate is history. When they were the last one on a trip, it ends as it does when they come home.
     */
    fun remove(
        h: Household, personId: String, today: IsoDate, plan: List<PlanEntry>, drinks: List<PlannedDrink>,
        /** Meals eaten, as (entry, person). */
        eaten: Set<Pair<String, String>>,
        /** Drinks had, as (drink, person). */
        drunk: Set<Pair<String, String>>,
    ): List<Change> {
        whyNot(h, personId)?.let { throw IllegalArgumentException(it) }
        val person: Person = h.person(personId)!!
        val trip = if (person.kind == PersonKind.MEMBER) TripChanges.leave(h, personId).filterNot { it is Change.UpsertPerson && it.person.id == personId } else emptyList()
        val meals = plan.filter { e -> e.date >= today && (e.id to personId) !in eaten && e.attendees.any { it.personId == personId } }.map { e ->
            val rest = e.attendees.filterNot { it.personId == personId }
            // The meal keeps its id, so what others marked on it still counts.
            if (rest.isEmpty()) Change.DeletePlanEntry(e.id) else Change.UpsertPlanEntry(e.copy(attendees = rest))
        }
        val theirDrinks = drinks.filter { it.date >= today && personId in it.people && (it.id to personId) !in drunk }.map { d ->
            val rest = d.people - personId
            if (rest.isEmpty()) Change.DeletePlannedDrink(d.id) else Change.UpsertPlannedDrink(d.copy(people = rest))
        }
        return meals + theirDrinks + trip + Change.DeletePerson(personId)
    }
}
