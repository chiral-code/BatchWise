package io.github.wellnoted.batchwise.data

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import io.github.wellnoted.batchwise.db.AppDatabase
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class UpdatesTest {
    private val apk = "a new version".toByteArray()
    private val sha = MessageDigest.getInstance("SHA-256").digest(apk).joinToString("") { "%02x".format(it) }

    private fun store() = Store(JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).also { AppDatabase.Schema.create(it) })

    private fun release(tag: String = "v0.4.0", digest: String = "\"digest\": \"sha256:$sha\",", notes: String = "") = """
        {"tag_name": "$tag", "body": "$notes", "assets": [
          {"name": "notes.txt", "browser_download_url": "https://example.com/notes.txt"},
          {"name": "BatchWise-0.4.0.apk", $digest "size": ${apk.size}, "browser_download_url": "https://example.com/BatchWise-0.4.0.apk"}
        ]}
    """

    private fun serve(text: String) = { _: String -> ByteArrayInputStream(text.toByteArray()) }

    @Test
    fun versionsCompareByNumber() {
        assertTrue(Updates.newer("0.10.0", "0.9.0"))
        assertTrue(Updates.newer("v0.3.1", "0.3"))
        assertFalse(Updates.newer("0.3.0", "0.3.0"))
        assertFalse(Updates.newer("0.3", "0.3.0"))
        assertFalse(Updates.newer("0.2.9", "0.3.0"))
        assertFalse(Updates.newer("0.4.0-beta", "0.3.0"))
    }

    @Test
    fun theChecksumComesFromTheFileOrTheNotes() {
        assertEquals(AppRelease("0.4.0", "https://example.com/BatchWise-0.4.0.apk", sha, apk.size.toLong()), Updates.parse(release()))
        assertEquals(sha, Updates.parse(release(digest = "", notes = "SHA-256: `${sha.uppercase()}`"))?.sha256)
        // Nothing to check the download against: not offered.
        assertNull(Updates.parse(release(digest = "")))
        assertNull(Updates.parse("""{"tag_name": "v9.0.0", "assets": []}"""))
    }

    @Test
    fun aNewerReleaseIsRememberedUntilItIsInstalled() {
        val s = store()
        assertNull(Updates.check(s, "0.4.0", serve(release())))
        assertEquals("0.4.0", Updates.check(s, "0.3.0", serve(release()))?.version)
        assertEquals("0.4.0", Updates.available(s)?.version)
        Updates.forgetInstalled(s, "0.3.0")
        assertEquals("0.4.0", Updates.available(s)?.version)
        Updates.forgetInstalled(s, "0.4.0")
        assertNull(Updates.available(s))
    }

    @Test
    fun updatesAreOnUnlessTurnedOff() {
        val s = store()
        assertTrue(Updates.automatic(s))
        Updates.setAutomatic(s, false)
        assertFalse(Updates.automatic(s))
    }

    @Test
    fun onlyADownloadThatMatchesItsChecksumIsKept() {
        val dir = Files.createTempDirectory("updates").toFile()
        val old = File(dir, "BatchWise-old.apk").apply { writeText("last time's") }
        val wanted = Updates.parse(release())!!
        assertFailsWith<IllegalStateException> { Updates.download(wanted, dir, serve("something else")) }
        assertEquals(emptyList(), dir.list()!!.toList())
        assertFalse(old.exists())

        val file = Updates.download(wanted, dir, serve("a new version"))
        assertEquals("a new version", file.readText())
        // Already here and whole: not fetched again.
        assertEquals(file, Updates.download(wanted, dir) { error("downloaded twice") })
        dir.deleteRecursively()
    }
}
