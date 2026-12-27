package io.github.wellnoted.batchwise.server

import io.github.wellnoted.batchwise.core.food.Food
import io.github.wellnoted.batchwise.core.food.FoodTrait
import io.github.wellnoted.batchwise.core.household.Attendee
import io.github.wellnoted.batchwise.core.household.PlanEntry
import io.github.wellnoted.batchwise.core.nutrition.Nutrients
import io.github.wellnoted.batchwise.core.people.Person
import io.github.wellnoted.batchwise.core.recipe.Recipe
import io.github.wellnoted.batchwise.core.recipe.RecipeIngredient
import io.github.wellnoted.batchwise.core.recipe.Role
import io.github.wellnoted.batchwise.core.state.Change
import io.github.wellnoted.batchwise.core.units.MeasureUnit
import io.github.wellnoted.batchwise.server.auth.Principal
import io.github.wellnoted.batchwise.server.web.PageFetcher
import io.github.wellnoted.batchwise.server.web.batchWiseModule
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** What every MCP tool owes an agent, checked on all of them from their published schemas. A new tool is covered as soon as it's listed. */
class ToolContractTest {
    private val admin = Principal.admin("x", "x")
    private val beans = Food("food:beans", "Black beans", Nutrients(kcal = 130.0, proteinG = 8.9, fatG = 0.5, carbsTotalG = 23.7), defaultRole = Role.PROTEIN)
    private val stew = Recipe("stew", "Test stew", 4.0, listOf(RecipeIngredient("Black beans", beans.id, 400.0, MeasureUnit.G, role = Role.PROTEIN)), tags = setOf("meal:main"))

    private fun harness() = ToolHarness("2026-10-26T12:00:00").also { h ->
        runBlocking {
            h.service.submit(admin, "seed", listOf(
                Change.UpsertPerson(Person("thomas", "Thomas", kcalOverride = 2200.0)), Change.UpsertFood(beans), Change.UpsertRecipe(stew),
                Change.UpsertPlanEntry(PlanEntry.ofRecipe("2026-10-26", "dinner", "stew", listOf(Attendee("thomas")))),
            ))
        }
    }

    private class Listed(val name: String, val properties: JsonObject)

    private fun tools(h: ToolHarness): List<Listed> {
        var body = ""
        testApplication {
            application { batchWiseModule(h.service, Config.fromEnv(mapOf("BATCHWISE_DATA_DIR" to h.dir.toString())), PageFetcher(), assistant = null) }
            body = client.post("/mcp") {
                bearerAuth("bw_agent")
                contentType(ContentType.Application.Json)
                header("Accept", "application/json, text/event-stream")
                header("Host", "localhost")
                setBody("""{"jsonrpc":"2.0","id":1,"method":"tools/list","params":{}}""")
            }.bodyAsText()
        }
        return Json.parseToJsonElement(body).jsonObject["result"]!!.jsonObject["tools"]!!.jsonArray.map { t ->
            Listed(t.jsonObject["name"]!!.jsonPrimitive.content, t.jsonObject["inputSchema"]!!.jsonObject["properties"]?.jsonObject ?: JsonObject(emptyMap()))
        }
    }

    private fun wrongFor(spec: JsonElement): JsonElement? = when (spec.jsonObject["type"]?.jsonPrimitive?.contentOrNull) {
        "number", "integer" -> JsonPrimitive("lots")
        "boolean" -> JsonPrimitive("maybe")
        "string" -> JsonObject(mapOf("a" to JsonPrimitive(1)))
        "array" -> JsonObject(mapOf("a" to JsonPrimitive(1)))
        "object" -> JsonPrimitive("text")
        else -> null // import_recipes takes a file as an object or as text
    }

    @Test
    fun aMisspelledArgumentIsRefusedByEveryTool() {
        val h = harness()
        val tools = tools(h)
        assertTrue(tools.size > 100, "${tools.size} tools")
        val before = h.service.snapshot
        h.run { call, _, _ ->
            for (t in tools) {
                val r = call(t.name, """{"not_an_argument":1}""")
                assertTrue(r.isError && "not_an_argument" in r.text, "${t.name}: ${r.text.take(200)}")
            }
        }
        assertEquals(before, h.service.snapshot)
    }

    @Test
    fun aValueOfTheWrongKindIsRefusedByNameAndChangesNothing() {
        val h = harness()
        val tools = tools(h)
        val before = h.service.snapshot
        h.run { call, _, _ ->
            for (t in tools) for ((name, spec) in t.properties) {
                val wrong = wrongFor(spec) ?: continue
                val r = call(t.name, JsonObject(mapOf(name to wrong)).toString())
                assertTrue(r.isError && "'$name' must be" in r.text, "${t.name}.$name: ${r.text.take(200)}")
            }
        }
        assertEquals(before, h.service.snapshot)
    }

    @Test
    fun theFieldsOfEveryListItemArePublished() {
        val bare = mutableListOf<String>()
        fun walk(spec: JsonObject, at: String) {
            val items = spec["items"] as? JsonObject
            if (items != null) {
                if (items["type"]?.jsonPrimitive?.contentOrNull == "object" && "properties" !in items) bare += at
                walk(items, "$at[]")
            }
            (spec["properties"] as? JsonObject)?.forEach { (k, v) -> walk(v.jsonObject, "$at.$k") }
        }
        for (t in tools(harness())) t.properties.forEach { (k, v) -> walk(v.jsonObject, "${t.name}.$k") }
        assertEquals(listOf("fork_recipe.ingredients"), bare, "its items are checked against the recipe format instead")
    }

    @Test
    fun errorsNeverShowClassNamesFromTheCode() {
        val h = harness()
        h.run { call, _, _ ->
            val rating = call("rate_substitution", """{"substitution_id":"s","rating":"great"}""")
            assertTrue(rating.isError && "worked, meh, failed" in rating.text, rating.text)
            for (t in tools(h)) {
                val text = call(t.name, JsonObject(t.properties.filterValues { it.jsonObject["type"]?.jsonPrimitive?.contentOrNull == "string" }.mapValues { JsonPrimitive("no-such-thing") }).toString()).text
                assertFalse("io.github" in text || "kotlinx" in text || "java." in text, "${t.name}: ${text.take(300)}")
            }
        }
    }

    @Test
    fun allergensSentInTheWrongShapeNeverSaveAFoodWithoutThem() {
        val h = harness()
        h.run { call, _, _ ->
            for (args in listOf(
                """{"name":"Satay sauce","allergens":{"peanut":true}}""",
                """{"name":"Satay sauce","allergens":[{"name":"PEANUT"}]}""",
                """{"name":"Satay sauce","allergen":["PEANUT"]}""",
                """{"name":"Satay sauce","allergens":["nuts, probably"]}""",
            )) {
                val r = call("add_food", args)
                assertTrue(r.isError, "$args: ${r.text}")
                assertTrue(h.service.snapshot.library.foods.none { it.name == "Satay sauce" })
            }
            assertTrue("did you mean 'allergens'?" in call("add_food", """{"name":"Satay sauce","allergen":["PEANUT"]}""").text)
            // The same list as text, and in lower case, is what was meant.
            assertFalse(call("add_food", """{"name":"Satay sauce","allergens":"[\"peanut\", \"tree nut\"]"}""").isError)
            assertEquals(setOf(FoodTrait.PEANUT, FoodTrait.TREE_NUT), h.service.snapshot.library.foods.single { it.name == "Satay sauce" }.traits)
        }
    }

    @Test
    fun aRecipeFieldTheFormatLacksIsNamedInsteadOfDropped() {
        val h = harness()
        h.run { call, _, _ ->
            val r = call("save_recipe", """{"recipe":{"id":"soup","title":"Soup","servings":2,"ingredients":[{"name":"Black beans","amount":400,"unit":"G"}]}}""")
            assertTrue(r.isError && "ingredients[0].amount" in r.text && "quantity" in r.text, r.text)
            assertTrue(h.service.snapshot.library.recipes.none { it.id == "soup" })
            // A recipe read with get_recipe can be sent back as it is.
            val read = call("get_recipe", """{"id":"stew"}""").obj["recipe"].toString()
            assertFalse(call("save_recipe", """{"recipe":$read}""").isError)
        }
    }

    @Test
    fun removingWhatIsntThereIsAnError() {
        val h = harness()
        h.run { call, _, _ ->
            val meal = call("remove_meal", """{"entry_id":"nope"}""")
            assertTrue(meal.isError && "get_plan" in meal.text, meal.text)
        }
    }

    @Test
    fun valuesInTheWrongWrappingAreUnderstood() {
        val h = harness()
        h.run { call, _, _ ->
            val r = call("update_inventory", """{"items":"[{\"name\":\"Rice\",\"amount\":\"2\",\"unit\":\"ITEM\",\"location\":\"pantry\"}]"}""")
            assertFalse(r.isError, r.text)
            assertEquals(2.0, h.service.snapshot.data.inventory.single().quantity!!.amount)
            assertEquals(1, call("search_recipes", """{"query":"stew","limit":"5","offset":0.0}""").json.jsonArray.size)
            val typo = call("update_inventory", """{"items":[{"name":"Beans","quantity":3}]}""")
            assertTrue(typo.isError && "'items[0].quantity'" in typo.text, typo.text)
        }
    }
}
