package io.github.wellnoted.batchwise.server

import io.github.wellnoted.batchwise.core.food.Food
import io.github.wellnoted.batchwise.core.household.Attendee
import io.github.wellnoted.batchwise.core.household.IsoDates
import io.github.wellnoted.batchwise.core.household.MealSource
import io.github.wellnoted.batchwise.core.household.PlanEntry
import io.github.wellnoted.batchwise.core.nutrition.Nutrients
import io.github.wellnoted.batchwise.core.people.Person
import io.github.wellnoted.batchwise.core.recipe.Recipe
import io.github.wellnoted.batchwise.core.recipe.RecipeIngredient
import io.github.wellnoted.batchwise.core.recipe.Role
import io.github.wellnoted.batchwise.core.state.Change
import io.github.wellnoted.batchwise.core.units.MeasureUnit
import io.github.wellnoted.batchwise.server.auth.Principal
import io.github.wellnoted.batchwise.server.auth.TokenRecord
import io.github.wellnoted.batchwise.server.auth.Tokens
import io.github.wellnoted.batchwise.server.store.FileStore
import io.github.wellnoted.batchwise.server.web.PageFetcher
import io.github.wellnoted.batchwise.server.web.batchWiseModule
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import io.github.wellnoted.batchwise.core.household.InventoryItem
import io.github.wellnoted.batchwise.core.household.StorageLocation
import io.github.wellnoted.batchwise.core.units.Quantity
import io.github.wellnoted.batchwise.server.web.ShoppingListView
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** What the browser's Shopping screen relies on from the server. */
class WebShoppingTest {
    private val device = "bw_shop_device"

    @Test
    fun linesNameTheirFoodSoTheyCanBeRoutedAndPutAway() {
        val dir = Files.createTempDirectory("bw-web-shop")
        val store = FileStore(dir)
        val service = BatchWiseService(store)
        val today = service.today()
        runBlocking {
            service.submit(Principal.admin("setup", "setup"), "seed", listOf(
                Change.UpsertFood(Food("beans", "Black beans", Nutrients(kcal = 130.0, proteinG = 8.0, carbsTotalG = 23.0), storeSection = "Canned")),
                Change.UpsertRecipe(Recipe("chili", "Bean chili", 4.0, listOf(RecipeIngredient("Black beans", "beans", 800.0, MeasureUnit.G, role = Role.PROTEIN)))),
                Change.UpsertPerson(Person("thomas", "Thomas", kcalOverride = 2200.0)),
                Change.UpsertPlanEntry(PlanEntry("d1", today, "dinner", MealSource.FromRecipe("chili"), listOf(Attendee("thomas")))),
            ))
            store.updateTokens { it + TokenRecord("dev", "Laptop", Tokens.hash(device), Tokens.parseScopes(listOf("all=direct")), admin = true, createdAt = "t") }
        }
        testApplication {
            application { batchWiseModule(service, Config.fromEnv(mapOf("BATCHWISE_DATA_DIR" to dir.toString())), PageFetcher()) }
            val list = Json.parseToJsonElement(client.get("/api/shopping-list?from=$today&to=$today") { bearerAuth(device) }.bodyAsText()).jsonObject
            val beans = list["stores"]!!.jsonObject.values.flatMap { it.jsonObject.values.flatMap { s -> s.jsonArray } }.map { it.jsonObject }
                .single { it["name"]!!.jsonPrimitive.content == "Black beans" }
            assertEquals("beans", beans["foodId"]!!.jsonPrimitive.content)

            // "Have at home": routed home, so it leaves the list.
            val routed = client.post("/api/tools/route_food") { bearerAuth(device); setBody("""{"food_id":"beans","store_id":"home"}""") }
            assertEquals(HttpStatusCode.OK, routed.status, routed.bodyAsText())
            val after = client.get("/api/shopping-list?from=$today&to=$today") { bearerAuth(device) }.bodyAsText()
            assertTrue("Black beans" !in after.substringBefore("onHand"), after)

            // Something can also be put away by name and food alone, without an amount.
            val putAway = client.post("/api/inventory/purchases") { bearerAuth(device); setBody("""{"items":[{"name":"Black beans","foodId":"beans"}]}""") }
            assertEquals(HttpStatusCode.OK, putAway.status, putAway.bodyAsText())
            assertTrue(store.snapshot.data.inventory.any { it.foodId == "beans" })
        }
    }

    @Test
    fun checkOffsAreTheHouseholdsAndStayOutOfTheHistory() {
        val dir = Files.createTempDirectory("bw-web-checks")
        val store = FileStore(dir)
        val service = BatchWiseService(store)
        val today = service.today()
        runBlocking {
            service.submit(Principal.admin("setup", "setup"), "seed", listOf(Change.UpsertExtraItem(io.github.wellnoted.batchwise.core.shopping.ExtraItem("x1", "Candles"))))
            store.updateTokens { it + TokenRecord("dev", "Laptop", Tokens.hash(device), Tokens.parseScopes(listOf("all=direct")), admin = true, createdAt = "t") }
        }
        testApplication {
            application { batchWiseModule(service, Config.fromEnv(mapOf("BATCHWISE_DATA_DIR" to dir.toString())), PageFetcher()) }
            suspend fun check(body: String) = client.post("/api/lists/checks") { bearerAuth(device); setBody(body) }
            suspend fun list(field: String, to: String = today) = Json.parseToJsonElement(client.get("/api/shopping-list?from=$today&to=$to") { bearerAuth(device) }.bodyAsText())
                .jsonObject[field]!!.jsonArray.map { it.jsonPrimitive.content }

            assertEquals(HttpStatusCode.OK, check("""{"from":"$today","to":"$today","items":["candles","tape"]}""").status)
            check("""{"from":"$today","to":"$today","items":["tape"],"checked":false}""")
            check("""{"from":"$today","to":"$today","items":["candles"],"putAway":true}""")
            assertEquals(listOf("candles"), list("checked"))
            assertEquals(listOf("candles"), list("putAway"))
            assertEquals(emptyList(), list("checked", to = IsoDates.plusDays(today, 1)), "other dates are another list")

            val history = Json.parseToJsonElement(client.get("/api/audit") { bearerAuth(device) }.bodyAsText()).jsonArray
            assertEquals(listOf("seed"), history.map { it.jsonObject["summary"]!!.jsonPrimitive.content })
            assertEquals(4, store.readAudit(10).size, "they're recorded all the same, for phones to fetch")

            assertEquals(HttpStatusCode.BadRequest, check("""{"from":"$today","to":"$today","items":[]}""").status)
            assertEquals(HttpStatusCode.BadRequest, check("""{"from":"soon","to":"$today","items":["candles"]}""").status)
            assertEquals(HttpStatusCode.Unauthorized, client.post("/api/lists/checks") { setBody("""{"from":"$today","to":"$today","items":["candles"]}""") }.status)
        }
        assertEquals(listOf("candles"), FileStore(dir).snapshot.data.listChecks.values.first().toList(), "kept when the server starts again")
    }

    @Test
    fun theListLeavesOutPastMealsAndBuysABatchWhole() = runBlocking<Unit> {
        val service = BatchWiseService(FileStore(Files.createTempDirectory("bw-batch-shop")))
        val today = service.today()
        fun day(n: Int) = IsoDates.plusDays(today, n)
        val people = listOf(Attendee("thomas"))
        service.submit(Principal.admin("setup", "setup"), "seed", listOf(
            Change.UpsertFood(Food("beans", "Black beans", Nutrients(kcal = 130.0, proteinG = 8.0, carbsTotalG = 23.0), storeSection = "Canned")),
            Change.UpsertRecipe(Recipe("chili", "Bean chili", 4.0, listOf(RecipeIngredient("Black beans", "beans", 800.0, MeasureUnit.G, role = Role.PROTEIN)))),
            Change.UpsertPerson(Person("thomas", "Thomas", kcalOverride = 2200.0)),
            Change.UpsertPlanEntry(PlanEntry.ofRecipe(day(-2), "dinner", "chili", people)),
        ))
        service.swapPlanChunk(Principal.admin("setup", "setup"), listOf(day(1), day(2), day(3)), "dinner", listOf("thomas"), "chili")
        fun sources(from: Int, to: Int) = service.shoppingList(day(from), day(to)).list.items.singleOrNull { it.foodId == "beans" }?.sources?.size ?: 0

        assertEquals(3, sources(-2, 1), "the batch cooked tomorrow, whole, without the meal two days ago")
        assertEquals(2, service.shoppingList(day(-2), day(1)).notes.size)
        assertEquals(0, sources(2, 5), "it's on the list its cook day is on")
        assertEquals(1, sources(-3, -1), "dates all past keep their meals")
    }

    @Test
    fun meatBoughtForABatchCoversAllItsDays() = runBlocking<Unit> {
        val service = BatchWiseService(FileStore(Files.createTempDirectory("bw-batch-meat")))
        val admin = Principal.admin("setup", "setup")
        val today = service.today()
        fun day(n: Int) = IsoDates.plusDays(today, n)
        service.submit(admin, "seed", listOf(
            Change.UpsertFood(Food("chicken", "Chicken breast, raw", Nutrients(kcal = 120.0, proteinG = 22.5, fatG = 2.6), storeSection = "Meat")),
            Change.UpsertRecipe(Recipe("bake", "Test chicken bake", 4.0, listOf(RecipeIngredient("Chicken breast", "chicken", 800.0, MeasureUnit.G, role = Role.PROTEIN)))),
            Change.UpsertPerson(Person("thomas", "Thomas", kcalOverride = 2200.0)),
            Change.UpsertInventoryItem(InventoryItem("c", "Chicken breast", foodId = "chicken", quantity = Quantity(20.0, MeasureUnit.KG), location = StorageLocation.FRIDGE, added = today)),
        ))
        service.swapPlanChunk(admin, (1..4).map(::day), "dinner", listOf("thomas"), "bake")
        assertEquals(emptyList(), service.shoppingList(day(1), day(4)).list.items.map { it.name }, "it keeps until the batch is cooked tomorrow")
    }

    @Test
    fun eachLineSaysHowMuchToPutAway() = runBlocking<Unit> {
        val service = BatchWiseService(FileStore(Files.createTempDirectory("bw-put-away")))
        val admin = Principal.admin("setup", "setup")
        val today = service.today()
        service.submit(admin, "seed", listOf(
            Change.UpsertFood(Food("rice", "White rice", Nutrients(kcal = 360.0, proteinG = 7.0, carbsTotalG = 80.0), storeSection = "Grains")),
            Change.UpsertRecipe(Recipe("pilaf", "Test pilaf", 1.0, listOf(RecipeIngredient("White rice", "rice", 100.0, MeasureUnit.G, role = Role.CARB), RecipeIngredient("Salt")))),
            Change.UpsertPerson(Person("thomas", "Thomas", kcalOverride = 2200.0)),
            Change.UpsertPlanEntry(PlanEntry("d1", today, "dinner", MealSource.FromRecipe("pilaf"), listOf(Attendee("thomas")))),
        ))
        val list = service.shoppingList(today, today)
        val lines = ShoppingListView.of(list) { service.bought(it) }.stores.values.flatMap { it.values.flatten() }
        val rice = lines.single { it.foodId == "rice" }
        assertEquals(MeasureUnit.G, rice.purchase!!.quantity!!.unit)
        assertEquals(rice.neededGrams!!, rice.purchase!!.quantity!!.amount, 1.0)
        assertEquals(null, lines.single { it.name == "Salt" }.purchase, "a pantry check isn't bought")
        service.addPurchases(admin, listOf(rice.purchase!!))
        assertTrue(service.shoppingList(today, today).list.items.none { it.foodId == "rice" }, "what was bought covers the meal")
    }
}
