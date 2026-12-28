package io.github.wellnoted.batchwise.data

import io.github.wellnoted.batchwise.agent.AgentTools
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The phone assistant's tools check their arguments as the server's do: nothing sent is dropped without a word. */
class AgentToolArgumentsTest {
    private val store = memoryStore()
    private val catalog = AppCatalog(store, testFoods())
    private val tools = AgentTools(store, catalog, Matching(store, catalog))

    private fun run(name: String, json: String) = tools.execute(name, Json.parseToJsonElement(json).jsonObject)

    @Test
    fun everyToolNamesAnArgumentItDoesNotKnow() {
        for (t in tools.specs) {
            val out = tools.execute(t.name, JsonObject(mapOf("no_such_argument" to JsonPrimitive("x"))))
            assertTrue(out.isError, t.name)
            assertTrue("no_such_argument" in out.result.toString(), "${t.name}: ${out.result}")
        }
    }

    @Test
    fun allergensAreNeverLost() {
        val asText = run("add_food", """{"name":"Satay sauce","allergens":"PEANUT, SOY"}""")
        assertFalse(asText.isError, asText.result.toString())
        assertEquals(setOf("PEANUT", "SOY"), store.userFoods().single().traits.map { it.name }.toSet())
        val wrong = run("add_food", """{"name":"Other sauce","allergens":{"PEANUT":true}}""")
        assertTrue(wrong.isError && "allergens" in wrong.result.toString(), wrong.result.toString())
        assertTrue(run("add_food", """{"name":"Other sauce","alergens":["PEANUT"]}""").result.toString().contains("did you mean 'allergens'"))
        assertEquals(1, store.userFoods().size, "nothing was saved by the refused calls")
    }

    @Test
    fun fieldsInsideListsAndRecipesAreCheckedToo() {
        val item = run("add_purchase", """{"items":[{"name":"Beans","quantity":3}]}""")
        assertTrue(item.isError && "items[0].quantity" in item.result.toString(), item.result.toString())
        assertTrue(store.inventory().isEmpty())
        val recipe = run("save_recipe", """{"recipe":{"id":"r","title":"R","servings":2,"ingredients":[{"name":"Rice","amount":200}],"steps":[]}}""")
        assertTrue(recipe.isError && "ingredients[0].amount" in recipe.result.toString(), recipe.result.toString())
    }
}
