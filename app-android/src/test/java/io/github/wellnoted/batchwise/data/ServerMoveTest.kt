package io.github.wellnoted.batchwise.data

import io.github.wellnoted.batchwise.core.household.InventoryItem
import io.github.wellnoted.batchwise.core.household.StorageLocation
import io.github.wellnoted.batchwise.core.people.Person
import io.github.wellnoted.batchwise.core.recipe.Recipe
import io.github.wellnoted.batchwise.core.recipe.RecipeIngredient
import io.github.wellnoted.batchwise.core.state.Change
import io.github.wellnoted.batchwise.core.units.MeasureUnit
import io.github.wellnoted.batchwise.core.units.Quantity
import io.github.wellnoted.batchwise.server.BatchWiseService
import io.github.wellnoted.batchwise.server.Config
import io.github.wellnoted.batchwise.server.store.FileStore
import io.github.wellnoted.batchwise.server.web.PageFetcher
import io.github.wellnoted.batchwise.server.web.batchWiseModule
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import java.io.IOException
import java.net.ServerSocket
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Replies that get lost, servers restored from a backup, and servers replaced by another, all against the real server. */
class ServerMoveTest {
    private val token = "bw_test_device_token"

    private inner class Server(val dir: Path = Files.createTempDirectory("bw-move")) {
        val service = BatchWiseService(FileStore(dir), null)
        val port = ServerSocket(0).use { it.localPort }
        private val engine = run {
            val config = Config(dir, "127.0.0.1", port, listOf("localhost", "127.0.0.1"), token, false, dir.resolve("foods.sqlite"), null, "Test")
            embeddedServer(CIO, host = "127.0.0.1", port = port) { batchWiseModule(service, config, PageFetcher(false)) }.start(wait = false)
        }.also { e -> running += { e.stop(50, 500) } }

        fun can() = service.snapshot.data.inventory.firstOrNull { it.id == "beans" }?.quantity?.amount
    }

    private val running = mutableListOf<() -> Unit>()

    @AfterTest
    fun stop() = running.forEach { it() }

    /** A phone whose server can change, and whose next push can lose its reply after the server took it. */
    private inner class Phone(name: String, var server: Server, clock: String = "2026-10-19T12:00:00Z") {
        val store = memoryStoreAt(clock)
        var loseReply = false
        private val transport = object : SyncTransport {
            private val real get() = HttpTransport("http://127.0.0.1:${server.port}", token)
            override fun get(path: String) = real.get(path)
            override fun post(path: String, body: String) = real.post(path, body).also {
                if (loseReply && path == "/sync/push") { loseReply = false; throw IOException("connection reset") }
            }
        }
        private val client = SyncClient(store, transport, name, imagesDir = null)
        fun sync() = client.sync()
        fun can() = store.inventory().firstOrNull { it.id == "beans" }?.quantity?.amount
        fun use(n: Double = 1.0) = store.commit("Use a can", listOf(Change.AdjustInventory("beans", -n)))!!
    }

    private fun copyOf(from: Path): Path = Files.createTempDirectory("bw-backup").also { to ->
        Files.walk(from).use { files -> files.filter { it != from }.forEach { Files.copy(it, to.resolve(from.relativize(it).toString())) } }
    }

    private val soup = Recipe("soup", "Soup", 2.0, listOf(RecipeIngredient("Beans", quantity = 400.0, unit = MeasureUnit.G)))

    private fun Phone.setUp() {
        store.commit("People", listOf(Change.UpsertPerson(Person("thomas", "Thomas", kcalOverride = 2200.0))))
        store.commit("Beans", listOf(Change.UpsertInventoryItem(InventoryItem("beans", "Beans", quantity = Quantity(10.0, MeasureUnit.PIECE), location = StorageLocation.PANTRY))))
        store.commit("Recipes", listOf(Change.UpsertRecipe(soup)))
        sync()
    }

    @Test
    fun aPushWhoseReplyIsLostCountsOnce() {
        val server = Server()
        val a = Phone("a", server)
        a.setUp()
        a.use(); a.use()
        a.loseReply = true
        assertFailsWith<IOException> { a.sync() }
        assertEquals(8.0, server.can(), "the server took it")
        // One more of the same goes into the same push as the two the server already has.
        a.use()
        a.sync()
        assertEquals(7.0, server.can())
        assertEquals(7.0, a.can())
        assertEquals(0L, a.store.outboxSize())

        // Nothing new: the whole push is a repeat, also for a server started again since.
        a.use()
        a.loseReply = true
        assertFailsWith<IOException> { a.sync() }
        a.server = Server(server.dir)
        val events = a.server.service.store.lastSeq
        a.sync()
        assertEquals(6.0, a.server.can())
        assertEquals(6.0, a.can())
        assertEquals(events, a.server.service.store.lastSeq)
    }

    @Test
    fun aRestoredServerGetsBackWhatItLostAndEveryPhoneCatchesUp() {
        val old = Server()
        val a = Phone("a", old)
        val b = Phone("b", old, "2026-10-19T12:30:00Z")
        a.setUp()
        b.sync()
        a.use()
        a.sync()
        val backup = copyOf(old.dir)

        // After the backup: both use cans, and the phones see each other's.
        a.use(2.0); a.sync()
        b.use(3.0); b.sync(); a.sync()
        assertEquals(4.0, a.can())
        // This one never reached the old server.
        a.store.commit("Rename", listOf(Change.UpsertRecipe(soup.copy(title = "Bean soup"))))

        val restored = Server(backup)
        assertEquals(9.0, restored.can())
        a.server = restored
        b.server = restored
        val report = a.sync()
        assertTrue(report.conflicts.any { "earlier state" in it && "1 change " in it }, report.conflicts.toString())
        assertEquals(7.0, restored.can(), "a's two cans are back, once")
        assertEquals(7.0, a.can(), "b's three aren't there yet")
        assertEquals("Bean soup", restored.service.snapshot.library.recipes.single().title)
        assertEquals(0L, a.store.outboxSize())

        b.sync(); a.sync()
        assertEquals(4.0, restored.can())
        assertEquals(4.0, a.can())
        assertEquals(4.0, b.can())
        assertEquals("Bean soup", b.store.recipe("soup")!!.title)
        assertEquals(emptyList(), a.sync().conflicts, "noticed once")

        // And the feed works from here on.
        a.use(); a.sync(); b.sync()
        assertEquals(3.0, b.can())
    }

    @Test
    fun aRestoredServerThatHasMovedOnIsStillNoticed() {
        val old = Server()
        val a = Phone("a", old)
        a.setUp()
        val backup = copyOf(old.dir)
        a.use(); a.sync()

        // A new phone makes as many events as a had seen, so the numbers alone look fine.
        val restored = Server(backup)
        val c = Phone("c", restored, "2026-10-19T14:00:00Z")
        c.sync()
        c.store.commit("Dislikes", listOf(Change.SetDislikes(listOf("olives"))))
        c.sync()
        assertEquals(old.service.store.lastSeq, restored.service.store.lastSeq)
        a.server = restored
        a.sync()
        assertEquals(listOf("olives"), a.store.household()!!.dislikes)
        assertEquals(9.0, a.can())
        assertEquals(9.0, restored.can())
    }

    @Test
    fun anEmptyServerGetsThePhonesHouseholdAndNothingIsWiped() {
        val a = Phone("a", Server())
        a.setUp()
        a.use(); a.sync()
        val before = a.store.wholeSnapshot()

        val empty = Server()
        a.server = empty
        a.use()
        a.sync()
        assertEquals(8.0, a.can())
        assertEquals(8.0, empty.can())
        assertEquals(before.library, a.store.wholeSnapshot().library)
        assertEquals(before.data.household, a.store.household())
        assertEquals(listOf("thomas"), empty.service.snapshot.data.household.people.map { it.id })
        assertEquals(listOf("Soup"), empty.service.snapshot.library.recipes.map { it.title })

        val b = Phone("b", empty)
        assertTrue(b.sync().tookSnapshot)
        assertEquals(8.0, b.can())
    }

    @Test
    fun anotherHouseholdsServerAddsWhatItHasAndWipesNothing() {
        val a = Phone("a", Server())
        a.setUp()
        a.use(); a.sync()

        val other = Server()
        val c = Phone("c", other)
        c.store.commit("People", listOf(Change.UpsertPerson(Person("ande", "Ande", kcalOverride = 1800.0))))
        (1..9).forEach { c.store.commit("Recipe $it", listOf(Change.UpsertRecipe(soup.copy(id = "r$it", title = "Dish $it")))) }
        c.sync()
        a.server = other
        a.sync()
        assertEquals(setOf("thomas", "ande"), a.store.household()!!.people.map { it.id }.toSet())
        assertEquals(10, a.store.summaries().size)
        assertEquals(9.0, a.can())
        assertNull(other.can(), "and the other household doesn't get this one's kitchen")
        assertEquals(emptyList(), a.sync().conflicts)
    }

    @Test
    fun undoLeavesAnotherPhonesLaterChangeAlone() {
        val server = Server()
        val a = Phone("a", server)
        a.setUp()
        val b = Phone("b", server, "2026-10-19T13:00:00Z")
        b.sync()

        val renamed = a.store.commit("Rename", listOf(Change.UpsertRecipe(soup.copy(title = "Bean soup"))))!!
        val used = a.use()
        a.sync(); b.sync()
        b.store.commit("Rename again", listOf(Change.UpsertRecipe(soup.copy(title = "Ande's soup"))))
        b.sync(); a.sync()
        val refused = assertFailsWith<UndoRefused> { a.store.undo(renamed) }
        assertTrue("another phone" in refused.message!!, refused.message)
        assertEquals("Ande's soup", a.store.recipe("soup")!!.title)

        // What nobody else touched can still be undone, and so can a change made on top of theirs.
        assertNotNull(a.store.undo(used))
        val mine = a.store.commit("Rename back", listOf(Change.UpsertRecipe(soup)))!!
        a.store.undo(mine)
        assertEquals("Ande's soup", a.store.recipe("soup")!!.title)
    }
}
