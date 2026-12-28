package io.github.wellnoted.batchwise.core.recipe

import io.github.wellnoted.batchwise.core.food.Food
import io.github.wellnoted.batchwise.core.food.FoodCatalog
import io.github.wellnoted.batchwise.core.nutrition.Nutrient
import io.github.wellnoted.batchwise.core.nutrition.Nutrients
import io.github.wellnoted.batchwise.core.units.Quantity

/** One ingredient line with its food, its weight and its nutrients for a single base serving. */
data class ResolvedLine(
    val ingredient: RecipeIngredient,
    val food: Food?,
    /** Grams in one base serving, or null when it can't be measured or converted. */
    val gramsPerServing: Double?,
    /** What is eaten of this line in one base serving: the line's nutrients times its [RecipeIngredient.eatenFraction]. */
    val nutrientsPerServing: Nutrients,
) {
    /** The nutrients of [grams] of this line's food that end up on the plate; zero without a food. */
    fun eatenNutrients(grams: Double): Nutrients =
        if (food == null) Nutrients.ZERO else food.nutrientsFor(grams) * ingredient.eatenFraction
}

enum class ResolveIssue {
    UNMATCHED_FOOD,
    UNMEASURED,
    UNCONVERTIBLE_UNIT,

    /** Linked to a food whose calories aren't known (e.g. a household food added without a label). */
    NO_NUTRITION,
}

data class ResolveWarning(val index: Int, val ingredient: String, val issue: ResolveIssue, val foodId: String? = null) {
    /** What is wrong with the line, for people and agents: "Salt: its food (usda:321505) reports no calories". */
    fun describe(): String = "$ingredient: " + when (issue) {
        ResolveIssue.UNMATCHED_FOOD -> if (foodId != null) "its food id $foodId doesn't exist" else "not linked to a food"
        ResolveIssue.UNMEASURED -> "no amount"
        ResolveIssue.UNCONVERTIBLE_UNIT -> "its unit can't be converted to grams for ${foodId ?: "its food"}"
        ResolveIssue.NO_NUTRITION -> "its food ($foodId) reports no calories"
    }
}

/**
 * A recipe joined with the food catalog. This is the input to scaling and to
 * nutrition display.
 */
data class ResolvedRecipe(
    val recipe: Recipe,
    val lines: List<ResolvedLine>,
    val warnings: List<ResolveWarning>,
) {
    val perServing: Nutrients = Nutrients.sum(lines.map { it.nutrientsPerServing })

    /**
     * The relative gap between the computed and the source-declared kcal, or
     * null when the source declared none.
     */
    val declaredKcalDeviation: Double?
        get() = recipe.declaredNutritionPerServing?.kcal?.takeIf { it > 0 }?.let { (perServing.kcal - it) / it }

    /**
     * The lines that add nothing to calories and macros, and why: not linked, a
     * food id that resolves to nothing, a unit that can't be converted, or a
     * food that reports no energy. Lines with no amount ("to taste") aren't
     * here: they're not a gap to fix.
     */
    val gaps: List<ResolveWarning> get() = warnings.filter { it.issue != ResolveIssue.UNMEASURED }

    companion object {
        fun resolve(recipe: Recipe, catalog: FoodCatalog): ResolvedRecipe {
            val warnings = mutableListOf<ResolveWarning>()
            val lines = recipe.ingredients.mapIndexed { i, ing ->
                val food = ing.foodId?.let(catalog::food)
                val grams = when {
                    food == null -> {
                        warnings += ResolveWarning(i, ing.name, ResolveIssue.UNMATCHED_FOOD, ing.foodId); null
                    }
                    ing.quantity == null || ing.unit == null -> {
                        warnings += ResolveWarning(i, ing.name, ResolveIssue.UNMEASURED); null
                    }
                    else -> food.grams(Quantity(ing.quantity, ing.unit)).also {
                        if (it == null) warnings += ResolveWarning(i, ing.name, ResolveIssue.UNCONVERTIBLE_UNIT, food.id)
                        else if (!food.per100g.isKnown(Nutrient.KCAL)) warnings += ResolveWarning(i, ing.name, ResolveIssue.NO_NUTRITION, food.id)
                    }
                }?.let { it / recipe.servings }
                ResolvedLine(
                    ingredient = ing,
                    food = food,
                    gramsPerServing = grams,
                    nutrientsPerServing = if (food != null && grams != null) food.nutrientsFor(grams) * ing.eatenFraction else Nutrients.ZERO,
                )
            }
            return ResolvedRecipe(recipe, lines, warnings)
        }
    }
}
