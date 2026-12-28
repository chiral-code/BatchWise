package io.github.wellnoted.batchwise.web

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ShoppingModelTest {
    private class Server : Transport {
        val calls = mutableListOf<Triple<String, String, String?>>()
        val answers = mutableMapOf<String, HttpResult>()
        val checks = mutableMapOf<String, MutableSet<String>>()
        val away = mutableMapOf<String, MutableSet<String>>()
        var refuse = false
        override suspend fun send(method: String, path: String, body: String?, headers: Map<String, String>): HttpResult {
            calls += Triple(method, path, body)
            // Check-offs are kept by list, and come back with it, as the server does.
            if (path == "/api/lists/checks") {
                if (refuse) return HttpResult(503, """{"error":"The server is busy"}""")
                val b = Json.parseToJsonElement(body!!).jsonObject
                fun field(k: String) = b[k]?.jsonPrimitive?.content
                val kept = (if (field("putAway") == "true") away else checks).getOrPut("${field("from")}..${field("to")}@${field("trip") ?: ""}") { mutableSetOf() }
                val items = b["items"]!!.jsonArray.map { it.jsonPrimitive.content }
                if (field("checked") == "true") kept += items else kept -= items.toSet()
                return HttpResult(200, """{"status":"applied","changes":[],"auditId":"check"}""")
            }
            if (path.startsWith("/api/shopping-list?")) {
                val q = path.substringAfter('?').split('&').associate { it.substringBefore('=') to it.substringAfter('=') }
                val key = "${q["from"]}..${q["to"]}@${q["trip"] ?: ""}"
                fun keys(m: Map<String, Set<String>>) = m[key].orEmpty().joinToString(",", "[", "]") { "\"$it\"" }
                return HttpResult(200, answers.getValue("GET /api/shopping-list").body.trim().dropLast(1) + ""","checked":${keys(checks)},"putAway":${keys(away)}}""")
            }
            // The most specific matching route wins.
            return answers.entries.filter { "$method $path".startsWith(it.key) }.maxByOrNull { it.key.length }?.value
                ?: HttpResult(404, """{"error":"no route $method $path"}""")
        }
    }

    private val list = """{"stores":{"walmart":{"Produce":[
        {"key":"spinach","name":"Spinach","buy":"1 bag","foodId":"spinach","pantryCheck":false,"purchase":{"name":"Spinach","foodId":"spinach","quantity":{"amount":300.0,"unit":"G"}}},
        {"key":"paper towels","name":"Paper towels","extraIds":["x1"]}],
      "Canned":[{"key":"beans","name":"Black beans","need":"2 cans","foodId":"beans","atHome":["1 opened at home"],"purchase":{"name":"Black beans","foodId":"beans","quantity":{"amount":2.0,"unit":"CAN"}}},
        {"key":"salt","name":"Salt","pantryCheck":true}]}},
      "coveredByInventory":["Rice"],"problems":[]}"""

    private fun server() = Server().apply {
        answers["GET /api/shopping-list"] = HttpResult(200, list)
        answers["POST /api/"] = HttpResult(200, """{"result":{"status":"applied","changes":[]},"status":"applied","changes":[]}""")
        answers["DELETE /api/"] = HttpResult(200, """{"status":"applied","changes":[]}""")
    }

    @Test
    fun theListIsForTheWeekAndCheckOffsBelongToItsDates() = runTest {
        val s = server()
        val model = ShoppingModel(BatchWiseApi(s), "2026-11-04")
        model.load()
        assertEquals("/api/shopping-list?from=2026-11-02&to=2026-11-08", s.calls.last().second)
        assertEquals(listOf("Spinach", "Paper towels", "Black beans", "Salt"), model.lines.map { it.third.name })

        model.toggle("spinach")
        assertEquals(mapOf("2026-11-02..2026-11-08@" to setOf("spinach")), s.checks.toMap(), "the household's, not this browser's")
        model.shiftWeeks(1)
        assertTrue(model.checked.isEmpty(), "next week's list has its own check-offs")
        model.shiftWeeks(-1)
        assertEquals(setOf("spinach"), model.checked)
    }

    @Test
    fun whatAPhoneChecksOffShowsHereAndAnUnsentCheckIsTakenBack() = runTest {
        val s = server()
        val model = ShoppingModel(BatchWiseApi(s), "2026-11-04")
        model.load()
        s.checks["2026-11-02..2026-11-08@"] = mutableSetOf("beans")
        model.load()
        assertEquals(setOf("beans"), model.checked)

        s.refuse = true
        model.toggle("spinach")
        assertEquals("The server is busy", model.error)
        assertEquals(setOf("beans"), model.checked)
        model.clearChecks()
        assertEquals(setOf("beans"), model.checked)
        s.refuse = false
        model.clearChecks()
        assertTrue(model.checked.isEmpty() && model.error == null)
        model.load()
        assertTrue(model.checked.isEmpty())
    }

    @Test
    fun routingExtrasAndPuttingAway() = runTest {
        val s = server()
        val model = ShoppingModel(BatchWiseApi(s), "2026-11-04")
        model.load()
        val beans = model.lines.single { it.third.key == "beans" }.third
        model.route(beans, "home", "home")
        val routed = Json.parseToJsonElement(s.calls.last { it.first == "POST" }.third!!).jsonObject
        assertEquals("beans", routed["food_id"]!!.jsonPrimitive.content)
        assertEquals("home", routed["store_id"]!!.jsonPrimitive.content)

        model.removeExtras(model.lines.single { it.third.key == "paper towels" }.third)
        assertTrue(s.calls.any { it.first == "DELETE" && it.second == "/api/lists/extras/x1" })

        model.addExtra(" Dish soap ", "  ")
        val extra = Json.parseToJsonElement(s.calls.last { it.second == "/api/lists/extras" }.third!!).jsonArray.single().jsonObject
        assertEquals("Dish soap", extra["name"]!!.jsonPrimitive.content)
        assertNull(extra["note"], "an empty note isn't sent")

        model.toggle("spinach"); model.toggle("beans"); model.toggle("salt")
        s.answers["POST /api/inventory/purchases"] = HttpResult(200, """{"status":"applied","changes":[],"auditId":"bought"}""")
        assertTrue(model.putAwayChecked())
        val bought = Json.parseToJsonElement(s.calls.last { it.second == "/api/inventory/purchases" }.third!!).jsonObject["items"]!!.jsonArray
        assertEquals(listOf("Spinach", "Black beans"), bought.map { it.jsonObject["name"]!!.jsonPrimitive.content })
        assertEquals(listOf("300 G", "2 CAN"), bought.map { b -> b.jsonObject["quantity"]!!.jsonObject.let { "${it["amount"]!!.jsonPrimitive.double.toInt()} ${it["unit"]!!.jsonPrimitive.content}" } }, "in the amounts bought")
        assertEquals(setOf("spinach", "beans"), s.away.values.single().toSet(), "so nobody puts them away again")
        assertEquals(setOf("spinach", "beans", "salt"), model.checked, "they're still bought")
        assertFalse(model.putAwayChecked(), "nothing left to put away")
        model.undo()
        assertTrue(s.calls.any { it.second == "/api/audit/bought/undo" })
        assertEquals(listOf("spinach", "beans"), model.toPutAway.map { it.key }, "to put away again, since they're still in the bags")
    }

    @Test
    fun cartsComeBackAsLinksOrAConnectStep() = runTest {
        val s = server().apply {
            answers["POST /api/tools/walmart_cart_links"] = HttpResult(200, """{"result":{"urls":["https://affil.walmart.com/cart/addToCart?items=1"],"lines":[{"sku":"1","name":"Spinach","quantity":1}],"unmapped":["Paper towels"],"notes":[]}}""")
            answers["POST /api/tools/kroger_cart"] = HttpResult(200, """{"result":{"status":"not_connected","lines":[],"unmapped":[],"notes":["Connect first"],"authorizeUrl":"https://api.kroger.com/v1/connect/oauth2/authorize?x"}}""")
        }
        val model = ShoppingModel(BatchWiseApi(s), "2026-11-04")
        val w = model.walmart()!!
        assertEquals(1, w.urls.size)
        assertEquals(listOf("1 × Spinach"), w.added)
        assertEquals(listOf("Paper towels"), w.unmapped)
        val k = model.kroger()!!
        assertTrue(k.connectUrl!!.startsWith("https://api.kroger.com/"))
        val sent = Json.parseToJsonElement(s.calls.last().third!!).jsonObject
        assertEquals("2026-11-02", sent["from"]!!.jsonPrimitive.content)
        assertEquals("2026-11-08", sent["to"]!!.jsonPrimitive.content)
    }

    @Test
    fun theListAsText() = runTest {
        val model = ShoppingModel(BatchWiseApi(server()), "2026-11-04")
        model.load()
        model.toggle("beans")
        val text = model.asText(mapOf("walmart" to "Walmart"))
        assertTrue(text.startsWith("Walmart\n  Produce\n  - Spinach: 1 bag"), text)
        assertTrue("  - Black beans: 2 cans ✓" in text)
    }

    @Test
    fun aTripsListAddsItsOwnItemsAndSendsItsOwnCart() = runTest {
        val s = server()
        s.answers["POST /api/tools/walmart_cart_links"] = HttpResult(200, """{"result":{"urls":["https://walmart.example/cart"],"lines":[],"unmapped":[],"notes":[]}}""")
        s.answers["POST /api/tools/kroger_cart"] = HttpResult(200, """{"result":{"status":"added","lines":[],"unmapped":[],"notes":[],"authorize_url":"https://kroger.example/connect"}}""")
        var trip: String? = "trip-ande"
        val model = ShoppingModel(BatchWiseApi(s), "2026-11-04") { trip }
        model.load()
        assertEquals("/api/shopping-list?from=2026-11-02&to=2026-11-08&trip=trip-ande", s.calls.last().second)

        model.addExtra("Sunscreen", null)
        assertTrue(s.calls.any { it.first == "POST" && it.second == "/api/lists/extras?trip=trip-ande" }, "the item goes on the trip's list")

        model.walmart()
        val walmart = Json.parseToJsonElement(s.calls.last { it.second == "/api/tools/walmart_cart_links" }.third!!).jsonObject
        assertEquals("trip-ande", walmart["trip"]!!.jsonPrimitive.content)
        val kroger = model.kroger()
        val sent = Json.parseToJsonElement(s.calls.last { it.second == "/api/tools/kroger_cart" }.third!!).jsonObject
        assertEquals("trip-ande", sent["trip"]!!.jsonPrimitive.content)
        assertEquals("https://kroger.example/connect", kroger!!.connectUrl, "the sign-in link comes back whichever way the server spells it")

        // Back home the same screen asks for the household's list and sends no trip.
        trip = null
        model.walmart()
        assertFalse("trip" in Json.parseToJsonElement(s.calls.last { it.second == "/api/tools/walmart_cart_links" }.third!!).jsonObject)
        model.addExtra("Paper towels", null)
        assertTrue(s.calls.any { it.first == "POST" && it.second == "/api/lists/extras" })
    }
}
