package io.github.wellnoted.batchwise.data

import io.github.wellnoted.batchwise.core.people.Person
import io.github.wellnoted.batchwise.core.shopping.ExtraItem
import io.github.wellnoted.batchwise.core.state.Change
import io.github.wellnoted.batchwise.server.BatchWiseService
import io.github.wellnoted.batchwise.server.Config
import io.github.wellnoted.batchwise.server.auth.Principal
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
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** One list shared by a household's phones, several households on one phone, and a person's own list. */
class SharedListsTest {
    private val running = mutableListOf<() -> Unit>()

    private val keystore = SyncToken.box

    @kotlin.test.BeforeTest
    fun start() { SyncToken.box = SyncToken.Box({ "sealed:" + it.reversed() }, { it.removePrefix("sealed:").reversed() }) }

    @AfterTest
    fun tearDown() { stop(); SyncToken.box = keystore }

    private fun stop() = running.forEach { it() }

    private inner class Server(private val name: String) {
        private val dir = Files.createTempDirectory("bw-lists")
        val token = "bw_${name.filter(Char::isLetter)}_device_token"
        val service = BatchWiseService(FileStore(dir), null)
        val port = ServerSocket(0).use { it.localPort }
        val url = "http://127.0.0.1:$port"
        private val engine = embeddedServer(CIO, host = "127.0.0.1", port = port) {
            batchWiseModule(service, Config(dir, "127.0.0.1", port, listOf("localhost", "127.0.0.1"), token, false, dir.resolve("foods.sqlite"), null, name), PageFetcher(false))
        }.start(wait = false)

        init { running += { engine.stop(50, 200) } }

        fun phone(id: String): Pair<Store, SyncClient> = memoryStore().let { it to SyncClient(it, HttpTransport(url, token), id, null) }
        fun link(): PairingLink = PairingLink(url, phone("asker").second.createPairing(5).code, name)
        fun seed(vararg changes: Change) = runBlocking { service.submit(Principal.admin("setup", "setup"), "seed", changes.toList()) }
        val checks get() = service.snapshot.data.listChecks
    }

    private val week = RangeList.listKey("2026-10-19", "2026-10-25")

    @Test
    fun onePhoneSeesWhatTheOtherPickedUp() {
        val home = Server("Home")
        home.seed(Change.UpsertPerson(Person("sam", "Sam", kcalOverride = 2000.0)))
        val (a, syncA) = home.phone("phone-a")
        val (b, syncB) = home.phone("phone-b")
        syncA.sync(); syncB.sync()

        a.setChecked(week, "milk", true)
        a.setChecked(week, "eggs", true)
        b.setChecked(week, "rice", true)
        syncA.syncRecords(); syncB.syncRecords(); syncA.syncRecords()
        assertEquals(setOf("milk", "eggs", "rice"), a.checkedItems(week))
        assertEquals(setOf("milk", "eggs", "rice"), b.checkedItems(week))

        // Both touch the same item: nobody is told about a conflict, and both end up the same.
        a.setChecked(week, "milk", false)
        b.setChecked(week, listOf("milk", "salt"), true)
        val reports = listOf(syncA.syncRecords(), syncB.syncRecords(), syncA.syncRecords())
        assertEquals(emptyList(), reports.flatMap { it.conflicts })
        assertEquals(a.checkedItems(week), b.checkedItems(week))
        assertEquals(a.checkedItems(week), home.checks[week])

        // What's been put away travels too, so the other phone doesn't offer to put it away again.
        a.setChecked(RangeList.putAwayKey(week), listOf("eggs", "rice"), true)
        syncA.syncRecords(); syncB.syncRecords()
        assertEquals(setOf("eggs", "rice"), b.checkedItems(RangeList.putAwayKey(week)))

        // A phone that joins later starts with the same.
        val (late, syncLate) = home.phone("phone-c")
        syncLate.sync()
        assertEquals(b.checkedItems(week), late.checkedItems(week))
        assertEquals(setOf("eggs", "rice"), late.checkedItems(RangeList.putAwayKey(week)))
    }

    @Test
    fun checksStayOutOfTheHistoryAndNeedAChange() {
        val s = memoryStore()
        val edit = s.commit("Set up household", listOf(Change.UpsertPerson(Person("sam", "Sam", kcalOverride = 2000.0))))
        assertNotNull(s.setChecked(week, "milk", true))
        assertNull(s.setChecked(week, "milk", true), "it already was")
        repeat(60) { s.setChecked(week, "milk", it % 2 == 1) }
        assertEquals(listOf("Set up household"), s.recentChanges(10).map { it.summary })
        assertEquals(edit, s.latestUndoable()?.localId, "ticking a list doesn't hide the edit before it")
    }

    @Test
    fun checksFromBeforeTheyWereSharedGoUpOnce() {
        val home = Server("Home")
        home.seed(Change.UpsertPerson(Person("sam", "Sam", kcalOverride = 2000.0)))
        val (s, sync) = home.phone("phone-a")
        s.commit("Something of its own", listOf(Change.UpsertExtraItem(ExtraItem("x1", "Candles"))))
        val now = RangeList.listKey("2026-10-19", "2099-10-25")
        val trip = RangeList.listKey("2026-10-19", "2099-10-25", "trip-1")
        listOf(now to "milk", trip to "sunscreen", RangeList.listKey("2020-01-06", "2020-01-12") to "old").forEach { (list, item) -> s.db.appQueries.setCheck(list, item, 1) }
        s.db.appQueries.setCheck(now, "eggs", 0)
        sync.syncRecords()
        assertEquals(mapOf(now to setOf("milk"), trip to setOf("sunscreen")), home.checks)
        assertNull(s.shareLocalChecks())
    }

    @Test
    fun aPhoneShowsTheListsOfTwoHouseholdsAndKeepsThemApart() {
        val home = Server("Home")
        val mom = Server("Mom's house")
        home.seed(Change.UpsertPerson(Person("sam", "Sam", kcalOverride = 2000.0)), Change.UpsertExtraItem(ExtraItem("h1", "Candles")))
        mom.seed(Change.UpsertPerson(Person("mom", "Mom", kcalOverride = 2000.0)), Change.UpsertExtraItem(ExtraItem("m1", "Cat litter")))
        val main = memoryStore()
        Pairing.redeem(main, home.link(), "Phone")
        SyncClient.configured(main)!!.syncRecords()

        val files = mutableMapOf<String, Store>()
        fun households() = OtherHouseholds(main, null, { files.getOrPut(it, ::memoryStore) }, { files.remove(it) })
        val others = households()
        val h = others.join(mom.link(), "Phone")
        assertEquals("Mom's house", h.name)
        assertNull(others.sync(h)!!.error)
        assertEquals(listOf("Cat litter"), h.store.extras().map { it.name })
        assertEquals(listOf("Candles"), main.extras().map { it.name })
        assertEquals(home.url, main.meta(SyncClient.META_URL), "the phone's own household is where it was")

        // Things added and checked on one list reach only that household.
        Extras.add(h.store, h.catalog, listOf(ExtraItem(Extras.newId(), "Bird seed")))
        h.store.setChecked(week, "cat litter", true)
        others.sync(h)
        SyncClient.configured(main)!!.syncRecords()
        assertEquals(setOf("Cat litter", "Bird seed"), mom.service.snapshot.data.extras.map { it.name }.toSet())
        assertEquals(setOf("cat litter"), mom.checks[week])
        assertEquals(listOf("Candles"), home.service.snapshot.data.extras.map { it.name })
        assertEquals(emptyMap(), home.checks)

        // It's still there when the app starts again, under the name it was given.
        others.rename(h.id, "Mom")
        assertEquals(listOf("Mom"), households().all.value.map { it.name })

        // Joining again renews its access and keeps its name; a used code changes nothing.
        val link = mom.link()
        assertEquals(h.id, others.join(link, "Phone").id)
        assertEquals("Mom", others.all.value.single().name)
        assertFailsWith<SyncHttpException> { others.join(link.copy(code = "WRONG-CODE"), "Phone") }
        assertEquals(1, others.all.value.size)

        // Leaving takes it off the phone and its access with it.
        val token = SyncToken.get(others.all.value.single().store)!!
        others.leave(h.id)
        assertEquals(emptyList(), others.all.value)
        assertEquals(emptyMap(), files)
        assertEquals(401, assertFailsWith<SyncHttpException> { HttpTransport(mom.url, token).get("/sync/changes?after=0&limit=1") }.code)
    }

    @Test
    fun aHouseholdOutOfReachKeepsItsListAndSaysSo() {
        val mom = Server("Mom's house")
        mom.seed(Change.UpsertExtraItem(ExtraItem("m1", "Cat litter")))
        val others = OtherHouseholds(memoryStore(), null, { memoryStore() }, {})
        val h = others.join(mom.link(), "Phone")
        assertNull(others.sync(h)!!.error)
        val at = assertNotNull(OtherHouseholds.lastSynced(h.store))
        assertTrue(at <= Instant.now())
        val quiet = h.store.changes.value
        others.sync(h)
        assertEquals(quiet, h.store.changes.value, "a sync with nothing new doesn't reload the screen")
        stop()
        assertNotNull(others.sync(h)!!.error)
        assertNotNull(OtherHouseholds.lastError(h.store))
        assertEquals(at, OtherHouseholds.lastSynced(h.store))
        assertEquals(listOf("Cat litter"), h.store.extras().map { it.name })
    }

    @Test
    fun aPersonsOwnListStaysTheirsWhateverTheHouseholdDoes() {
        val home = Server("Home")
        home.seed(Change.UpsertPerson(Person("sam", "Sam", kcalOverride = 2000.0)))
        val s = memoryStore()
        MyList.add(s, " Birthday card ")
        MyList.add(s, "Stamps")
        MyList.add(s, "Tape")
        val (card, stamps, tape) = MyList.items(s)
        assertEquals("Birthday card", card.name)
        assertEquals(0, s.outboxSize(), "it isn't the household's to know")

        // Undo puts back only what it took, even after other edits.
        val removed = MyList.remove(s, setOf(card.id, tape.id))
        MyList.check(s, stamps.id, true)
        MyList.add(s, "Pens")
        removed.undo()
        assertEquals(listOf("Birthday card" to false, "Stamps" to true, "Tape" to false, "Pens" to false), MyList.items(s).map { it.name to it.checked })

        // Joining a server replaces the household on the phone and leaves this alone.
        SyncClient(s, HttpTransport(home.url, home.token), "phone-a", null).syncRecords()
        assertEquals(listOf("Sam"), s.household()!!.people.map { it.name })
        assertEquals(4, MyList.items(s).size)
        assertTrue("Stamps ✓" in MyList.asText(MyList.items(s)))
        assertFailsWith<IllegalArgumentException> { MyList.add(s, "  ") }
    }
}
