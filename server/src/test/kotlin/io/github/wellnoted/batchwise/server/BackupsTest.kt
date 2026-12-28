package io.github.wellnoted.batchwise.server

import io.github.wellnoted.batchwise.core.backup.BackupEntry
import io.github.wellnoted.batchwise.core.backup.BackupInfo
import io.github.wellnoted.batchwise.core.backup.BackupOffer
import io.github.wellnoted.batchwise.core.backup.BackupZip
import io.github.wellnoted.batchwise.core.backup.RestoreDone
import io.github.wellnoted.batchwise.core.household.Attendee
import io.github.wellnoted.batchwise.core.household.MealSource
import io.github.wellnoted.batchwise.core.household.PlanEntry
import io.github.wellnoted.batchwise.core.people.Person
import io.github.wellnoted.batchwise.core.recipe.Recipe
import io.github.wellnoted.batchwise.core.recipe.RecipeIngredient
import io.github.wellnoted.batchwise.core.state.Change
import io.github.wellnoted.batchwise.core.state.Snapshot
import io.github.wellnoted.batchwise.core.units.MeasureUnit
import io.github.wellnoted.batchwise.server.auth.Principal
import io.github.wellnoted.batchwise.server.auth.TokenRecord
import io.github.wellnoted.batchwise.server.auth.Tokens
import io.github.wellnoted.batchwise.server.store.FileStore
import io.github.wellnoted.batchwise.server.store.ImageStore
import io.github.wellnoted.batchwise.server.web.PageFetcher
import io.github.wellnoted.batchwise.server.web.batchWiseModule
import io.ktor.client.HttpClient
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BackupsTest {
    private val device = Tokens.generate()
    private val agent = Tokens.generate()
    private val me = Principal.admin("phone", "phone")
    private val json = Json { ignoreUnknownKeys = true; classDiscriminator = "kind" }

    private class Moving(var at: Instant) : Clock() {
        override fun instant() = at
        override fun getZone(): ZoneId = ZoneOffset.UTC
        override fun withZone(zone: ZoneId) = this
    }

    private fun recipe(id: String, title: String = id) = Recipe(id, title, 4.0, listOf(RecipeIngredient("Lentils", quantity = 400.0, unit = MeasureUnit.G)))

    /** Bytes that pass for a JPEG by their signature, which is all the server looks at. */
    private fun photo(n: Int) = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), n.toByte()) + ByteArray(500) { (it * n).toByte() }

    private inner class Home(val dir: Path = Files.createTempDirectory("bw-backups"), backupDir: Path? = null, val clock: Moving = Moving(Instant.parse("2026-10-05T09:00:00Z"))) {
        val store = FileStore(dir)
        val service = BatchWiseService(store, clock = clock)
        val images = ImageStore(dir.resolve("images"), 1_000_000)
        val backupsDir: Path = backupDir ?: dir.resolve("backups")
        val backups = ServerBackups(service, images, backupsDir, ownDisk = backupDir != null, clock = clock)

        fun change(vararg c: Change) = runBlocking { service.submit(me, "edit", c.toList()) }
        fun addPhoto(recipe: String, n: Int): String {
            val sha = ImageStore.sha256(photo(n))
            images.put(sha, null, photo(n))
            change(Change.SetRecipeImage(recipe, sha))
            return sha
        }
        fun fill(): String {
            change(
                Change.UpsertPerson(Person("sam", "Sam", kcalOverride = 2200.0)), Change.UpsertRecipe(recipe("soup")), Change.UpsertRecipe(recipe("stew")),
                Change.UpsertPlanEntry(PlanEntry("e1", "2026-10-06", "dinner", MealSource.FromRecipe("soup"), listOf(Attendee("sam")))),
            )
            return addPhoto("soup", 1)
        }
        fun days(n: Long) { clock.at = clock.at.plus(Duration.ofDays(n)) }
        fun daily() = runBlocking { backups.daily() }
        fun restore(id: String) = runBlocking { backups.restore(me, id) }
        val recipes get() = service.snapshot.library.recipes.map { it.id }
    }

    private fun content(s: Snapshot) = s.library.copy(generator = null) to s.data

    private fun app(home: Home, block: suspend HttpClient.() -> Unit) {
        runBlocking {
            home.store.updateTokens {
                listOf(
                    TokenRecord("phone", "phone", Tokens.hash(device), Tokens.parseScopes(listOf("all=direct")), admin = true, createdAt = "t"),
                    TokenRecord("agent", "helper", Tokens.hash(agent), Tokens.parseScopes(listOf("all=direct")), createdAt = "t"),
                )
            }
        }
        testApplication {
            application { batchWiseModule(home.service, Config.fromEnv(mapOf("BATCHWISE_DATA_DIR" to home.dir.toString())), PageFetcher(), assistant = null, backups = home.backups) }
            client.block()
        }
    }

    private suspend inline fun <reified T> HttpResponse.read(): T = json.decodeFromString(kotlinx.serialization.serializer<T>(), bodyAsText())

    @Test
    fun aDownloadedBackupPutsTheWholeHouseholdOnANewServer() {
        val old = Home()
        val sha = old.fill()
        var file = ByteArray(0)
        app(old) {
            val r = get("/api/backup") { bearerAuth(device) }
            assertEquals(HttpStatusCode.OK, r.status)
            assertTrue("batchwise-backup-2026-10-05.zip" in r.headers[HttpHeaders.ContentDisposition]!!)
            file = r.bodyAsBytes()
        }
        val new = Home()
        app(new) {
            val offer = post("/api/backups") { bearerAuth(device); setBody(file) }.read<BackupOffer>()
            assertEquals("server", offer.info.source)
            assertEquals(1, offer.info.photosInFile)
            assertEquals(2, offer.preview.rows.first { it.name == "Recipes" }.added)
            assertEquals(0, offer.preview.missingPhotos)
            assertEquals(emptyList(), new.recipes, "looking changes nothing")
            val done = post("/api/backups/${offer.id}/restore") { bearerAuth(device) }.read<RestoreDone>()
            assertEquals(content(old.service.snapshot), content(new.service.snapshot))
            assertContentEquals(photo(1), Files.readAllBytes(new.images.path(sha)!!))
            assertEquals(1, done.photosAdded)
            assertEquals(0, done.photosMissing)
            assertEquals(HttpStatusCode.NotFound, post("/api/backups/${offer.id}/restore") { bearerAuth(device) }.status, "the file sent is gone once it's restored")
            assertTrue(new.store.readAudit(1).single().summary.startsWith("Restore the backup from Oct 5, 2026"))
            assertEquals(HttpStatusCode.OK, post("/api/audit/${done.auditId}/undo") { bearerAuth(device) }.status)
            assertEquals(emptyList(), new.recipes)
        }
    }

    @Test
    fun onlyTheHouseholdsOwnDevicesCanTouchBackups() {
        val home = Home().apply { fill(); daily() }
        val id = home.backups.list().single().id
        app(home) {
            for (path in listOf("/api/backup", "/api/backups", "/api/backups/$id", "/api/backups/$id/preview")) {
                assertEquals(HttpStatusCode.Forbidden, get(path) { bearerAuth(agent) }.status, path)
                assertEquals(HttpStatusCode.Unauthorized, get(path).status, path)
                assertEquals(HttpStatusCode.OK, get(path) { bearerAuth(device) }.status, path)
            }
            assertEquals(HttpStatusCode.Forbidden, post("/api/backups") { bearerAuth(agent); setBody(byteArrayOf(1)) }.status)
            assertEquals(HttpStatusCode.Forbidden, post("/api/backups/$id/restore") { bearerAuth(agent) }.status)
        }
    }

    @Test
    fun aFileThatIsntABackupIsRefusedAndNotKept() {
        val home = Home().apply { fill() }
        app(home) {
            val r = post("/api/backups") { bearerAuth(device); setBody("milk, eggs".toByteArray()) }
            assertEquals(HttpStatusCode.BadRequest, r.status)
            assertTrue("This isn't a BatchWise backup file." in r.bodyAsText())
            for (id in listOf("..%2Ftokens.json", "tokens.json", "upload-x", "batchwise-2026-10-05-090000-daily.zip")) {
                assertEquals(HttpStatusCode.NotFound, get("/api/backups/$id") { bearerAuth(device) }.status, id)
            }
        }
        assertEquals(0, Files.list(home.backupsDir.resolve("uploads")).use { it.count() })
    }

    @Test
    fun aDailyBackupIsMadeOnceADayAndOnlyWhenSomethingChanged() {
        val home = Home()
        assertNull(home.daily(), "an empty household isn't worth a copy")
        home.fill()
        assertNotNull(home.daily())
        home.change(Change.DeleteRecipe("stew"))
        assertNull(home.daily(), "one a day")
        home.days(1)
        assertNotNull(home.daily())
        home.days(1)
        assertNull(home.daily(), "nothing has changed since")
        assertEquals(listOf(1, 2), home.backups.list().map { it.info.recipes }, "newest first")
    }

    @Test
    fun restoringADailyBackupBringsBackWhatWasDeletedAndKeepsWhatWasThere() {
        val home = Home()
        val sha = home.fill()
        val first = home.daily()!!
        val then = content(home.service.snapshot)
        home.days(1)
        home.change(Change.DeleteRecipe("soup"), Change.SetRecipeImage("soup", null), Change.DeletePlanEntry("e1"), Change.UpsertRecipe(recipe("cake")))
        val done = home.restore(first.id)
        assertEquals(then, content(home.service.snapshot))
        assertEquals(sha, home.service.snapshot.data.recipeImages["soup"])
        assertEquals(0, done.photosMissing)
        // What the restore replaced is a backup too.
        val before = home.backups.list().first()
        assertEquals(BackupInfo.BEFORE_RESTORE, before.info.reason)
        home.days(1)
        home.restore(before.id)
        assertEquals(listOf("stew", "cake"), home.recipes)
        // Restoring what's already here changes nothing and makes nothing.
        val made = home.backups.list().size
        assertEquals(RestoreDone(), home.restore(before.id))
        assertEquals(made, home.backups.list().size)
    }

    @Test
    fun aKeptBackupDownloadsWithItsPhotos() {
        val home = Home()
        val sha = home.fill()
        val id = home.daily()!!.id
        home.change(Change.SetRecipeImage("soup", null))
        val file = Files.createTempFile("bw", ".zip")
        runBlocking { home.backups.writeStored(id, Files.newOutputStream(file)) }
        BackupZip.open(file.toFile()).use {
            assertEquals(1, it.info.photosInFile)
            assertContentEquals(photo(1), it.photo(sha, 1_000_000))
        }
    }

    @Test
    fun aBackupFolderOnAnotherDiskIsEnoughByItself() {
        val disk = Files.createTempDirectory("bw-disk")
        val home = Home(backupDir = disk)
        val sha = home.fill()
        val id = home.daily()!!.id
        val then = content(home.service.snapshot)
        // The server's own disk is gone; a new one is pointed at the folder.
        val new = Home(backupDir = disk)
        assertEquals(listOf(id), new.backups.list().map { it.id })
        assertEquals(0, runBlocking { new.backups.offer(id) }.preview.missingPhotos)
        val done = new.restore(id)
        assertEquals(then, content(new.service.snapshot))
        assertEquals(1, done.photosAdded)
        assertContentEquals(photo(1), Files.readAllBytes(new.images.path(sha)!!))
    }

    @Test
    fun aBackupWithoutItsPhotosRestoresTheRestAndSaysSo() {
        val old = Home().apply { fill() }
        val file = Files.createTempFile("bw", ".zip")
        val s = old.service.snapshot
        BackupZip.write(Files.newOutputStream(file), s, BackupInfo.of(s, "2026-10-05T09:00:00Z", "phone")) { null }
        val new = Home()
        val offer = runBlocking { new.backups.receive(null) { Files.copy(file, it) } }
        assertEquals(1, offer.preview.missingPhotos)
        assertEquals(1, new.restore(offer.id).photosMissing)
        assertEquals(listOf("soup", "stew"), new.recipes)
        assertEquals(emptyMap(), new.service.snapshot.data.recipeImages)
    }

    @Test
    fun aWeekOfDaysAndTwoMonthsOfWeeksAreKept() {
        val zone = ZoneOffset.UTC
        val start = Instant.parse("2026-10-04T09:00:00Z") // a Sunday
        fun entry(daysAgo: Long, reason: String) = BackupEntry("$reason-$daysAgo", BackupInfo(createdAt = start.minus(Duration.ofDays(daysAgo)).toString(), source = "server", reason = reason), 1)
        val all = (0L..200L).map { entry(it, BackupInfo.DAILY) } + (0L..9L).map { entry(it, BackupInfo.BEFORE_RESTORE) }
        val kept = ServerBackups.keep(all.shuffled(java.util.Random(3)), zone).map { it.id }.toSet()
        assertEquals((0L..6L).map { "daily-$it" }.toSet() + (1L..7L).map { "daily-${it * 7}" } + (0L..4L).map { "before-restore-$it" }, kept)
        // Copies are made only on days with changes, so an old one stays until newer ones take its place.
        assertEquals(1, ServerBackups.keep(listOf(entry(300, BackupInfo.DAILY)), zone).size)
    }

    @Test
    fun oldCopiesGoAsNewOnesAreMade() {
        val home = Home().apply { fill() }
        repeat(20) { home.change(Change.UpsertRecipe(recipe("r$it"))); assertNotNull(home.daily()); home.days(1) }
        assertTrue(home.backups.list().size in 8..9, "${home.backups.list().size}")
        assertFailsWith<NotFoundException> { home.restore("batchwise-2026-10-05-090000-daily.zip") }
    }
}
