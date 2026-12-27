package io.github.wellnoted.batchwise.core.recipe

/**
 * An ingredient's `prep` is for preparation only ("thinly sliced", "peeled and
 * cut in chunks"). An amount in it ("1.88 lb", "2 large", "3 cloves", "juice of 1
 * lemon") is written for the whole recipe and doesn't scale with the portion,
 * so beside a scaled quantity it contradicts it. This finds such amounts.
 */
object PrepText {
    private const val NUMBER = """(?:\d+(?:[.,]\d+)?(?:\s*/\s*\d+)?|\d*\s*[¼½¾⅐-⅞]|\b(?:one|two|three|four|five|six|seven|eight|nine|ten|eleven|twelve|half|dozen)\b)"""

    /** Words that make a number an amount. Sizes of cuts ("1/2 inch thick", "1 cm") and times ("15 minutes") aren't amounts. */
    private const val UNIT = """(?:lbs?|pounds?|oz|ounces?|kg|kilos?|kilograms?|grams?|g|mg|ml|millilit(?:er|re)s?|l|lit(?:er|re)s?|cups?|c|tbsp|tablespoons?|tsp|teaspoons?|fl\.?\s*oz|pints?|quarts?|gallons?""" +
        """|cloves?|large|medium|small|whole|heads?|bunch(?:es)?|sprigs?|stalks?|ribs?|slices?|sticks?|bags?|cans?|packages?|packs?|jars?|bottles?|boxes|box|cubes?|pinch(?:es)?|dashes|dash|handfuls?|knobs?|pieces?)\b"""

    private val AMOUNT = Regex("""(?<![\w.])(?:about|approx\.?|approximately|around|roughly|~)?\s*$NUMBER\s*(?:-\s*$NUMBER\s*)?(?:$UNIT)""", RegexOption.IGNORE_CASE)

    /** "juice of 1 lemon", "zest of 2 limes": a count of the fruit itself. */
    private val OF_COUNT = Regex("""\b(?:juice|zest|peel)\s+of\s+$NUMBER\b""", RegexOption.IGNORE_CASE)

    /** The amount found in [prep] ("2 large", "juice of 1 lemon"), or null when it's preparation only. */
    fun amountIn(prep: String?): String? {
        if (prep.isNullOrBlank()) return null
        return (OF_COUNT.find(prep) ?: AMOUNT.find(prep))?.value?.trim()
    }

    /**
     * A warning for each ingredient of [recipe] whose prep holds an amount, worded for the
     * person or agent who wrote it. Empty when every prep is preparation only.
     */
    fun warnings(recipe: Recipe): List<String> = recipe.ingredients.mapNotNull { ing ->
        amountIn(ing.prep)?.let { found ->
            "${ing.name}: prep \"${ing.prep}\" holds an amount (\"$found\") for the whole recipe, which won't scale with the portion. " +
                "Keep prep to preparation (\"thinly sliced\"); put the amount in quantity and unit" +
                (if (ing.measure == null) ", and a count people use (2 large onions, 3 cloves) in measure {count, unit}." else ".")
        }
    }
}
