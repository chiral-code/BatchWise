package io.github.wellnoted.batchwise.core.recipe

import io.github.wellnoted.batchwise.core.Fixtures
import io.github.wellnoted.batchwise.core.food.Food
import io.github.wellnoted.batchwise.core.food.FoodNutrition
import io.github.wellnoted.batchwise.core.food.FoodSource
import io.github.wellnoted.batchwise.core.food.FoodTrait
import io.github.wellnoted.batchwise.core.food.MapFoodCatalog
import io.github.wellnoted.batchwise.core.macros.MacroTarget
import io.github.wellnoted.batchwise.core.nutrition.Nutrients
import io.github.wellnoted.batchwise.core.scaling.BatchPlan
import io.github.wellnoted.batchwise.core.scaling.PersonPortions
import io.github.wellnoted.batchwise.core.scaling.PortionSolver
import io.github.wellnoted.batchwise.core.scaling.rounded
import io.github.wellnoted.batchwise.core.units.MeasureUnit
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PrepTextTest {
    @Test
    fun amountsInTheLiverRecipesPrepAreFound() {
        listOf(
            "1.88 lb, sliced about 1/2 inch thick, membrane trimmed", "about 1 cup, half for soaking the liver, half for the mash",
            "2 large, thinly sliced", "about 1/3 cup, for dredging", "about 4 tbsp, split between pan and mash", "one 10 oz bag",
            "3 cloves, minced", "juice of 1 lemon",
        ).forEach { assertNotNull(PrepText.amountIn(it), "should flag: $it") }
    }

    @Test
    fun preparationAloneIsNotFlagged() {
        listOf(
            "thinly sliced", "peeled and cut in chunks (Butter Gold potatoes work too)", "plus black pepper, to taste", "cut into 1-inch pieces",
            "sliced 1/2 inch thick", "cooked 15 minutes", "finely chopped", "cut in a large dice",
        ).forEach { assertNull(PrepText.amountIn(it), "should not flag: $it") }
    }

    @Test
    fun aRecipeNamesEachIngredientWithAnAmountInItsPrep() {
        val recipe = Fixtures.bowl.copy(ingredients = listOf(RecipeIngredient("Garlic", quantity = 9.0, unit = MeasureUnit.G, prep = "3 cloves, minced"), RecipeIngredient("Onion", prep = "diced")))
        val w = PrepText.warnings(recipe).single()
        assertTrue(w.startsWith("Garlic:") && "3 cloves" in w && "measure" in w)
    }
}

class HouseholdMeasureTest {
    @Test
    fun scalesWithThePortionAndRoundsToSomethingYouCanCount() {
        val onions = HouseholdMeasure(2.0, "large onion")
        assertEquals("2 large onions", onions.scaled(1.0))
        assertEquals("about 1 large onion", onions.scaled(0.45))
        assertEquals("½ large onion", onions.scaled(0.25))
        assertEquals("about ½ large onion", onions.scaled(0.3))
        assertEquals("3 cloves", HouseholdMeasure(3.0, "clove").scaled(1.0))
        assertEquals("¾ clove", HouseholdMeasure(3.0, "clove").scaled(0.25))
        assertEquals("about 1½ cloves", HouseholdMeasure(3.0, "clove").scaled(0.45))
        assertEquals("1 lemon", HouseholdMeasure(1.0, "lemon").scaled(1.0))
        assertEquals("bunches", HouseholdMeasure.plural("bunch"))
        assertEquals("2 leaves", HouseholdMeasure(1.0, "leaf").scaled(2.0))
    }

    @Test
    fun savedOnlyWhenSetAndRoundTrips() {
        val json = Json { encodeDefaults = false }
        val plain = RecipeIngredient("Salt", quantity = 5.0, unit = MeasureUnit.G)
        assertFalse("measure" in json.encodeToString(RecipeIngredient.serializer(), plain))
        assertFalse("eatenFraction" in json.encodeToString(RecipeIngredient.serializer(), plain))
        val full = plain.copy(measure = HouseholdMeasure(1.0, "tsp"), eatenFraction = 0.5)
        assertEquals(full, json.decodeFromString(RecipeIngredient.serializer(), json.encodeToString(RecipeIngredient.serializer(), full)))
    }
}

/** The liver-and-onions case: a Foundation salt with no values, a soak that's poured off, and a recipe cooked for 2 of 4 servings. */
class LiverCaseTest {
    private val saltNoData = Food(
        "usda:321505", "Salt, table, iodized", Nutrients.of(null, null, null, null),
        source = FoodSource("usda", 321505, "foundation"),
    )
    private val srSalt = Food("usda:173468", "Salt, table", Nutrients.of(0.0, 0.0, 0.0, 0.0), source = FoodSource("usda", 173468, "sr_legacy"))
    private val milk = Food("milk", "Buttermilk", Nutrients(kcal = 40.0, proteinG = 3.3, fatG = 1.1, carbsTotalG = 4.8), densityGPerMl = 1.0, traits = setOf(FoodTrait.DAIRY))
    private val catalog = MapFoodCatalog(listOf(Fixtures.chicken, Fixtures.rice, Fixtures.broccoli, saltNoData, srSalt, milk))

    private fun recipe(soakEaten: Double = 1.0) = Recipe(
        "liver", "Liver", 4.0,
        listOf(
            RecipeIngredient("Liver", "chicken", 800.0, MeasureUnit.G, role = Role.PROTEIN),
            RecipeIngredient("Buttermilk to soak", "milk", 200.0, MeasureUnit.ML, role = Role.FLAVOR, eatenFraction = soakEaten),
            RecipeIngredient("Rice", "rice", 800.0, MeasureUnit.G, role = Role.CARB),
            RecipeIngredient("Broccoli", "broccoli", 400.0, MeasureUnit.G, role = Role.VEG, measure = HouseholdMeasure(2.0, "head")),
            RecipeIngredient("Salt", "usda:321505", 5.0, MeasureUnit.G, role = Role.FLAVOR),
        ),
    )

    @Test
    fun theUnlinkedReasonNamesTheIngredientAndItsFood() {
        val resolved = ResolvedRecipe.resolve(recipe(), catalog)
        val reason = PortionSolver.chooseBasis(resolved)!!.reason
        assertTrue("Salt" in reason && "usda:321505" in reason, reason)
        assertEquals(listOf(ResolveIssue.NO_NUTRITION), resolved.gaps.map { it.issue })
    }

    @Test
    fun aFoodWithNothingReportedIsUnusableAndAnSrLegacyMatchIsOffered() {
        assertTrue(FoodNutrition.unusable(saltNoData))
        assertTrue(FoodNutrition.problem(saltNoData)!!.contains("usda:321505"))
        assertFalse(FoodNutrition.incomplete(srSalt))
        assertEquals(listOf(srSalt), FoodNutrition.alternatives(saltNoData, listOf(saltNoData, srSalt)))
        // Calories known but no macros at all can't size a portion either; one macro missing is only incomplete.
        assertTrue(FoodNutrition.unusable(Food("x", "x", Nutrients.of(100.0, null, null, null))))
        val partial = Food("y", "y", Nutrients.of(100.0, 5.0, null, 10.0))
        assertTrue(FoodNutrition.incomplete(partial) && !FoodNutrition.unusable(partial))
    }

    @Test
    fun discardedPartOfALineLeavesThePlateWeightAndTheNutrients() {
        val target = MacroTarget(kcal = 600.0, proteinG = 40.0, carbsG = 60.0, fatG = 20.0)
        val all = PortionSolver.solve(ResolvedRecipe.resolve(recipe(), catalog), target).rounded(precise = true)
        val poured = PortionSolver.solve(ResolvedRecipe.resolve(recipe(0.0), catalog), target).rounded(precise = true)
        val soak = poured.lines[1]
        assertNotNull(soak.grams)
        assertEquals(0.0, soak.eatenGrams!!, 1e-9)
        assertEquals(poured.lines.sumOf { it.grams ?: 0.0 } - soak.grams!!, poured.plateGrams, 1e-9, "the soak isn't in the weight")
        assertEquals(all.lines.sumOf { it.grams ?: 0.0 }, all.plateGrams, 1e-9, "a fully eaten recipe weighs what it lists")
        assertTrue(poured.plateGrams < poured.lines.sumOf { it.grams ?: 0.0 })
        assertEquals(0.0, ResolvedRecipe.resolve(recipe(0.0), catalog).lines[1].nutrientsPerServing.kcal, 1e-9, "a poured-off soak adds no calories")
        assertTrue(ResolvedRecipe.resolve(recipe(), catalog).lines[1].nutrientsPerServing.kcal > 0)
        // Half poured off counts half.
        val half = PortionSolver.solve(ResolvedRecipe.resolve(recipe(0.5), catalog), target).rounded(precise = true)
        assertEquals(0.5, half.lines[1].eatenFraction)
    }

    @Test
    fun theHouseholdMeasureScalesWithEachPersonsAmount() {
        val resolved = ResolvedRecipe.resolve(recipe(), catalog)
        val one = PortionSolver.solve(resolved, MacroTarget(600.0, 40.0, 60.0, 20.0))
        val plan = BatchPlan.of(listOf(PersonPortions("a", one, 1)), precise = true)
        val line = plan.lines[3]
        assertNotNull(line.household)
        val ratio = line.total!!.amount / 400.0
        assertEquals(HouseholdMeasure(2.0, "head").scaled(ratio), line.household)
        assertNull(plan.lines[0].household)
    }

    @Test
    fun aCookForPartOfTheServingsSaysWhatIsLeft() {
        val resolved = ResolvedRecipe.resolve(recipe(), catalog)
        val one = PortionSolver.solve(resolved, MacroTarget(600.0, 40.0, 60.0, 20.0))
        val use = BatchPlan.of(listOf(PersonPortions("a", one, 1)), precise = true).use()
        assertTrue(use.partial, "one portion of a four-serving recipe is part of it")
        val liver = use.leftovers.first { it.name == "Liver" }
        assertEquals(800.0, liver.listed.amount, 1e-9)
        assertEquals(800.0 - liver.used.amount, liver.left.amount, 1e-6)
        assertTrue(liver.left.amount > 400.0 && liver.leftGrams!! > 400.0)

        val everyone = BatchPlan.of(listOf(PersonPortions("a", one, 4)), precise = true).use()
        assertFalse(everyone.partial, "four portions is the whole recipe")
    }
}
