package io.github.wellnoted.batchwise.server

import io.github.wellnoted.batchwise.core.food.Food
import io.github.wellnoted.batchwise.core.food.FoodSource
import io.github.wellnoted.batchwise.core.food.FoodTrait
import io.github.wellnoted.batchwise.core.household.Attendee
import io.github.wellnoted.batchwise.core.household.MealSource
import io.github.wellnoted.batchwise.core.household.PlanEntry
import io.github.wellnoted.batchwise.core.nutrition.Nutrients
import io.github.wellnoted.batchwise.core.people.Person
import io.github.wellnoted.batchwise.core.people.PersonKind
import io.github.wellnoted.batchwise.core.recipe.HouseholdMeasure
import io.github.wellnoted.batchwise.core.recipe.PrepStyle
import io.github.wellnoted.batchwise.core.recipe.Recipe
import io.github.wellnoted.batchwise.core.recipe.RecipeIngredient
import io.github.wellnoted.batchwise.core.recipe.Role
import io.github.wellnoted.batchwise.core.state.Change
import io.github.wellnoted.batchwise.core.units.MeasureUnit
import io.github.wellnoted.batchwise.server.auth.Principal
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The liver-and-onions case on invented foods: a recipe whose every ingredient has a foodId, one of them a food
 * that reports no nutrition, cooked fresh for 2 of 4 servings with part of one line poured off.
 */
class RecipeGapsToolsTest {
    private val admin = Principal.admin("x", "x")
    private val liver = Food("food:liver", "Beef liver, raw", Nutrients(kcal = 135.0, proteinG = 20.4, fatG = 3.6, carbsTotalG = 3.9), traits = setOf(FoodTrait.RED_MEAT), traitsVerified = false, defaultRole = Role.PROTEIN)
    private val onion = Food("food:onion", "Onions, yellow, raw", Nutrients(kcal = 38.0, proteinG = 0.8, fatG = 0.1, carbsTotalG = 8.6), defaultRole = Role.VEG)
    private val buttermilk = Food("food:buttermilk", "Buttermilk", Nutrients(kcal = 40.0, proteinG = 3.3, fatG = 1.1, carbsTotalG = 4.8), densityGPerMl = 1.0, defaultRole = Role.FLAVOR)
    private val saltNoData = Food("food:salt-foundation", "Salt, table, iodized", Nutrients.of(null, null, null, null), source = FoodSource("usda", 321505, "foundation"))
    private val saltFull = Food("food:salt-table", "Salt, table", Nutrients.of(0.0, 0.0, 0.0, 0.0), source = FoodSource("usda", 173468, "sr_legacy"))

    private val recipe = Recipe(
        "liver", "Liver and onions", 4.0,
        listOf(
            RecipeIngredient("Beef liver", liver.id, 800.0, MeasureUnit.G, prep = "1.88 lb, sliced", role = Role.PROTEIN),
            RecipeIngredient("Buttermilk", buttermilk.id, 240.0, MeasureUnit.ML, prep = "half to soak the liver", role = Role.FLAVOR, eatenFraction = 0.5),
            RecipeIngredient("Yellow onions", onion.id, 400.0, MeasureUnit.G, prep = "2 large, thinly sliced", role = Role.VEG, measure = HouseholdMeasure(2.0, "large onion")),
            RecipeIngredient("Salt", saltNoData.id, 5.0, MeasureUnit.G, role = Role.FLAVOR),
        ),
        prep = PrepStyle.FRESH,
    )
    private val dinner = PlanEntry("d1", "2026-12-17", "dinner", MealSource.FromRecipe(recipe.id), listOf(Attendee("thomas"), Attendee("ande")))

    private fun harness() = ToolHarness("2026-12-17T08:00:00").also { h ->
        runBlocking {
            h.service.submit(admin, "seed", listOf(
                Change.UpsertPerson(Person("thomas", "Thomas", kcalOverride = 2200.0)),
                Change.UpsertPerson(Person("ande", "Ande", kcalOverride = 1200.0)),
                Change.UpsertPerson(Person("mo", "Mo", PersonKind.FRIEND, kcalOverride = 1200.0)),
                Change.UpsertFood(liver), Change.UpsertFood(onion), Change.UpsertFood(buttermilk), Change.UpsertFood(saltNoData), Change.UpsertFood(saltFull),
                Change.UpsertRecipe(recipe), Change.UpsertPlanEntry(dinner),
            ))
        }
    }

    private fun kcalNote(r: ToolHarness.Reply) = r.obj

    @Test
    fun getRecipeNamesTheIngredientThatAddsNothingAndHowToFixIt() {
        harness().run { call, _, _ ->
            val r = call("get_recipe", """{"id":"liver","people":["thomas","ande"],"date":"2026-12-17","occasion":"dinner"}""").obj
            val gap = r["ingredientGaps"]!!.jsonArray.single().jsonObject
            assertEquals("Salt", gap["name"]!!.jsonPrimitive.content)
            assertEquals("no_nutrition", gap["issue"]!!.jsonPrimitive.content)
            assertTrue(saltFull.id in gap["fix"]!!.jsonPrimitive.content, "offers the SR Legacy salt: ${gap["fix"]}")
            val thomas = r["portions"]!!.jsonArray[0].jsonObject
            val reason = thomas["basisReason"]!!.jsonPrimitive.content
            assertTrue("Salt" in reason && saltNoData.id in reason, reason)
            assertEquals("Salt", thomas["gaps"]!!.jsonArray.single().jsonObject["name"]!!.jsonPrimitive.content)
        }
    }

    @Test
    fun thePortionShowsTheHouseholdAmountAndLeavesThePouredOffPartOutOfThePlate() {
        harness().run { call, _, _ ->
            val p = call("get_recipe", """{"id":"liver","people":["thomas"],"date":"2026-12-17","occasion":"dinner"}""").obj["portions"]!!.jsonArray[0].jsonObject
            val onionLine = p["lines"]!!.jsonArray[2].jsonObject
            assertTrue(onionLine["household"]!!.jsonPrimitive.content.endsWith("onion") || onionLine["household"]!!.jsonPrimitive.content.endsWith("onions"), onionLine.toString())
            assertTrue(onionLine["text"]!!.jsonPrimitive.content.contains("(${onionLine["household"]!!.jsonPrimitive.content})"))
            val soak = p["lines"]!!.jsonArray[1].jsonObject
            assertEquals(0.5, soak["eatenFraction"]!!.jsonPrimitive.content.toDouble())
            val all = p["lines"]!!.jsonArray.sumOf { it.jsonObject["amount"]?.jsonPrimitive?.content?.toDouble() ?: 0.0 }
            assertTrue(p["plateGrams"]!!.jsonPrimitive.content.toDouble() < all, "plate weight is less than the sum of the lines")
        }
    }

    @Test
    fun aFreshRecipeCookedForPartOfTheBatchSaysWhatIsLeft() {
        harness().run { call, _, _ ->
            val r = call("get_recipe", """{"id":"liver","people":["thomas","ande"],"date":"2026-12-17","occasion":"dinner"}""").obj
            val batch = r["batch"]!!.jsonObject
            assertEquals(4.0, batch["recipeServings"]!!.jsonPrimitive.content.toDouble())
            assertTrue(batch["usedPercent"]!!.jsonPrimitive.content.toInt() < 90)
            val liverLeft = batch["leftovers"]!!.jsonArray.map { it.jsonObject }.first { it["name"]!!.jsonPrimitive.content == "Beef liver" }
            assertTrue(liverLeft["amount"]!!.jsonPrimitive.content.toDouble() > 200.0, liverLeft.toString())
            assertTrue("fridge" in batch["note"]!!.jsonPrimitive.content)

            val plan = call("get_plan", """{"from":"2026-12-17"}""").json.jsonArray
            assertTrue(plan.single().jsonObject["partOfBatch"]!!.jsonObject["leftovers"]!!.jsonArray.isNotEmpty(), "get_plan says it too")
        }
    }

    @Test
    fun savingARecipeWarnsAboutAmountsInPrepAndFoodsThatCantSizeAPortion() {
        harness().run { call, _, _ ->
            val saved = call("save_recipe", """{"recipe":{"id":"garlic","title":"Garlic","servings":2,"ingredients":[
                {"name":"Garlic","foodId":"${saltNoData.id}","quantity":9,"unit":"G","prep":"3 cloves, minced"},
                {"name":"Onion","foodId":"food:nope","quantity":100,"unit":"G","prep":"thinly sliced"}]}}""")
            val warnings = saved.obj["warnings"]!!.jsonArray.map { it.jsonPrimitive.content }
            assertTrue(warnings.any { it.startsWith("Garlic: prep \"3 cloves, minced\"") }, warnings.toString())
            assertTrue(warnings.any { "reports no" in it && saltFull.id in it }, warnings.toString())
            assertTrue(warnings.any { it.startsWith("Onion:") && "doesn't exist" in it }, warnings.toString())
            assertTrue(warnings.none { it.startsWith("Onion:") && "prep" in it }, "preparation alone isn't flagged: $warnings")
        }
    }

    @Test
    fun linkingAFoodWithNoNutritionIsRefusedWithBetterMatchesUnlessAllowed() {
        harness().run { call, _, _ ->
            val refused = call("confirm_ingredient_match", """{"name":"Salt","food_id":"${saltNoData.id}"}""")
            assertTrue(refused.isError, refused.text)
            assertTrue(saltFull.id in refused.text && "allow_incomplete" in refused.text, refused.text)
            val batchRefused = call("confirm_ingredient_matches", """{"matches":[{"name":"Salt","food_id":"${saltNoData.id}"},{"name":"Onion","food_id":"${onion.id}"}]}""")
            assertTrue(batchRefused.isError && "Nothing was saved" in batchRefused.text, batchRefused.text)
            assertTrue(!call("confirm_ingredient_match", """{"name":"Salt","food_id":"${saltFull.id}"}""").isError, "a full food is fine")
            assertTrue(!call("confirm_ingredient_match", """{"name":"Salt","food_id":"${saltNoData.id}","allow_incomplete":true}""").isError)
        }
    }

    @Test
    fun getFoodsShowsMissingNutritionAsNullAndKeepsRedMeatOutOfAllergens() {
        harness().run { call, _, _ ->
            val foods = call("get_foods", """{"ids":["${saltNoData.id}","${liver.id}"]}""").json.jsonArray.map { it.jsonObject }
            assertEquals(JsonNull, foods[0]["per100g"]!!.jsonObject["kcal"])
            assertEquals("false", foods[0]["nutritionComplete"]!!.jsonPrimitive.content)
            assertTrue(saltFull.id in foods[0]["betterMatches"]!!.jsonPrimitive.content)
            assertTrue("allergens" !in foods[1], "red meat isn't an allergen: ${foods[1]}")
            assertTrue(foods[1]["dietTags"]!!.jsonPrimitive.content.startsWith("RED_MEAT"))
            assertTrue("not checked" in foods[1]["dietTags"]!!.jsonPrimitive.content)
        }
    }

    @Test
    fun addGuestRefusesANameSomeoneAlreadyHasUnlessConfirmed() {
        harness().run { call, _, _ ->
            val body = """"sex":"male","height_cm":180,"weight_kg":80"""
            val refused = call("add_guest", """{"name":" mo ",$body}""")
            assertTrue(refused.isError && "already a friend named 'Mo'" in refused.text, refused.text)
            assertTrue(!call("add_guest", """{"name":"Mo B",$body}""").isError, "a name that tells them apart is fine")
            assertTrue(!call("add_guest", """{"name":"Mo","confirm_different_person":true,$body}""").isError, "or confirmed")
        }
    }
}
