package io.github.wellnoted.batchwise.data

import io.github.wellnoted.batchwise.core.backup.BackupZip
import io.github.wellnoted.batchwise.core.household.Attendee
import io.github.wellnoted.batchwise.core.household.InventoryItem
import io.github.wellnoted.batchwise.core.household.MealSource
import io.github.wellnoted.batchwise.core.household.PlanEntry
import io.github.wellnoted.batchwise.core.household.StorageArea
import io.github.wellnoted.batchwise.core.household.StorageLocation
import io.github.wellnoted.batchwise.core.people.Person
import io.github.wellnoted.batchwise.core.recipe.Recipe
import io.github.wellnoted.batchwise.core.recipe.RecipeIngredient
import io.github.wellnoted.batchwise.core.recipe.Step
import io.github.wellnoted.batchwise.core.recipe.SubstitutionFeedback
import io.github.wellnoted.batchwise.core.recipe.SubstitutionRating
import io.github.wellnoted.batchwise.core.state.Change
import io.github.wellnoted.batchwise.core.state.Snapshot
import io.github.wellnoted.batchwise.core.units.MeasureUnit
import io.github.wellnoted.batchwise.core.units.Quantity
import io.github.wellnoted.batchwise.server.BatchWiseService
import io.github.wellnoted.batchwise.server.Config
import io.github.wellnoted.batchwise.server.auth.Principal
import io.github.wellnoted.batchwise.server.store.FileStore
import io.github.wellnoted.batchwise.server.web.PageFetcher
import io.github.wellnoted.batchwise.server.web.batchWiseModule
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.response.respondText
import io.ktor.server.routing.routing
import io.ktor.server.routing.get
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.ServerSocket
import java.nio.file.Files
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PhoneBackupsTest {
    private val token = "bw_test_device_token"
    private val running = mutableListOf<() -> Unit>()

    @AfterTest
    fun stop() = running.forEach { it() }

    private fun photo(n: Int) = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), n.toByte()) + ByteArray(300) { (it * n).toByte() }
    private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    private inner class Server {
        val service = BatchWiseService(FileStore(Files.createTempDirectory("bw-phone-backup")), null)
        val port = ServerSocket(0).use { it.localPort }
        private val dir = Files.createTempDirectory("bw-images")
        init {
            val config = Config(dir, "127.0.0.1", port, listOf("localhost", "127.0.0.1"), token, false, dir.resolve("foods.sqlite"), null, "Test")
            val e = embeddedServer(CIO, host = "127.0.0.1", port = port) { batchWiseModule(service, config, PageFetcher(false)) }.start(wait = false)
            running += { e.stop(50, 500) }
        }
        fun rate() = runBlocking {
            service.submit(Principal.admin("a", "a"), "Rate a swap", listOf(Change.AddSubstitutionFeedback(SubstitutionFeedback("butter-oil", SubstitutionRating.entries.first(), by = "sam"))))
        }
    }

    private inner class Phone(server: Server? = null, port: Int? = server?.port) {
        val dir: File = Files.createTempDirectory("bw-phone").toFile()
        val images = File(dir, "images").apply { mkdirs() }
        val store = memoryStoreAt("2026-10-19T12:00:00Z")
        val client = port?.let { SyncClient(store, HttpTransport("http://127.0.0.1:$it", token), "phone-$it-${dir.name}", images) }
        val backups = PhoneBackups(store, images, File(dir, "work"), server = { client })

        fun own(recipe: String, n: Int): File = File(images, "mine-$recipe-$n.jpg").also { it.writeBytes(photo(n)); store.setImagePath(recipe, it.path) }
        fun save(photos: Boolean = true) = ByteArrayOutputStream().also { backups.save(it, photos) }.toByteArray()
        fun offer(file: ByteArray) = backups.offer(ByteArrayInputStream(file))
        fun state() = tidy(store.wholeSnapshot()) to store.favorites()
        fun shown(recipe: String) = store.imagePath(recipe)?.let { File(it).readBytes().toList() }
    }

    /** Tables have no order, so lists are compared sorted. */
    private fun tidy(s: Snapshot) = Snapshot(
        s.library.copy(recipes = s.library.recipes.sortedBy { it.id }, foods = s.library.foods.sortedBy { it.id }, generator = null),
        s.data.copy(plan = s.data.plan.sortedBy { it.id }, inventory = s.data.inventory.sortedBy { it.id }, recipeImages = emptyMap(), eaten = s.data.eaten.sortedBy { it.key }),
    )

    private fun recipe(id: String, title: String = id) = Recipe(id, title, 2.0, listOf(RecipeIngredient("Beans", quantity = 400.0, unit = MeasureUnit.G)))

    private fun Phone.fill() {
        store.commit("People", listOf(Change.UpsertPerson(Person("sam", "Sam", kcalOverride = 2200.0)), Change.UpsertPerson(Person("alex", "Alex", kcalOverride = 1400.0, child = true))))
        store.commit("Kitchen", listOf(
            Change.UpsertStorageArea(StorageArea("garage", "Garage freezer", StorageLocation.FREEZER)),
            Change.UpsertInventoryItem(InventoryItem("beans", "Beans", quantity = Quantity(10.0, MeasureUnit.PIECE), location = StorageLocation.FREEZER, areaId = "garage")),
        ))
        store.commit("Recipes", listOf(Change.UpsertRecipe(recipe("soup")), Change.UpsertRecipe(recipe("soup-2")), Change.UpsertRecipe(recipe("stew"))))
        store.commit("Meal", listOf(Change.UpsertPlanEntry(PlanEntry("e1", "2026-10-20", "dinner", MealSource.FromRecipe("soup"), listOf(Attendee("sam"))))))
        store.commit("Eaten", listOf(Change.SetEaten("e1", "sam", "2026-10-20"), Change.SetWater("sam", "2026-10-20", listOf(250.0, 300.0))))
        store.setFavorite("stew", true)
        store.setVariants(mapOf("soup-2" to "soup"))
        own("soup", 1)
        // A picture of an item, kept the way downloaded ones are.
        File(images, "server-${sha(photo(2))}.jpg").writeBytes(photo(2))
        store.commit("Picture", listOf(Change.SetInventoryImage("beans", null, sha(photo(2)))))
    }

    @Test
    fun aNewPhoneGetsEverythingBackFromAFileAndCanUndoIt() {
        val old = Phone().apply { fill() }
        val file = old.save()
        assertEquals(2, old.backups.lastSaved()!!.photosInFile)

        val new = Phone()
        val offer = new.offer(file)
        assertEquals("phone", offer.info.source)
        assertEquals(3, offer.preview.rows.first { it.name == "Recipes" }.added)
        assertTrue(new.store.isEmpty(), "looking changes nothing")
        val r = new.backups.restore(offer)
        assertTrue(r.changed)
        assertEquals(0, r.photosMissing)
        assertEquals(old.state(), new.state())
        assertEquals(photo(1).toList(), new.shown("soup"))
        assertContentEquals(photo(2), PhotoSync.inventoryFile(new.images, sha(photo(2)))!!.readBytes())
        assertEquals("soup", new.store.summaries().first { it.id == "soup-2" }.variantOf)
        assertFalse(new.backups.restore(new.offer(file)).changed, "restoring it again changes nothing")

        new.backups.undo()
        assertEquals(Phone().state().first.library.recipes, new.state().first.library.recipes)
        assertEquals(0, new.store.household()!!.people.size)
        assertEquals(emptySet(), new.store.favorites())
        assertNull(new.backups.lastRestore())
        assertEquals(0, new.images.listFiles { f -> f.name.startsWith("restored-") }!!.size)
    }

    @Test
    fun aPersonsOwnListAndTheCheckOffsComeBackAndAnOlderBackupLeavesTheListAlone() {
        val p = Phone().apply { fill() }
        val week = RangeList.listKey("2026-10-19", "2026-10-25")
        MyList.add(p.store, "Stamps")
        p.store.setChecked(week, "beans", true)
        val file = p.save()

        MyList.add(p.store, "Tape")
        p.store.setChecked(week, "beans", false)
        assertTrue(p.backups.restore(p.offer(file)).changed)
        assertEquals(listOf("Stamps"), MyList.items(p.store).map { it.name })
        assertEquals(setOf("beans"), p.store.checkedItems(week))
        p.backups.undo()
        assertEquals(listOf("Stamps", "Tape"), MyList.items(p.store).map { it.name })
        assertEquals(emptySet(), p.store.checkedItems(week))

        // A backup from before the phone had a list of its own says nothing about it.
        p.store.setChecked(week, "beans", true)
        val old = ByteArrayOutputStream().also { out ->
            ZipOutputStream(out).use { zip ->
                ZipInputStream(ByteArrayInputStream(file)).use { from ->
                    generateSequence { from.nextEntry }.forEach { e ->
                        val bytes = from.readBytes()
                        zip.putNextEntry(ZipEntry(e.name))
                        zip.write(if (e.name != "phone.json") bytes else JsonObject(Json.parseToJsonElement(bytes.decodeToString()).jsonObject.also { assertTrue("myList" in it) } - "myList").toString().toByteArray())
                    }
                }
            }
        }.toByteArray()
        assertFalse(p.backups.restore(p.offer(old)).changed)
        assertEquals(listOf("Stamps", "Tape"), MyList.items(p.store).map { it.name })
    }

    @Test
    fun restoringOverChangesPutsThemBackAndUndoBringsThemAgain() {
        val p = Phone().apply { fill() }
        val file = p.save()
        val then = p.state()
        p.store.commit("Change", listOf(
            Change.DeleteRecipe("soup"), Change.DeletePlanEntry("e1"), Change.UpsertRecipe(recipe("cake")), Change.UpsertRecipe(recipe("stew", "Better stew")),
            Change.UpsertInventoryItem(InventoryItem("beans", "Beans", quantity = Quantity(1.0, MeasureUnit.PIECE), location = StorageLocation.PANTRY)),
            Change.DeletePerson("alex"), Change.SetWater("sam", "2026-10-20", emptyList()),
        ))
        p.store.setFavorite("cake", true)
        p.own("cake", 4)
        p.own("stew", 5)
        val before = p.state()
        p.backups.restore(p.offer(file))
        assertEquals(then, p.state())
        assertEquals(photo(1).toList(), p.shown("soup"))
        assertNull(p.shown("stew"), "it had no photo then")
        p.backups.undo()
        assertEquals(before, p.state())
        assertEquals(photo(4).toList(), p.shown("cake"))
        assertEquals(photo(5).toList(), p.shown("stew"))
        assertNull(p.shown("soup"))
    }

    @Test
    fun aBackupWithoutPhotosLeavesThePhotosHereAlone() {
        val p = Phone().apply { fill() }
        val file = p.save(photos = false)
        p.store.commit("Change", listOf(Change.UpsertRecipe(recipe("stew", "Better stew"))))
        val offer = p.offer(file)
        assertEquals(0, offer.info.photosInFile)
        assertEquals(0, offer.preview.missingPhotos)
        p.backups.restore(offer)
        assertEquals(photo(1).toList(), p.shown("soup"))
        assertEquals(2, Phone().run { backups.restore(offer(file)) }.photosMissing)
    }

    @Test
    fun aLaterChangeStopsTheUndoWhole() {
        val p = Phone().apply { fill() }
        val file = p.save()
        p.store.commit("Change", listOf(Change.DeleteRecipe("soup"), Change.UpsertRecipe(recipe("stew", "Better stew"))))
        p.backups.restore(p.offer(file))
        p.store.commit("Edit", listOf(Change.UpsertRecipe(recipe("stew", "Best stew"))))
        val now = p.state()
        assertTrue("Later changes" in assertFailsWith<BackupProblem> { p.backups.undo() }.message!!)
        assertEquals(now, p.state())
        assertNotNull(p.backups.lastRestore())
    }

    @Test
    fun aLargeLibraryIsRestoredInPiecesThatFitInTheLogAndUndoneAsOne() {
        val steps = List(60) { Step("Stir the pot slowly and keep an eye on it, step $it, until it thickens and smells done. ".repeat(3)) }
        val old = Phone()
        old.store.commit("Many", (1..400).map { Change.UpsertRecipe(recipe("r$it").copy(steps = steps)) })
        val file = old.save()
        val p = Phone()
        p.store.commit("Other", listOf(Change.UpsertRecipe(recipe("mine"))))
        p.backups.restore(p.offer(file))
        assertEquals(400, p.store.recipeCount())
        val ids = p.backups.lastRestore()!!.localIds
        assertTrue(ids.size > 5, "${ids.size}")
        ids.forEach { id -> assertTrue(AppJson.encodeToString(kotlinx.serialization.builtins.ListSerializer(Change.serializer()), p.store.loggedChanges(id)).length < 1_000_000) }
        p.backups.undo()
        assertEquals(listOf("mine"), p.store.summaries().map { it.id })
    }

    @Test
    fun aFileThatIsntABackupIsRefusedInWords() {
        val p = Phone()
        assertEquals("This isn't a BatchWise backup file.", assertFailsWith<BackupProblem> { p.offer("milk".toByteArray()) }.message)
        assertTrue("damaged" in assertFailsWith<BackupProblem> { p.offer(Phone().apply { fill() }.save().let { it.copyOf(it.size / 2) }) }.message!!)
        assertEquals(0, File(p.dir, "work").listFiles()!!.size)
    }

    @Test
    fun withAServerTheRestoreHappensThereAndReachesEveryPhone() {
        val server = Server()
        val a = Phone(server).apply { fill(); client!!.sync() }
        val b = Phone(server).apply { client!!.sync() }
        assertEquals(a.state().first, b.state().first)
        val file = a.save()
        b.store.commit("Oops", listOf(Change.DeleteRecipe("soup"), Change.UpsertRecipe(recipe("cake"))))
        b.client!!.sync()
        // An edit this phone hasn't sent yet is replaced too, not sent over the restore.
        a.store.commit("Unsent", listOf(Change.UpsertRecipe(recipe("stew", "Better stew"))))
        a.store.setFavorite("stew", false)

        val offer = a.offer(file)
        assertTrue(offer.id.isNotEmpty())
        assertEquals(1, offer.preview.rows.first { it.name == "Recipes" }.added)
        assertTrue(a.backups.restore(offer).changed)
        // The restore leaves photos to the next sync, which the app starts as soon as it's done.
        a.client!!.sync()
        b.client.sync()
        for (p in listOf(a, b)) {
            assertEquals(listOf("soup", "soup-2", "stew"), p.store.summaries().map { it.id }.sorted())
            assertEquals("stew", p.store.recipe("stew")!!.title)
            assertEquals(photo(1).toList(), p.shown("soup"))
        }
        assertEquals(setOf("stew"), a.store.favorites())
        assertEquals(0, a.store.outboxSize())

        a.backups.undo()
        b.client.sync()
        for (p in listOf(a, b)) assertEquals(listOf("cake", "soup-2", "stew"), p.store.summaries().map { it.id }.sorted())
        assertEquals("Better stew", b.store.recipe("stew")!!.title)
        assertEquals(emptySet(), a.store.favorites())

        // What the server kept from before the restore can be restored from the phone too.
        val copy = a.backups.onServer().single()
        assertEquals("before-restore", copy.info.reason)
        assertTrue(a.backups.offerFromServer(copy.id).preview.nothing)
    }

    @Test
    fun aPhotoRestoredWithoutAServerGoesUpToOneLater() {
        val file = Phone().apply { fill() }.save()
        val server = Server()
        val p = Phone(server)
        val offline = PhoneBackups(p.store, p.images, File(p.dir, "work"), server = { null })
        offline.restore(offline.offer(ByteArrayInputStream(file)))
        p.client!!.sync()
        val other = Phone(server).apply { client!!.sync() }
        assertEquals(photo(1).toList(), other.shown("soup"))
        assertContentEquals(photo(2), PhotoSync.inventoryFile(other.images, sha(photo(2)))?.readBytes())
    }

    @Test
    fun aServerThatIsOffOrTooOldIsSaidInWords() {
        val file = Phone().apply { fill() }.save()
        val off = Phone(port = ServerSocket(0).use { it.localPort })
        assertTrue("Couldn't reach your server" in assertFailsWith<BackupProblem> { off.offer(file) }.message!!)
        assertTrue(off.store.isEmpty())
        val port = ServerSocket(0).use { it.localPort }
        val e = embeddedServer(CIO, host = "127.0.0.1", port = port) { routing { get("/x") { call.respondText("x") } } }.start(wait = false)
        running += { e.stop(50, 500) }
        assertTrue("Update it" in assertFailsWith<BackupProblem> { Phone(port = port).backups.onServer() }.message!!)
    }

    @Test
    fun aRatingOfASubstitutionDoesntStopSync() {
        val server = Server()
        val p = Phone(server).apply { fill(); client!!.sync() }
        server.rate()
        assertNull(p.client!!.sync().error)
        runBlocking { server.service.submit(Principal.admin("a", "a"), "Cake", listOf(Change.UpsertRecipe(recipe("cake")))) }
        p.client.sync()
        assertNotNull(p.store.recipe("cake"))
    }

    @Test
    fun theFileHoldsWhatThePhoneShows() {
        val p = Phone().apply { fill() }
        val f = File(p.dir, "b.zip").apply { writeBytes(p.save()) }
        BackupZip.open(f).use {
            assertEquals(setOf(sha(photo(1)), sha(photo(2))), it.photos)
            assertEquals(mapOf("soup" to sha(photo(1))), it.snapshot().data.recipeImages)
            assertEquals(listOf("stew"), it.phone()!!.favorites)
        }
    }
}
