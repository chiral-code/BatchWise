package io.github.wellnoted.batchwise.web

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.wellnoted.batchwise.core.household.IsoDates
import io.github.wellnoted.batchwise.core.inventory.Purchase
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

// ---- What the server sends (server/web/ShoppingListView.kt) ----

@Serializable
data class ListLine(
    val key: String,
    val name: String,
    val need: String? = null,
    val buy: String? = null,
    val sku: String? = null,
    val pantryCheck: Boolean = false,
    val notes: List<String> = emptyList(),
    val extraIds: List<String> = emptyList(),
    val atHome: List<String> = emptyList(),
    val foodId: String? = null,
    /** What to record when it's put away. Null for a pantry check or something kept at home, which aren't. */
    val purchase: Purchase? = null,
)

@Serializable
data class HomeCookedLine(val name: String, val text: String)

@Serializable
data class ShoppingList(
    /** Store id → section → lines. */
    val stores: Map<String, Map<String, List<ListLine>>>,
    val coveredByInventory: List<String> = emptyList(),
    val problems: List<String> = emptyList(),
    val onHand: List<String> = emptyList(),
    val notes: List<String> = emptyList(),
    val homeCooked: List<HomeCookedLine> = emptyList(),
    /** The keys of the lines someone in the household has checked off, on a phone or here. */
    val checked: List<String> = emptyList(),
    /** The ones that went into the kitchen since. */
    val putAway: List<String> = emptyList(),
)

/** What sending to a store's cart came back with. */
data class CartOutcome(val title: String, val urls: List<String>, val added: List<String>, val unmapped: List<String>, val notes: List<String>, val connectUrl: String? = null)

/**
 * The Shopping screen: the list for a range of days, built by the server from the
 * plan and what's at home, grouped by store and section as on the phone. What's
 * checked off is the household's too: every phone and browser shows the same.
 */
class ShoppingModel(private val api: BatchWiseApi, today: String, private val trip: () -> String? = { null }) {
    var from by mutableStateOf(Week.monday(today))
        private set
    var to by mutableStateOf(IsoDates.plusDays(Week.monday(today), 6))
        private set
    var list: ShoppingList? by mutableStateOf(null)
        private set
    var checked: Set<String> by mutableStateOf(emptySet())
        private set
    var error: String? by mutableStateOf(null)
    /** What was just done, with its Undo. */
    val last = LastAction(api)
    val note: String? get() = last.note
    var busy by mutableStateOf(false)
        private set

    /** The list is a trip's, not the household's: its meals and its own hand-added items, with nothing taken off for what's at home. */
    val onTrip: Boolean get() = trip() != null

    /** Every line, store and section included, in the list's order. */
    val lines: List<Triple<String, String, ListLine>>
        get() = list?.stores.orEmpty().flatMap { (store, sections) -> sections.flatMap { (section, ls) -> ls.map { Triple(store, section, it) } } }

    /** Checked off and not put away yet. */
    val toPutAway: List<ListLine> get() = lines.map { it.third }.filter { it.key in checked && it.purchase != null && it.key !in list?.putAway.orEmpty() }

    /** Check-offs on their way to the server, and how many there have been. */
    private var sending = 0
    private var sent = 0

    private suspend fun fetch() {
        val before = sent
        val l = api.shoppingList(from, to, trip())
        list = l
        // One made since the list was asked for may not be in it. The next look for changes brings it.
        if (sending == 0 && sent == before) checked = l.checked.toSet()
    }

    suspend fun load() { guard { fetch() } }

    suspend fun range(newFrom: String, newTo: String) {
        require(newFrom <= newTo) { "from is after to" }
        from = newFrom
        to = newTo
        checked = emptySet()
        load()
    }

    suspend fun shiftWeeks(n: Int) = range(IsoDates.plusDays(from, 7 * n), IsoDates.plusDays(to, 7 * n))

    /** Shows at once, and is taken back if the server can't be told. */
    suspend fun toggle(key: String) = check(setOf(key), key !in checked)

    suspend fun clearChecks() { if (checked.isNotEmpty()) check(checked, false) }

    private suspend fun check(keys: Set<String>, on: Boolean) {
        val (f, t, where) = Triple(from, to, trip())
        checked = if (on) checked + keys else checked - keys
        sending++
        sent++
        val ok = try { guard { api.check(f, t, where, keys, on) } } finally { sending-- }
        if (!ok && f == from && t == to) checked = if (on) checked - keys else checked + keys
    }

    private suspend fun guard(block: suspend () -> Unit): Boolean = try {
        block()
        error = null
        true
    } catch (e: ApiException) {
        if (e.status == 401) throw e
        error = e.message
        false
    } catch (e: CancellationException) {
        throw e
    }

    /** [block] returns the server's answers, which Undo works from. */
    private suspend fun act(done: String, onUndone: suspend () -> Unit = {}, block: suspend () -> List<JsonElement>): Boolean {
        busy = true
        var answers = emptyList<JsonElement>()
        val ok = try { guard { answers = block() } } finally { busy = false }
        if (ok) {
            last.show(done, answers, onUndone)
            guard { fetch() }
        }
        return ok
    }

    /** Takes back what the note says was done. */
    suspend fun undo() {
        busy = true
        try { guard { last.undo() } } finally { busy = false }
        if (error == null) guard { fetch() }
    }

    /** Something to buy that no recipe asks for ("paper towels"). */
    suspend fun addExtra(name: String, note: String?) = act("Added $name") {
        // On a trip the item goes on the trip's own list, which the household's never shows.
        listOf(api.post("/api/lists/extras" + (trip()?.let { "?trip=${BatchWiseApi.enc(it)}" } ?: ""), buildJsonObject { put("id", ""); put("name", name.trim()); note?.trim()?.takeIf { it.isNotEmpty() }?.let { put("note", it) } }.let { "[$it]" }))
    }

    suspend fun removeExtras(line: ListLine) = act("Removed ${line.name}") { line.extraIds.map { api.delete("/api/lists/extras/${BatchWiseApi.enc(it)}") } }

    /** Buy [line] at another store, or ([storeId] "home") keep it as something always at home. Null is the default store. */
    suspend fun route(line: ListLine, storeId: String?, label: String) = act(if (storeId == "home") "${line.name}: have at home" else "${line.name}: buy at $label") {
        listOf(api.tool("route_food", buildJsonObject { put("food_id", line.foodId!!); storeId?.let { put("store_id", it) } }))
    }

    /** The checked lines go into the kitchen in one change, in the amounts bought, and are marked so nobody puts them away again. */
    suspend fun putAwayChecked(): Boolean {
        val chosen = toPutAway
        if (chosen.isEmpty()) return false
        val keys = chosen.map { it.key }.toSet()
        val (f, t, where) = Triple(from, to, trip())
        return act(
            "Put away ${chosen.size} thing${if (chosen.size == 1) "" else "s"}",
            // Still in the bags, then.
            onUndone = { api.check(f, t, where, keys, on = false, putAway = true) },
        ) {
            // Marked first: if the kitchen then can't be told, the marks come off again and nothing was put away twice.
            api.check(f, t, where, keys, on = true, putAway = true)
            try {
                listOf(api.purchases(chosen.mapNotNull { it.purchase }))
            } catch (e: ApiException) {
                if (e.status != 401) try { api.check(f, t, where, keys, on = false, putAway = true) } catch (_: ApiException) { }
                throw e
            }
        }
    }

    /** The list as plain text, to paste into a message. */
    fun asText(storeNames: Map<String, String>): String = list?.stores.orEmpty().entries.joinToString("\n\n") { (store, sections) ->
        (storeNames[store] ?: store) + "\n" + sections.entries.joinToString("\n") { (section, ls) ->
            "  $section\n" + ls.joinToString("\n") { l -> "  - " + l.name + ((l.buy ?: l.need)?.let { ": $it" } ?: "") + if (l.key in checked) " ✓" else "" }
        }
    }

    /** Walmart: links that put the list in your Walmart cart. Only what wasn't sent for these days already. */
    suspend fun walmart(): CartOutcome? {
        var out: CartOutcome? = null
        busy = true
        guard {
            val r = api.tool("walmart_cart_links", cartArgs()).jsonObject
            out = CartOutcome(
                "Walmart cart", r.strings("urls"),
                r["lines"]?.jsonArray?.map { l -> l.jsonObject.let { "${it["quantity"]?.jsonPrimitive?.content} × ${it["name"]?.jsonPrimitive?.content}" } }.orEmpty(),
                r.strings("unmapped"), r.strings("notes"),
            )
        }
        busy = false
        return out
    }

    /** Kroger: added through the server, which holds the Kroger sign-in. */
    suspend fun kroger(): CartOutcome? {
        var out: CartOutcome? = null
        busy = true
        guard {
            val r = api.tool("kroger_cart", cartArgs()).jsonObject
            out = CartOutcome(
                "Kroger cart", emptyList(),
                r["lines"]?.jsonArray?.map { l -> l.jsonObject.let { "${it["quantity"]?.jsonPrimitive?.content} × ${it["name"]?.jsonPrimitive?.content}" } }.orEmpty(),
                r.strings("unmapped"), r.strings("notes"),
                connectUrl = (r["authorize_url"] ?: r["authorizeUrl"])?.jsonPrimitive?.content,
            )
        }
        busy = false
        return out
    }

    /** The dates and, on a trip, the trip: its list and its cart record are its own. */
    private fun cartArgs() = buildJsonObject { put("from", from); put("to", to); trip()?.let { put("trip", it) } }

    private fun JsonObject.strings(key: String): List<String> = (this[key] as? JsonArray)?.map { it.jsonPrimitive.content }.orEmpty()
}

internal fun storeLabel(stores: Map<String, String>, id: String) = stores[id] ?: if (id == "home") "At home" else id.replaceFirstChar { it.uppercase() }
