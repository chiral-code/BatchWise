package io.github.wellnoted.batchwise.server

import io.github.wellnoted.batchwise.core.food.Food
import io.github.wellnoted.batchwise.core.food.FoodNutrition

/**
 * Checks a food before an ingredient is linked to it. A food that reports no
 * calories, or none of protein, fat and carbs (table salt in USDA's Foundation
 * data, many spices), leaves its line out of every calorie and macro figure, so
 * the portion math calls that line "not linked". Better caught here than found later.
 */

/** Foods to use instead of [food] (same name, all four of calories, protein, fat and carbs reported), SR Legacy and Branded first. */
fun BatchWiseService.nutritionAlternatives(food: Food, limit: Int = 3): List<Food> {
    val catalog = catalog()
    val query = food.name.substringBefore(',').ifBlank { food.name }
    return FoodNutrition.alternatives(food, searchFoods(query, 12).mapNotNull { catalog.food(it.foodId) }, limit)
}

private fun BatchWiseService.alternativesText(food: Food): String {
    val alt = nutritionAlternatives(food)
    return if (alt.isEmpty()) "Search for one with full nutrition (search_foods; an SR Legacy or Branded match usually has it), or add_food with the label's numbers."
    else "Use one that reports all of them instead: " + alt.joinToString("; ") { "${it.id} (${it.name}, ${it.per100g.kcal.toInt()} kcal/100 g)" } + "."
}

/**
 * Refuses a food that can't size a portion, naming better ones; [allowIncomplete] links it anyway.
 * Returns a warning for a food that only misses some nutrients (still linked), or null when it reports all four.
 */
fun BatchWiseService.checkFoodForLink(food: Food, allowIncomplete: Boolean, forName: String? = null): String? {
    val problem = FoodNutrition.problem(food) ?: return null
    val of = if (forName != null) " for '$forName'" else ""
    if (FoodNutrition.unusable(food) && !allowIncomplete) {
        throw IllegalArgumentException("Not linked$of: $problem. ${alternativesText(food)} To link it anyway, pass allow_incomplete=true. Nothing was saved.")
    }
    return "$problem. ${alternativesText(food)}"
}
