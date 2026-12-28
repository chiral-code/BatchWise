package io.github.wellnoted.batchwise.data

import io.github.wellnoted.batchwise.core.household.StorageAreas
import io.github.wellnoted.batchwise.core.inventory.CategoryList
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import io.github.wellnoted.batchwise.core.household.StorageLocation
import io.github.wellnoted.batchwise.core.interchange.BatchWiseDocument
import io.github.wellnoted.batchwise.core.property.ChangeGen
import io.github.wellnoted.batchwise.core.property.Tape
import io.github.wellnoted.batchwise.core.property.property
import io.github.wellnoted.batchwise.core.state.Change
import io.github.wellnoted.batchwise.core.state.HouseholdData
import io.github.wellnoted.batchwise.core.state.Snapshot
import io.github.wellnoted.batchwise.core.state.SyncChanges
import io.github.wellnoted.batchwise.core.state.SyncPush
import io.github.wellnoted.batchwise.core.state.SyncPushResult
import io.github.wellnoted.batchwise.core.state.SyncSnapshot
import io.github.wellnoted.batchwise.server.BatchWiseService
import io.github.wellnoted.batchwise.server.NotFoundException
import io.github.wellnoted.batchwise.server.auth.Principal
import io.github.wellnoted.batchwise.server.store.FileStore
import io.github.wellnoted.batchwise.server.web.ApiJson
import kotlinx.coroutines.runBlocking
import java.io.IOException
import java.nio.file.Files
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.test.Test

/** Made-up households on the real phone database, sync client and server, checked for the one thing that matters: everyone ends up with the same data. */
class HouseholdSimulationTest {
    /** One clock for everyone, which moves on a second each time anyone looks. */
    private class Ticking : Clock() {
        private var now = Instant.parse("2026-12-01T08:00:00Z")
        override fun instant(): Instant = now.also { now = now.plusSeconds(1) }
        override fun getZone(): ZoneId = ZoneOffset.UTC
        override fun withZone(zone: ZoneId): Clock = this
    }

    /** The server without the network between, and [trouble] to say what goes wrong with each request. */
    private class Wire(private val service: BatchWiseService, private val who: Principal) : SyncTransport {
        /** Called with "push" or "changes" once the server has answered; throws to lose the answer. */
        var trouble: (String) -> Unit = {}

        override fun get(path: String): String = when {
            path.startsWith("/sync/changes") -> {
                val q = path.substringAfter('?').split('&').associate { it.substringBefore('=') to it.substringAfter('=') }
                ApiJson.encodeToString(SyncChanges.serializer(), service.syncChanges(who, q.getValue("after").toLong(), q.getValue("limit").toInt())).also { trouble("changes") }
            }
            path == "/sync/snapshot" -> ApiJson.encodeToString(SyncSnapshot.serializer(), runBlocking { service.syncSnapshot(who) })
            path.startsWith("/sync/head") -> ApiJson.encodeToString(io.github.wellnoted.batchwise.core.state.SyncPosition.serializer(), service.position(path.substringAfter("after=").toLong()))
            else -> throw IOException("not here: $path")
        }

        override fun post(path: String, body: String): String {
            if (path == "/sync/known") return ApiJson.encodeToString(io.github.wellnoted.batchwise.core.state.SyncKnown.serializer(), service.syncKnown(who, ApiJson.decodeFromString(io.github.wellnoted.batchwise.core.state.SyncKnownRequest.serializer(), body).ids))
            check(path == "/sync/push")
            val result = try { runBlocking { service.syncPush(who, ApiJson.decodeFromString(SyncPush.serializer(), body)) } } catch (e: IllegalArgumentException) { throw SyncHttpException(400, e.message ?: "") }
            return ApiJson.encodeToString(SyncPushResult.serializer(), result).also { trouble("push") }
        }
    }

    private class Phone(name: String, service: BatchWiseService, clock: Clock) {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).also { io.github.wellnoted.batchwise.db.AppDatabase.Schema.create(it) }
        val store = Store(driver) { clock.instant() }
        val wire = Wire(service, Principal.admin(name, name))
        val client = SyncClient(store, wire, name)

        /** What a person does on the phone. One the app wouldn't offer (e.g. a meal for nobody, or a count of a drink it doesn't have) does nothing. */
        fun edit(summary: String, changes: List<Change>) {
            val seen = store.plannedDrinks("2000-01-01", "2100-01-01").map { it.id }
            try { store.commit(summary, changes.filter { it !is Change.SetDrinkCount || it.drinkId in seen }) } catch (_: IllegalArgumentException) {}
        }
    }

    /** Everything a phone holds, in an order of its own. Ratings and carts stay on the server. */
    private fun held(s: Snapshot) = Snapshot(
        BatchWiseDocument(recipes = s.library.recipes.sortedBy { it.id }, foods = s.library.foods.sortedBy { it.id }),
        s.data.copy(
            // A meal gets its trip from its people as it's saved, which may be before or after they're on it.
            plan = s.data.plan.map { it.copy(tripId = null) }.sortedBy { it.id }, inventory = s.data.inventory.sortedBy { it.id }, extras = s.data.extras.sortedBy { it.id },
            // Who is on an alcoholic drink depends on who avoided alcohol when it was saved, so it can differ.
            drinks = s.data.drinks.map { if (it.drink.seemsAlcoholic) it.copy(people = emptyList()) else it }.sortedBy { it.id }, cartPushes = emptyList(),
            // Things two phones add at the same time can be listed either way round. No list means the built-in one.
            household = with(s.data.household) {
                copy(people = people.sortedBy { it.id }, stores = stores.sortedBy { it.id }, products = products.sortedBy { it.foodId + it.storeId },
                    storageAreas = StorageAreas.list(this).sortedBy { it.id }, storeCategories = CategoryList.list(this).sortedBy { it.id }, appliances = appliances.sortedBy { it.type })
            },
        ),
    ).let(ChangeGen::settled)

    private fun held(store: Store): Snapshot {
        val recipes = mutableListOf<io.github.wellnoted.batchwise.core.recipe.Recipe>().also { l -> store.forEachRecipe { l += it } }
        val (from, to) = "2000-01-01" to "2100-01-01"
        return held(Snapshot(BatchWiseDocument(recipes = recipes, foods = store.userFoods()), HouseholdData(
            household = store.household() ?: io.github.wellnoted.batchwise.core.household.Household(),
            plan = store.planEntries(from, to), inventory = store.inventory(), extras = store.extras(), ingredientMatches = store.confirmedMatches(),
            eaten = store.db.appQueries.allEaten().executeAsList().map { io.github.wellnoted.batchwise.core.state.EatenMark(it.entry_id, it.person_id, it.date) },
            recipeImages = store.photoPointers(), inventoryImages = store.inventoryPhotoPointers(), itemCategories = store.itemCategories(),
            drinks = store.plannedDrinks(from, to), drinkCounts = store.drinkCounts(from, to), water = store.water(from, to), listChecks = store.wholeSnapshot().data.listChecks,
        )))
    }

    /** The parts of [a] and [b] that differ, or null. */
    private fun differ(a: Snapshot, b: Snapshot): String? {
        fun parts(s: Snapshot) = with(s.data) {
            mapOf("recipes" to s.library.recipes, "foods" to s.library.foods, "household" to household, "plan" to plan, "inventory" to inventory, "extras" to extras,
                "matches" to ingredientMatches, "eaten" to eaten, "recipe photos" to recipeImages, "item photos" to inventoryImages, "categories" to itemCategories,
                "drinks" to drinks, "drink counts" to drinkCounts, "water" to water, "check-offs" to listChecks)
        }
        val (x, y) = parts(a) to parts(b)
        return x.keys.filter { x[it] != y[it] }.joinToString("\n") { k ->
            val (p, q) = x[k].toString() to y[k].toString()
            val from = maxOf(0, p.commonPrefixWith(q).length - 40)
            "$k: …${p.drop(from).take(260)}\n  but: …${q.drop(from).take(260)}"
        }.ifEmpty { null }
    }

    /** A server and two phones for [block], gone again after it. */
    private fun household(block: (BatchWiseService, List<Phone>) -> String?): String? {
        val dir = Files.createTempDirectory("bw-sim")
        val clock = Ticking()
        val service = BatchWiseService(FileStore(dir), clock = clock)
        val phones = listOf(Phone("a", service, clock), Phone("b", service, clock))
        try { return block(service, phones) } finally {
            phones.forEach { it.driver.close() }
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun aPhoneKeepsWhatTheChangesSay() = property(trials = TRIALS, seed = SEED) { t -> household { _, (phone) ->
        var whole = Snapshot()
        val done = mutableListOf<Change>()
        repeat(1 + t.pick(8)) {
            val c = ChangeGen.change(t)
            val next = try { c.apply(whole) } catch (_: IllegalArgumentException) { return@repeat }
            phone.edit("edit", listOf(c))
            whole = next
            done += c
        }
        differ(held(whole), held(phone.store))?.let { "$it\nafter $done" }
    } }

    @Test
    fun everyoneEndsUpWithTheSameHousehold() = property(trials = TRIALS, seed = SEED) { t -> household { service, phones ->
        val story = mutableListOf<String>()
        var started = 0
        fun changes() = List(1 + t.pick(2)) { ChangeGen.change(t).let { c ->
            // New things get an id of their own, so an area never has two types and a batch is only started once.
            when (c) {
                is Change.UpsertStorageArea -> c.copy(area = c.area.copy(type = StorageLocation.entries[c.area.id.last().digitToInt() % 3]))
                is Change.StartProcess -> c.copy(item = c.item.copy(id = "new${started++}"))
                else -> c
            }
        } }
        repeat(1 + t.pick(8)) {
            val phone = t.of(phones)
            val name = phone.client.toString().let { if (phone === phones[0]) "a" else "b" }
            when (t.pick(4)) {
                0, 1 -> changes().let { c -> val s = t.of("one", "two"); story += "$name edits $s: $c"; phone.edit(s, c) }
                2 -> changes().filter { c -> c !is Change.SetDrinkCount || service.snapshot.data.drinks.any { it.id == c.drinkId } }.let { c ->
                    story += "an agent: $c"
                    try { runBlocking { service.submit(Principal.admin("agent", "agent"), "agent", c) } } catch (_: IllegalArgumentException) {} catch (_: NotFoundException) {}
                }
                else -> {
                    var at = t.pick(4)
                    val kind = t.pick(3)
                    val during = if (kind == 2) changes() else emptyList()
                    story += "$name syncs" + when (kind) { 1 -> ", losing answer $at"; 2 -> ", and at answer $at edits $during"; else -> "" }
                    phone.wire.trouble = {
                        if (at-- == 0) {
                            if (kind == 1) throw IOException("connection reset")
                            if (kind == 2) phone.edit("one", during)
                        }
                    }
                    try { phone.client.sync() } catch (_: IOException) {}
                    phone.wire.trouble = {}
                }
            }
        }
        // Everyone is home and online: two rounds, so that each has seen what the other sent.
        repeat(2) { phones.forEach { it.client.sync() } }
        val truth = held(service.snapshot)
        phones.withIndex().firstNotNullOfOrNull { (i, p) -> differ(truth, held(p.store))?.let { "phone ${"ab"[i]}: $it\n" + story.joinToString("\n") } }
    } }

    private companion object {
        /** More, or others: `BATCHWISE_TRIALS=5000 BATCHWISE_SEED=7 ./gradlew :app-android:testDebugUnitTest --tests '*Simulation*'`. */
        val TRIALS = System.getenv("BATCHWISE_TRIALS")?.toInt() ?: 500
        val SEED = System.getenv("BATCHWISE_SEED")?.toInt() ?: 20261227
    }
}
