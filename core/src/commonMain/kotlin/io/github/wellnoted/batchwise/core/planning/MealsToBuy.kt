package io.github.wellnoted.batchwise.core.planning

import io.github.wellnoted.batchwise.core.household.IsoDate
import io.github.wellnoted.batchwise.core.household.MealSource
import io.github.wellnoted.batchwise.core.household.PlanEntry
import io.github.wellnoted.batchwise.core.recipe.Recipe

/**
 * The planned meals a shopping list for some dates buys for. Meals already cooked are never on it: their
 * ingredients are used.
 *
 * - A batch ([PlanEntry.cookOn]) is bought whole with the list its cook day is on, so one that starts on the
 *   last day isn't cut short, and the next list doesn't buy the rest of it again.
 * - Meals on days already gone are left out, and so is the rest of a batch once some of it has been cooked or
 *   eaten. A batch whose cook day has gone with none of it marked is still bought from today on: it may only
 *   be late.
 *
 * A list for dates that are all in the past is a record of them, so it keeps every meal.
 */
object MealsToBuy {
    data class Pick(
        val meals: List<PlanEntry>,
        /** Uncooked meals on the list's dates that it doesn't buy for. */
        val leftOut: List<PlanEntry> = emptyList(),
    ) {
        /** How many of [meals] are eaten after [to], from batches cooked by then. */
        fun after(to: IsoDate): Int = meals.count { it.date > to }

        /** Why the list has fewer or more meals than its dates do, for the people reading it. */
        fun notes(to: IsoDate): List<String> = listOfNotNull(
            leftOut.size.takeIf { it > 0 }?.let { "$it meal${if (it == 1) "" else "s"} left out: already past, or part of a batch from before." },
            after(to).takeIf { it > 0 }?.let { "Includes $it meal${if (it == 1) "" else "s"} after these dates, from batches cooked on them." },
        )
    }

    /**
     * [plan] is one household's or trip's meals over [CookDays.window], and [eaten] the ids of those anyone has
     * eaten. A recipe made fresh is cooked and bought day by day, never as a batch. With [everything], what
     * would be left out is bought too.
     */
    fun pick(
        plan: List<PlanEntry>,
        from: IsoDate,
        to: IsoDate,
        today: IsoDate,
        recipe: (String) -> Recipe?,
        eaten: Set<String> = emptySet(),
        everything: Boolean = false,
    ): Pick {
        val fresh = plan.mapNotNull { (it.source as? MealSource.FromRecipe)?.recipeId }.distinct().filter { recipe(it)?.prep?.onTheDay == true }.toSet()
        val batches = plan.filter { e -> e.cookOn != null && (e.source as? MealSource.FromRecipe)?.recipeId.let { it != null && it !in fresh } }.groupBy { it.source to it.cookOn }
        val meals = mutableListOf<PlanEntry>()
        val leftOut = mutableListOf<PlanEntry>()
        // A meal out or one from a container needs nothing bought, so it isn't counted either way.
        plan.filter { it.cookedOn == null && it.source is MealSource.FromRecipe }.sortedBy { it.date }.forEach { e ->
            val inRange = e.date in from..to
            val batch = batches[e.source to e.cookOn]
            val cook = batch?.minOf { it.date } ?: e.date
            val made = batch?.any { it.cookedOn != null || it.id in eaten } == true
            val buy = when {
                to < today -> inRange
                everything -> inRange || cook in from..to
                made -> false
                cook < today -> inRange && e.date >= today
                else -> cook in from..to
            }
            if (buy) meals += e else if (inRange) leftOut += e
        }
        return Pick(meals, leftOut)
    }
}
