package io.github.wellnoted.batchwise.core.property

import io.github.wellnoted.batchwise.core.importing.IngredientLineParser
import io.github.wellnoted.batchwise.core.importing.web.SchemaOrgRecipeParser
import io.github.wellnoted.batchwise.core.units.MeasureUnit
import kotlin.math.abs
import kotlin.test.Test

/** What a recipe site may put in front of the importer, made from the pieces real lines are made of. */
class ImportPropertiesTest {
    private val pieces = listOf(
        "1", "2", "10", "400", "0", "½", "1½", "1/2", "1 1/2", "1-1/2", "2-3", "2 – 3", "1/0", "0/2", "1.5", "1,5", "1,000", ".5", "99999999999999999999", "1e400",
        "cup", "cups", "g", "kg", "ml", "tbsp", "Tbsp.", "tsp", "oz", "fl oz", "lb", "can", "cans", "pinch", "x", "of", "a", "an", "about", "plus", "or", "to",
        "flour", "olive oil", "black beans", "large eggs", "(", ")", "(400 g)", "(14.5 oz)", ",", "chopped", "to taste", "*", "•", "-", "/", "\u00a0", "&amp;", "é", "🍅", "\"", "<b>",
    )

    @Test
    fun anyIngredientLineIsReadWithoutTrouble() = property(100000) { t ->
        val line = t.list(7) { t.of(pieces) + t.of(" ", "", "  ") }.joinToString("")
        val r = IngredientLineParser.parse(line)
        val q = r.quantity
        when {
            q != null && (!q.isFinite() || q < 0) -> "'$line' is $q"
            r.name.isBlank() && line.any { it.isLetter() } -> "'$line' has no name: $r"
            else -> null
        }
    }

    @Test
    fun aPlainlyWrittenAmountIsReadBack() = property(20000) { t ->
        val whole = t.pick(12); val den = t.of(1, 2, 3, 4, 8); val num = if (den == 1) 0 else 1 + t.pick(den - 1)
        val want = whole + num.toDouble() / den
        if (want == 0.0) return@property null
        val amount = when {
            num == 0 -> "$whole"
            den == 2 && t.flip() -> (if (whole == 0) "" else "$whole") + ".5"
            whole == 0 -> "$num/$den"
            else -> "$whole" + t.of(" ", "-", " and ", " & ") + "$num/$den"
        }
        val (word, unit) = t.of("cups" to MeasureUnit.CUP, "tbsp" to MeasureUnit.TBSP, "tsp" to MeasureUnit.TSP, "g" to MeasureUnit.G, "oz" to MeasureUnit.OZ, "lb" to MeasureUnit.LB)
        val line = "$amount $word ${t.of("rice", "red lentils", "tomatoes, chopped")}"
        val r = IngredientLineParser.parse(line)
        if (r.unit != unit || abs((r.quantity ?: 0.0) - want) > 0.01) "'$line' is ${r.quantity} ${r.unit}" else null
    }

    @Test
    fun anyRecipeDataIsReadOrRefusedNicely() = property(20000) { t ->
        fun value(depth: Int): String = when (t.pick(if (depth > 2) 6 else 9)) {
            0 -> "null"; 1 -> "\"\""; 2 -> "\"${t.of("4 servings", "PT1H30M", "PT", "P1DT", "-3", "1e999", "450 kcal", "Bean soup", "PT99999999999H")}\""; 3 -> t.of("0", "-1", "4", "1e300"); 4 -> "true"; 5 -> "\"2 cups rice\""
            6 -> "[" + t.list(3) { value(depth + 1) }.joinToString(",") + "]"
            7 -> "{\"@type\":${t.of("\"HowToStep\"", "\"NutritionInformation\"", "\"HowToSection\"", "[\"Recipe\"]")},\"text\":${value(depth + 1)},\"itemListElement\":${value(depth + 1)},\"calories\":${value(depth + 1)}}"
            else -> "{\"@value\":${value(depth + 1)},\"url\":${value(depth + 1)}}"
        }
        val fields = listOf("name", "recipeYield", "recipeIngredient", "recipeInstructions", "prepTime", "totalTime", "cookTime", "nutrition", "image", "keywords", "recipeCategory", "description", "author")
        val body = fields.filter { t.pick(4) > 0 }.joinToString(",") { "\"$it\":${value(0)}" }
        val html = "<html><script type=\"application/ld+json\">{\"@type\":\"Recipe\"${if (body.isEmpty()) "" else ",$body"}}</script></html>"
        try { SchemaOrgRecipeParser.parse(html); null } catch (e: Exception) { "$html\nthrew $e" }
    }
}
