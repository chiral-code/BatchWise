package io.github.wellnoted.batchwise.screens

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.WorkManager
import io.github.wellnoted.batchwise.core.people.Person
import io.github.wellnoted.batchwise.core.shopping.ExtraItem
import io.github.wellnoted.batchwise.core.state.Change
import io.github.wellnoted.batchwise.data.HttpTransport
import io.github.wellnoted.batchwise.data.MyList
import io.github.wellnoted.batchwise.data.OtherHousehold
import io.github.wellnoted.batchwise.data.PairingLink
import io.github.wellnoted.batchwise.data.RangeList
import io.github.wellnoted.batchwise.data.SyncClient
import io.github.wellnoted.batchwise.server.BatchWiseService
import io.github.wellnoted.batchwise.server.Config
import io.github.wellnoted.batchwise.server.auth.Principal
import io.github.wellnoted.batchwise.server.store.FileStore
import io.github.wellnoted.batchwise.server.web.PageFetcher
import io.github.wellnoted.batchwise.server.web.batchWiseModule
import io.github.wellnoted.batchwise.ui.Dates
import io.github.wellnoted.batchwise.ui.JoinServerDialog
import io.github.wellnoted.batchwise.ui.Joined
import io.github.wellnoted.batchwise.ui.theme.BatchWiseTheme
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import kotlinx.coroutines.runBlocking
import org.junit.Test
import java.net.ServerSocket
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The Shopping tab's lists: the household's, another household's, and the person's own. */
class ShoppingListsTest : ScreenTest() {
    private var stop: () -> Unit = {}

    @AfterTest
    fun stopServer() = stop()

    private lateinit var service: BatchWiseService
    private lateinit var url: String
    private val token = "bw_mom_device_token"

    private fun joinMom(): OtherHousehold = c.others.join(momsCode(), "Phone").also { assertEquals(null, c.others.sync(it)!!.error) }

    private fun momsCode(): PairingLink {
        val app = ApplicationProvider.getApplicationContext<Context>()
        if (!WorkManager.isInitialized()) WorkManager.initialize(app, Configuration.Builder().build())
        val dir = Files.createTempDirectory("bw-mom")
        val port = ServerSocket(0).use { it.localPort }
        service = BatchWiseService(FileStore(dir), null)
        runBlocking {
            service.submit(Principal.admin("setup", "setup"), "seed", listOf(
                Change.UpsertPerson(Person("mom", "Mom", kcalOverride = 1900.0)),
                Change.UpsertExtraItem(ExtraItem("m1", "Cat litter")), Change.UpsertExtraItem(ExtraItem("m2", "Bird seed")),
            ))
        }
        val engine = embeddedServer(CIO, host = "127.0.0.1", port = port) {
            batchWiseModule(service, Config(dir, "127.0.0.1", port, listOf("127.0.0.1"), token, false, dir.resolve("foods.sqlite"), null, "Mom's house"), PageFetcher(false))
        }.start(wait = false)
        stop = { engine.stop(50, 200) }
        url = "http://127.0.0.1:$port"
        return code()
    }

    private fun code(): PairingLink {
        val code = SyncClient(c.store, HttpTransport(url, token), "asker", null).createPairing(5).code
        return PairingLink(url, code, "Mom's house")
    }

    private fun type(text: String) {
        val field = rule.onAllNodes(hasSetTextAction()).onFirst()
        field.performTextInput(text); settle(); field.performImeAction(); settle()
    }

    private fun says(text: String) = words().any { text in it }

    @Test
    fun aPersonKeepsAListOfTheirOwn() {
        household()
        start()
        tab("Shopping")
        look("1-household")
        tap("My list")
        look("2-mine-empty")
        assertTrue(says("Only you see this list"))
        type("Birthday card"); type("Stamps"); type("Tape")
        tap("Stamps")
        look("3-mine")
        assertEquals(listOf("Birthday card" to false, "Stamps" to true, "Tape" to false), MyList.items(c.store).map { it.name to it.checked })
        assertEquals(emptyList(), c.store.extras(), "nothing of it is the household's")

        tap("Remove checked")
        assertFalse(says("Stamps"))
        tap("Undo")
        assertTrue(says("Stamps"))

        // The tab comes back to the list used last.
        tab("Kitchen"); tab("Shopping")
        assertTrue(says("Birthday card"))
        tap("Household")
        assertFalse(says("Birthday card"))
    }

    @Test
    fun anotherHouseholdsListIsThereToSwitchTo() {
        household()
        val mom = joinMom()
        start()
        tab("Shopping")
        assertFalse(says("Cat litter"))
        tap("Mom's house")
        look("4-other-need")
        assertTrue(says("Added items · 2"), "its hand-added items: ${words()}")
        c.store.commit("Ours", listOf(Change.UpsertExtraItem(ExtraItem("h1", "Candles"))))
        settle()
        tap("View all ingredients")
        assertTrue(says("Shopping list for Mom's house"))
        look("5-other-list")
        assertTrue(says("Bird seed"))
        assertFalse(says("Candles") || says("Add prices"), "our list isn't mixed in")
        tap("Cat litter")
        c.others.sync(mom)
        assertEquals(emptyList(), c.store.extras().filter { it.name == "Cat litter" })
        assertEquals(listOf("Bird seed"), service.snapshot.data.extras.map { it.name }, "bought once, and gone for them too")
        assertEquals(listOf("Candles"), c.store.extras().map { it.name })
    }

    /** Its other choice has a field for the list's name, and a field in a dialog never settles here. SharedListsTest joins for the list. */
    @Test
    fun aHouseholdKeptForItsListCanBecomeThePhonesOwn() {
        household()
        joinMom()
        val link = code()
        var done by mutableStateOf<Joined?>(null)
        rule.setContent { BatchWiseTheme { if (done == null) JoinServerDialog(link) { done = it } } }
        settle()
        assertTrue(says("Join Mom's house?") && says("Add its shopping list here"))
        assertTrue(says("This phone will sync its plans"), "a phone with no server is offered to join: ${words()}")
        click(hasText("Join") and hasClickAction())
        rule.waitUntil(LOAD_MS) { Thread.sleep(20); done != null }
        assertEquals(Joined.HOUSEHOLD, done)
        assertEquals(url, c.store.meta(SyncClient.META_URL))
        assertEquals(emptyList(), c.others.all.value, "not there twice")
    }

    @Test
    fun whatSomeoneElseChecksOffShowsWithoutAskingForIt() {
        household()
        start()
        tab("Shopping")
        tap("View all ingredients")
        val monday = Dates.monday(today)
        val key = RangeList.listKey(monday.toString(), monday.plusDays(6).toString())
        val first = RangeList.build(c.store, c.catalog, monday.toString(), monday.plusDays(6).toString()).list.items.first { !it.pantryCheck && it.storeId != "home" }
        assertFalse(says("1 bought"))
        // As it arrives from another phone: a change made in the store, not on this screen.
        c.store.setChecked(key, first.key, true)
        settle()
        assertTrue(says("1 bought"), "${words()}")
        look("6-checked-elsewhere")
    }
}
