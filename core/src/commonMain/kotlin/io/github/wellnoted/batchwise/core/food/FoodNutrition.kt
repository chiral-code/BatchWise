package io.github.wellnoted.batchwise.core.food

import io.github.wellnoted.batchwise.core.nutrition.Nutrient

/**
 * Whether a food reports enough to size a portion from. Some USDA Foundation
 * foods (table salt, many spices) report no energy or macros at all: linking an
 * ingredient to one leaves that line out of every calorie and macro figure.
 */
object FoodNutrition {
    private val CORE = listOf(Nutrient.KCAL, Nutrient.PROTEIN, Nutrient.FAT, Nutrient.CARBS)

    /** Which of calories, protein, fat and carbs the food doesn't report. */
    fun missing(food: Food): List<Nutrient> = CORE.filterNot(food.per100g::isKnown)

    /** True when calories are unknown, or none of protein, fat and carbs is: it can't be used to size a portion. */
    fun unusable(food: Food): Boolean {
        val gaps = missing(food)
        return Nutrient.KCAL in gaps || (Nutrient.PROTEIN in gaps && Nutrient.FAT in gaps && Nutrient.CARBS in gaps)
    }

    /** True when something among calories, protein, fat and carbs isn't reported. */
    fun incomplete(food: Food): Boolean = missing(food).isNotEmpty()

    /** A sentence saying what's missing, or null when the food reports all four. */
    fun problem(food: Food): String? {
        val gaps = missing(food)
        if (gaps.isEmpty()) return null
        val what = if (gaps.size == CORE.size) "calories, protein, fat or carbs" else gaps.joinToString { it.name.lowercase().replace('_', ' ') }
        return "'${food.name}' (${food.id}) reports no $what" + if (unusable(food)) ", so a line linked to it adds nothing to calories or macros" else ""
    }

    /**
     * Foods from [candidates] to use instead of [food]: ones that report all four,
     * best first. SR Legacy and Branded rows come before Foundation, whose
     * rows are the ones with gaps.
     */
    fun alternatives(food: Food, candidates: Iterable<Food>, limit: Int = 3): List<Food> =
        candidates.filter { it.id != food.id && !incomplete(it) }
            .sortedBy { c -> when (c.source?.dataType) { "sr_legacy" -> 0; "branded" -> 1; null -> 2; else -> 3 } }
            .take(limit)
}
