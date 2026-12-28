package io.github.wellnoted.batchwise.core.planning

import io.github.wellnoted.batchwise.core.household.IsoDate
import io.github.wellnoted.batchwise.core.household.IsoDates
import io.github.wellnoted.batchwise.core.household.MealSource
import io.github.wellnoted.batchwise.core.household.PlanEntry
import io.github.wellnoted.batchwise.core.inventory.ShelfCategory
import io.github.wellnoted.batchwise.core.inventory.ShelfLife
import io.github.wellnoted.batchwise.core.recipe.Recipe

/** Which day each planned meal is cooked, the same on every screen whatever days it shows. */
object CookDays {
    private const val DAYS_AROUND = 28

    /**
     * The days of the plan to read to work out the meals from [from] to [to]: enough to see the rest of
     * their batches. It starts on a Monday, so a day and the week it's in get the same answer.
     */
    fun window(from: IsoDate, to: IsoDate): Pair<IsoDate, IsoDate> =
        IsoDates.plusDays(IsoDates.monday(from), -DAYS_AROUND) to IsoDates.plusDays(to, DAYS_AROUND)

    /**
     * The day each recipe meal in [plan] is cooked, by entry id. [plan] is one household's or trip's meals,
     * read over [window].
     *
     * A meal already cooked keeps the day it was cooked, and one made fresh is cooked on its own day. Meals
     * planned as a batch ([PlanEntry.cookOn]) are cooked on the first day the batch still has a meal, so it
     * follows when that first meal comes off the plan. Any other meal is eaten from the latest cook before
     * it while that keeps in the fridge, and otherwise starts a new one.
     */
    fun of(plan: List<PlanEntry>, recipe: (String) -> Recipe?): Map<String, IsoDate> {
        val out = HashMap<String, IsoDate>()
        plan.filter { it.source is MealSource.FromRecipe }.groupBy { (it.source as MealSource.FromRecipe).recipeId }.forEach { (id, meals) ->
            val r = recipe(id)
            if (r?.prep?.onTheDay == true) {
                meals.forEach { out[it.id] = it.cookedOn ?: it.date }
                return@forEach
            }
            val keeps = ShelfLife.keepDays(ShelfCategory.LEFTOVERS, null, r).fridge ?: ShelfCategory.LEFTOVERS.days.fridge!!
            val batches = meals.filter { it.cookOn != null }.groupBy { it.cookOn }.mapValues { (_, es) -> es.minOf { it.date } }
            val cooks = (batches.values + meals.mapNotNull { it.cookedOn }).toMutableSet()
            meals.sortedBy { it.date }.forEach { e ->
                out[e.id] = e.cookedOn ?: batches[e.cookOn]
                    ?: cooks.filter { it <= e.date && IsoDates.daysBetween(it, e.date) <= keeps }.maxOrNull()
                    ?: e.date.also { cooks += it }
            }
        }
        return out
    }

    /**
     * The day each meal's ingredients are used, for telling whether food at home keeps until then: its cook day,
     * or [today] when that has gone by and it still isn't cooked. [plan] is read as in [of].
     */
    fun usedOn(plan: List<PlanEntry>, today: IsoDate, recipe: (String) -> Recipe?): (PlanEntry) -> IsoDate {
        val days = of(plan, recipe)
        return { e -> minOf(e.date, maxOf(days[e.id] ?: e.date, today)) }
    }

    /** [entries] as one batch, cooked on the first of their days, when they're one recipe over several days that isn't made fresh. */
    fun asBatch(entries: List<PlanEntry>, recipe: (String) -> Recipe?): List<PlanEntry> {
        val first = entries.minOfOrNull { it.date } ?: return entries
        val source = entries.map { it.source }.distinct().singleOrNull() as? MealSource.FromRecipe ?: return entries
        return if (recipe(source.recipeId)?.prep?.onTheDay == true || entries.all { it.date == first }) entries else entries.map { it.copy(cookOn = first) }
    }
}
