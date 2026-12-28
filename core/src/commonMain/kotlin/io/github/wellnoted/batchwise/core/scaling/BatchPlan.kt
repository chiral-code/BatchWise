package io.github.wellnoted.batchwise.core.scaling

import io.github.wellnoted.batchwise.core.units.MeasureUnit
import io.github.wellnoted.batchwise.core.units.Quantity

/**
 * One person's share of a batch: [containers] identical portions. [servings]
 * is the multiple of the solved portion in all of them together, and
 * [amounts] what they had of single lines instead (the same as
 * [io.github.wellnoted.batchwise.core.household.Attendee.amounts]): each
 * replaces that line's total for these containers.
 */
data class PersonPortions(
    val personId: String,
    val solution: PortionSolution,
    val containers: Int,
    val servings: Double? = null,
    val amounts: Map<String, Quantity> = emptyMap(),
) {
    init {
        require(containers >= 0) { "negative containers" }
    }
}

/**
 * One ingredient of the cook. [household] is the amount as people count it ("about 1 large onion"),
 * scaled like [total]. [eatenFraction] is the part that ends up on the plate;
 * the rest (a soak poured off) is still bought and measured.
 */
data class BatchLine(
    val name: String,
    val prep: String?,
    val total: Quantity?,
    val totalGrams: Double?,
    val household: String? = null,
    val eatenFraction: Double = 1.0,
)

/** Part of one line the recipe lists that these portions don't use: [left] of [listed] stays over. */
data class LineLeftover(val name: String, val listed: Quantity, val used: Quantity, val left: Quantity, val leftGrams: Double?)

/**
 * How much of the recipe as written these portions use. A recipe lists the whole
 * batch ([servings] of it); a cook for fewer people uses part. [usedFraction] is
 * by weight, 1 when the portions use all of it or more.
 */
data class BatchUse(val servings: Double, val usedFraction: Double, val leftovers: List<LineLeftover>) {
    /** True when the cook makes only part of what the recipe lists. */
    val partial: Boolean get() = leftovers.isNotEmpty() && usedFraction < PARTIAL_BELOW

    companion object {
        /** Using 90% or more of the listed amounts is the whole recipe, give or take rounding. */
        const val PARTIAL_BELOW = 0.9

        /** A line has something left over when these portions use less than this part of it. */
        const val LEFTOVER_BELOW = 0.9
    }
}

/**
 * The whole cook: summed ingredient quantities for everyone's portions, plus a
 * packing list of who gets which containers.
 */
data class BatchPlan(val portions: List<PersonPortions>, val lines: List<BatchLine>) {

    val containerCount: Int get() = portions.sumOf { it.containers }

    /**
     * What's left of the recipe as written after these portions: each line's listed amount less
     * what they use. Meant for a recipe made fresh, where the cook is for the people eating that day
     * and not the whole batch.
     */
    fun use(): BatchUse {
        val resolved = portions.first().solution.resolved
        val recipe = resolved.recipe
        var listedG = 0.0
        var usedG = 0.0
        val leftovers = mutableListOf<LineLeftover>()
        lines.forEachIndexed { i, line ->
            val ing = resolved.lines[i].ingredient
            val unit = ing.unit
            val total = line.total
            if (ing.quantity == null || unit == null || total == null || ing.quantity <= 0) return@forEachIndexed
            val food = resolved.lines[i].food
            val listedGrams = food?.grams(Quantity(ing.quantity, unit))
            val usedGrams = line.totalGrams
            if (listedGrams != null && usedGrams != null) { listedG += listedGrams; usedG += minOf(usedGrams, listedGrams) }
            val left = ing.quantity - total.amount
            if (total.amount < ing.quantity * BatchUse.LEFTOVER_BELOW) {
                leftovers += LineLeftover(
                    ing.name, Quantity(ing.quantity, unit), total, Quantity(left, unit),
                    food?.grams(Quantity(left, unit)),
                )
            }
        }
        return BatchUse(recipe.servings, if (listedG > 0) usedG / listedG else 1.0, leftovers)
    }

    companion object {
        fun of(portions: List<PersonPortions>, precise: Boolean = false): BatchPlan {
            require(portions.isNotEmpty()) { "no portions" }
            val resolved = portions.first().solution.resolved
            require(portions.all { it.solution.resolved.recipe.id == resolved.recipe.id }) { "portions from different recipes" }

            val lines = resolved.lines.mapIndexed { i, l ->
                val ing = l.ingredient
                val unit = ing.unit
                val raw = portions.sumOf { p -> p.rawFor(i, unit) }
                if (ing.quantity == null || unit == null) {
                    BatchLine(ing.name, ing.prep, null, null, eatenFraction = ing.eatenFraction)
                } else {
                    val amount = if (precise) raw else SmartRounding.round(raw, unit, ing.role)
                    val q = Quantity(amount, unit)
                    val household = ing.measure?.takeIf { ing.quantity > 0 }?.scaled(amount / ing.quantity)
                    BatchLine(ing.name, ing.prep, q, l.food?.grams(q), household, ing.eatenFraction)
                }
            }
            return BatchPlan(portions, lines)
        }
    }
}

/** Line [i]'s total across these containers, in [unit] (the line's own): what they had of it, else the solved amount. */
private fun PersonPortions.rawFor(i: Int, unit: MeasureUnit?): Double {
    val had = solution.amountFor(i, amounts)
    if (had != null && unit != null) {
        val food = solution.resolved.lines[i].food
        val own = if (had.unit == unit) had.amount else food?.grams(had)?.let { g -> food.grams(Quantity(1.0, unit))?.let { g / it } }
        if (own != null) return own
    }
    return (solution.quantities()[i] ?: 0.0) * (servings ?: containers.toDouble())
}
