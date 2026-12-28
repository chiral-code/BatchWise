package io.github.wellnoted.batchwise.data

import io.github.wellnoted.batchwise.core.household.Attendee
import io.github.wellnoted.batchwise.core.household.MealSource
import io.github.wellnoted.batchwise.core.household.PlanEntry
import io.github.wellnoted.batchwise.core.people.Person
import io.github.wellnoted.batchwise.core.recipe.Recipe
import io.github.wellnoted.batchwise.core.recipe.RecipeIngredient
import io.github.wellnoted.batchwise.core.state.Change
import io.github.wellnoted.batchwise.core.units.MeasureUnit
import io.github.wellnoted.batchwise.server.BatchWiseService
import io.github.wellnoted.batchwise.server.Config
import io.github.wellnoted.batchwise.server.auth.Principal
import io.github.wellnoted.batchwise.server.auth.Tokens
import io.github.wellnoted.batchwise.server.foods.UsdaDatabase as ServerUsda
import io.github.wellnoted.batchwise.server.store.FileStore
import io.github.wellnoted.batchwise.server.web.PageFetcher
import io.github.wellnoted.batchwise.server.web.batchWiseModule
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import kotlinx.coroutines.runBlocking
import java.net.ServerSocket
import java.nio.file.Files
import java.time.Instant
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Two phones and an agent against the real server, over HTTP. */
class SyncTest {
    private val token = "bw_test_device_token"
    private val dir = Files.createTempDirectory("bw-sync")
    private val service: BatchWiseService = run {
        buildFoodsDb(dir.resolve("foods.sqlite"))
        BatchWiseService(FileStore(dir), ServerUsda.open(dir.resolve("foods.sqlite")))
    }
    private val port = ServerSocket(0).use { it.localPort }
    private val engine = run {
        val config = Config(dir, "127.0.0.1", port, listOf("localhost", "127.0.0.1"), token, false, dir.resolve("foods.sqlite"), null, "Test")
        embeddedServer(CIO, host = "127.0.0.1", port = port) { batchWiseModule(service, config, PageFetcher(false)) }.start(wait = false)
    }

    @AfterTest
    fun stop() = engine.stop(100, 500)

    private fun phone(name: String, clockStart: String = "2026-10-19T12:00:00Z"): Pair<Store, SyncClient> {
        val store = memoryStoreAt(clockStart)
        return store to SyncClient(store, HttpTransport("http://127.0.0.1:$port", token), name)
    }

    private val bowl = Recipe(
        "r-1", "Test Bowl", 2.0,
        listOf(
            RecipeIngredient("Chicken breast", quantity = 400.0, unit = MeasureUnit.G),
            RecipeIngredient("Greek yogurt", quantity = 200.0, unit = MeasureUnit.G),
        ),
    )

    private fun dinner(date: String, recipeId: String = "r-1") = PlanEntry(
        "$date:dinner:ande+thomas", date, "dinner", MealSource.FromRecipe(recipeId), listOf(Attendee("thomas"), Attendee("ande")),
    )

    /** The push reaches the server, but its answer never reaches the phone, as when the signal drops. */
    private class LosesReplies(private val real: SyncTransport, var losing: Boolean = true) : SyncTransport by real {
        override fun post(path: String, body: String): String {
            val reply = real.post(path, body)
            if (losing && path == "/sync/push") throw java.io.IOException("connection reset")
            return reply
        }
    }

    @Test
    fun aPushWhoseReplyIsLostIsNotCountedTwice() = runBlocking {
        val store = memoryStoreAt("2026-10-19T12:00:00Z")
        val net = LosesReplies(HttpTransport("http://127.0.0.1:$port", token), losing = false)
        val phone = SyncClient(store, net, "phone-a")
        store.commit("Set up", listOf(Change.UpsertPerson(Person("ande", "Ande", kcalOverride = 1200.0))))
        phone.sync()

        store.commit("Water", listOf(Change.AddWater("ande", "2026-10-19", 250.0)))
        store.commit("Water", listOf(Change.AddWater("ande", "2026-10-19", 300.0)))
        net.losing = true
        repeat(3) { runCatching { phone.sync() } }
        // More with the same summary, which goes up joined to the two the server already has.
        store.commit("Water", listOf(Change.AddWater("ande", "2026-10-19", 400.0)))
        runCatching { phone.sync() }
        net.losing = false
        phone.sync()

        val drunk = listOf(250.0, 300.0, 400.0)
        assertEquals(drunk, service.snapshot.data.water.single().addsMl, "on the server")
        assertEquals(drunk, store.water("2026-10-19", "2026-10-19").single().addsMl, "on the phone")
        assertEquals(0L, store.outboxSize())
        assertEquals(3L, service.store.lastSeq, "set up, the first two, the third")
    }

    @Test
    fun aSkippedBatchAboutSomeoneNewIsTakenBackToo() = runBlocking {
        val (a, syncA) = phone("phone-a")
        a.commit("Set up", listOf(Change.UpsertRecipe(bowl)))
        syncA.sync()
        val (b, syncB) = phone("phone-b", "2026-10-19T13:00:00Z")
        syncB.sync()
        // The person and what's logged for them go up in one push. The second part clashes with phone B's later meal.
        a.commit("Add Kim", listOf(Change.UpsertPerson(Person("kim", "Kim", kcalOverride = 2000.0))))
        a.commit("Dinner", listOf(Change.UpsertPlanEntry(dinner("2026-10-19")), Change.AddWater("kim", "2026-10-19", 250.0)))
        b.commit("Dinner out", listOf(Change.UpsertPlanEntry(dinner("2026-10-19").copy(note = "at Mom's"))))
        syncB.sync()
        assertTrue("wasn't applied" in syncA.sync().conflicts.single())
        assertEquals(listOf("kim"), service.snapshot.data.household.people.map { it.id })
        assertEquals(emptyList(), service.snapshot.data.water.flatMap { it.addsMl })
        assertEquals(emptyList(), a.water("2026-10-19", "2026-10-19").flatMap { it.addsMl })
    }

    @Test
    fun myOwnSyncedEditCanStillBeUndone() = runBlocking {
        val (a, syncA) = phone("phone-a")
        a.commit("Set up", listOf(Change.UpsertPerson(Person("ande", "Ande", kcalOverride = 1200.0))))
        syncA.sync()
        // Its event comes back as a whole record, not as what was sent, so the phone applies it. That isn't someone else's change.
        val drank = a.commit("Water", listOf(Change.AddWater("ande", "2026-10-19", 250.0)))!!
        syncA.sync()
        a.undo(drank)
        syncA.sync()
        assertEquals(emptyList(), a.water("2026-10-19", "2026-10-19").flatMap { it.addsMl })
        assertEquals(emptyList(), service.snapshot.data.water.flatMap { it.addsMl })
    }

    @Test
    fun aSkippedBatchIsTakenBackWhole() = runBlocking {
        val (a, syncA) = phone("phone-a")
        a.commit("Set up", listOf(Change.UpsertPerson(Person("thomas", "Thomas", kcalOverride = 2200.0)), Change.UpsertPerson(Person("ande", "Ande", kcalOverride = 1200.0)), Change.UpsertRecipe(bowl)))
        syncA.sync()
        val (b, syncB) = phone("phone-b", "2026-10-19T13:00:00Z")
        syncB.sync()
        // Phone A plans two days offline, as part of one act that can't be split. Later, but synced first, phone B plans one of them differently.
        a.commit("Plan two days", listOf(Change.SetDislikes(listOf("olives")), Change.UpsertPlanEntry(dinner("2026-10-20")), Change.UpsertPlanEntry(dinner("2026-10-21"))))
        val other = dinner("2026-10-20").copy(note = "at Mom's")
        b.commit("Dinner out", listOf(Change.UpsertPlanEntry(other)))
        syncB.sync()
        val report = syncA.sync()
        assertTrue("wasn't applied" in report.conflicts.single(), report.conflicts.toString())
        // Not only the day that clashed: phone A shows what the server and phone B have.
        assertEquals(listOf(other), service.snapshot.data.plan)
        assertEquals(listOf(other), a.planEntries("2026-10-01", "2026-10-31"))
        assertEquals(emptyList(), a.household()!!.dislikes)
        syncB.sync()
        assertEquals(listOf(other), b.planEntries("2026-10-01", "2026-10-31"))
    }

    @Test
    fun eatenMarksReachTheOtherPhone() = runBlocking {
        val (a, syncA) = phone("phone-a")
        a.commit("Set up household", listOf(Change.UpsertPerson(Person("thomas", "Thomas", kcalOverride = 2200.0)), Change.UpsertPerson(Person("ande", "Ande", kcalOverride = 1200.0))))
        a.commit("Import", listOf(Change.UpsertRecipe(bowl)))
        val entry = dinner("2026-10-20")
        a.commit("Plan dinner", listOf(Change.UpsertPlanEntry(entry)))
        // A mark made before marks synced: shared once on the next sync.
        a.db.appQueries.markEaten(entry.id, "ande", entry.date)
        syncA.sync()
        assertTrue(service.snapshot.data.eaten.any { it.entryId == entry.id && it.personId == "ande" })

        val (b, syncB) = phone("phone-b", "2026-10-19T13:00:00Z")
        syncB.sync()
        assertEquals(setOf(entry.id to "ande"), b.eaten("2026-10-20", "2026-10-20"))

        // Thomas marks his dinner on phone B; phone A sees it after both sync.
        b.setEaten(entry, "thomas", true)
        syncB.sync(); syncA.sync()
        assertEquals(setOf(entry.id to "ande", entry.id to "thomas"), a.eaten("2026-10-20", "2026-10-20"))

        // And unmarking travels too.
        a.setEaten(entry, "ande", false)
        syncA.sync(); syncB.sync()
        assertEquals(setOf(entry.id to "thomas"), b.eaten("2026-10-20", "2026-10-20"))
    }

    @Test
    fun aPulledPageTicksOpenScreensOnce() = runBlocking {
        val (a, syncA) = phone("phone-a")
        a.commit("Set up household", listOf(Change.UpsertPerson(Person("thomas", "Thomas", kcalOverride = 2200.0)), Change.UpsertPerson(Person("ande", "Ande", kcalOverride = 1200.0))))
        a.commit("Import", listOf(Change.UpsertRecipe(bowl)))
        syncA.sync()
        val (b, syncB) = phone("phone-b", "2026-10-19T13:00:00Z")
        syncB.sync()

        // Thirty batches from phone A, more than one page of events.
        (1..30).forEach { d -> a.commit("Plan day $d", listOf(Change.UpsertPlanEntry(dinner("2026-11-%02d".format(d))))) }
        syncA.sync()
        val before = b.changes.value
        val report = syncB.sync()
        assertEquals(30, report.pulledEvents)
        assertEquals(30, b.planEntries("2026-11-01", "2026-11-30").size)
        // Two pages, plus the sync's own bookkeeping, rather than two ticks per event.
        assertTrue(b.changes.value - before <= 5, "ticks: ${b.changes.value - before}")
    }

    @Test
    fun phonesAndAnAgentShareOneHousehold() = runBlocking {
        val (a, syncA) = phone("phone-a")
        a.commit("Set up household", listOf(Change.UpsertPerson(Person("thomas", "Thomas", kcalOverride = 2200.0)), Change.UpsertPerson(Person("ande", "Ande", kcalOverride = 1200.0))))
        a.commit("Import", listOf(Change.UpsertRecipe(bowl), Change.UpsertRecipe(bowl.copy(id = "r-2", title = "Other Bowl"))))
        a.commit("Plan dinner", listOf(Change.UpsertPlanEntry(dinner("2026-10-20"))))

        val first = syncA.sync()
        assertEquals(3, first.pushedBatches)
        assertEquals(3, first.skippedOwnEvents, "own events aren't downloaded again")
        assertEquals(0L, a.outboxSize())
        assertEquals(2, service.snapshot.library.recipes.size)
        assertNull(a.latestUndoable(), "pushed changes are undone on the server, not locally")

        // An agent with the default token proposes a match; the phone approves it and the pull applies it.
        val agent = Principal("agent", "claude", Tokens.DEFAULT_AGENT_SCOPES, admin = false)
        assertEquals("proposed", service.confirmMatch(agent, "Greek yogurt", "usda:5").status)
        val pending = syncA.pendingProposals()
        assertEquals(1, pending.size)
        assertEquals("claude", pending.single().actorName)
        syncA.decide(pending.single().id, approve = true)
        val afterApprove = syncA.sync()
        assertEquals(1, afterApprove.pulledEvents)
        assertEquals("usda:5", a.recipe("r-1")!!.ingredients[1].foodId)
        assertEquals("usda:5", a.recipe("r-2")!!.ingredients[1].foodId)
        assertEquals(mapOf("greek yogurt" to "usda:5"), a.confirmedMatches())

        // A fresh phone takes the snapshot.
        val (b, syncB) = phone("phone-b", "2026-10-19T13:00:00Z")
        assertTrue(syncB.sync().tookSnapshot)
        assertEquals(listOf("thomas", "ande"), b.household()!!.people.map { it.id })
        assertEquals("usda:5", b.recipe("r-1")!!.ingredients[1].foodId)
        assertEquals(1, b.planEntries("2026-10-19", "2026-10-25").size)

        // B swaps Tuesday's dinner; A pulls it.
        b.commit("Swap dinner", listOf(Change.UpsertPlanEntry(dinner("2026-10-20", "r-2"))))
        syncB.sync()
        syncA.sync()
        assertEquals("r-2", (a.planEntries("2026-10-20", "2026-10-20").single().source as MealSource.FromRecipe).recipeId)

        // Both edit Wednesday offline. B's edit is newer, so A's is skipped by the server and replaced by B's.
        a.commit("A plans Wednesday", listOf(Change.UpsertPlanEntry(dinner("2026-10-21", "r-1"))))
        b.commit("B plans Wednesday", listOf(Change.UpsertPlanEntry(dinner("2026-10-21", "r-2"))))
        syncB.sync()
        val conflicted = syncA.sync()
        assertEquals(1, conflicted.conflicts.size, conflicted.toString())
        assertEquals("r-2", (a.planEntries("2026-10-21", "2026-10-21").single().source as MealSource.FromRecipe).recipeId)
        assertEquals(0L, a.outboxSize())

        // A server-side undo comes down like any other event.
        val last = service.store.auditIndex.last { it.summary == "B plans Wednesday" }
        service.undo(Principal.admin("phone-b", "phone"), last.id)
        syncA.sync()
        assertTrue(a.planEntries("2026-10-21", "2026-10-21").isEmpty())
    }

    @Test
    fun oneClashKeepsTheRestOfThePlanOnBothPhones() = runBlocking {
        val (a, syncA) = phone("phone-a")
        a.commit("Set up household", listOf(Change.UpsertPerson(Person("thomas", "Thomas", kcalOverride = 2200.0)), Change.UpsertPerson(Person("ande", "Ande", kcalOverride = 1200.0))))
        a.commit("Import", listOf(Change.UpsertRecipe(bowl), Change.UpsertRecipe(bowl.copy(id = "r-2", title = "Other Bowl"))))
        syncA.sync()
        val (b, syncB) = phone("phone-b", "2026-10-19T13:00:00Z")
        syncB.sync()
        a.commit("Create plan", (1..14).map { Change.UpsertPlanEntry(dinner("2026-11-%02d".format(it))) })
        b.commit("Plan dinner", listOf(Change.UpsertPlanEntry(dinner("2026-11-03", "r-2"))))
        syncB.sync()
        val report = syncA.sync()
        assertTrue(report.conflicts.single().contains("except for 1 thing"), report.conflicts.toString())
        syncB.sync()
        val server = service.snapshot.data.plan.sortedBy { it.date }
        assertEquals(14, server.size)
        assertEquals("r-2", (server[2].source as MealSource.FromRecipe).recipeId)
        assertEquals(server, a.planEntries("2026-11-01", "2026-11-14").sortedBy { it.date })
        assertEquals(server, b.planEntries("2026-11-01", "2026-11-14").sortedBy { it.date })
    }

    @Test
    fun syncsThatOverlapSendAnEditOnce() = runBlocking {
        val (a, _) = phone("phone-a")
        a.commit("Import", listOf(Change.UpsertRecipe(bowl)))
        val clients = List(4) { SyncClient(a, HttpTransport("http://127.0.0.1:$port", token), "phone-a") }
        clients.map { c -> kotlin.concurrent.thread { c.sync() } }.forEach { it.join() }
        assertEquals(listOf("Import"), service.store.auditIndex.map { it.summary })
    }
}

/** A store whose clock starts at [start] and ticks a second per read. */
fun memoryStoreAt(start: String): Store {
    val driver = app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver(app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver.IN_MEMORY)
    io.github.wellnoted.batchwise.db.AppDatabase.Schema.create(driver)
    var t = Instant.parse(start)
    return Store(driver) { t.also { t = t.plusSeconds(1) } }
}
