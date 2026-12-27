package io.github.wellnoted.batchwise.core.cooking

import io.github.wellnoted.batchwise.core.household.Household
import io.github.wellnoted.batchwise.core.household.IsoDate
import io.github.wellnoted.batchwise.core.household.IsoDates
import io.github.wellnoted.batchwise.core.household.MealSource
import io.github.wellnoted.batchwise.core.household.PlanEntry
import io.github.wellnoted.batchwise.core.household.PlanScope
import io.github.wellnoted.batchwise.core.household.Trips
import io.github.wellnoted.batchwise.core.planning.CookDays
import io.github.wellnoted.batchwise.core.recipe.Recipe

/**
 * Who a recipe is being cooked for in Cooking Mode: the planned meal's
 * [entries] (the amounts come from portioning those) and the words for it.
 */
data class CookingAudience(val entries: List<PlanEntry>, val label: String) {
    companion object {
        /** How far ahead a cook with no meal in mind looks for one. */
        const val AHEAD_DAYS = 7

        /**
         * The meals one cook of [recipeId] makes, from [today] on. It's for the meal on [on] when there is one, else
         * for today's or the next one planned in the coming days ([AHEAD_DAYS]: what's cooked today isn't for a meal a
         * month off). A recipe made on the day is cooked for that day alone; any other is cooked for every meal of the
         * same batch, even past the end of the week. Meals already cooked are left out, unless there's nothing else. [plan] is one household's or trip's meals over [CookDays.window], so a batch
         * begun before today is seen whole.
         *
         * The recipe page's amounts, Cooking Mode and what finishing records all come from this, so they agree.
         */
        fun meals(recipeId: String, plan: List<PlanEntry>, today: IsoDate, recipe: (String) -> Recipe?, on: IsoDate? = null): List<PlanEntry> {
            val mine = plan.filter { (it.source as? MealSource.FromRecipe)?.recipeId == recipeId && it.attendees.isNotEmpty() && it.date >= today }
            val open = mine.filter { it.cookedOn == null }.ifEmpty { mine }
            val day = on?.takeIf { d -> open.any { it.date == d } }
                ?: open.minOfOrNull { it.date }?.takeIf { IsoDates.daysBetween(today, it) <= AHEAD_DAYS } ?: return emptyList()
            val first = open.filter { it.date == day }
            if (recipe(recipeId)?.prep?.onTheDay == true) return first
            val cookDays = CookDays.of(plan, recipe)
            val cooks = first.map { cookDays[it.id] }.toSet()
            return open.filter { cookDays[it.id] in cooks }.sortedBy { it.date }
        }

        /**
         * The plan decides, not whoever holds the phone: [meals], or null when it isn't planned, so the caller falls
         * back to this phone's person or one serving.
         *
         * One attendee: "Thomas's portion". One person with several portions: "2 portions". Several people:
         * "Thomas, Sam and Alex", or "everyone" when that is every household member. A batch for several people
         * says how many days it's for.
         */
        fun choose(recipeId: String, plan: List<PlanEntry>, today: IsoDate, household: Household, recipe: (String) -> Recipe?, on: IsoDate? = null): CookingAudience? {
            val meals = meals(recipeId, plan, today, recipe, on).ifEmpty { return null }
            val attendees = meals.flatMap { it.attendees }
            val days = meals.distinctBy { it.date }.size
            val people = attendees.map { it.personId }.distinct()
            fun name(id: String) = household.person(id)?.name ?: "someone"
            val label = when {
                attendees.size == 1 -> "${name(people.single())}'s portion"
                people.size == 1 -> "${attendees.size} portions"
                else -> {
                    // Everyone is everyone in the party eating: the household's members at home, or a trip's travellers.
                    val tripId = Trips.sharedTrip(household, people)
                    val members = if (tripId == null) Trips.homeMembers(household).map { it.id } else Trips.people(household, PlanScope.OnTrip(tripId)).map { it.id }
                    if (members.isNotEmpty() && people.containsAll(members)) "everyone" else names(people.map(::name))
                }
            }
            return CookingAudience(meals, if (people.size > 1 && days > 1) "$label, $days days" else label)
        }

        /** "Thomas, Sam and Alex". */
        fun names(names: List<String>): String =
            if (names.size <= 1) names.joinToString() else names.dropLast(1).joinToString(", ") + " and " + names.last()
    }
}
