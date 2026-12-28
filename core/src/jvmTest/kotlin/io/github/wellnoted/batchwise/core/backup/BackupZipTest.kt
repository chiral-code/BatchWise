package io.github.wellnoted.batchwise.core.backup

import io.github.wellnoted.batchwise.core.Fixtures
import io.github.wellnoted.batchwise.core.interchange.BatchWiseDocument
import io.github.wellnoted.batchwise.core.interchange.UnsupportedDocumentException
import io.github.wellnoted.batchwise.core.state.HouseholdData
import io.github.wellnoted.batchwise.core.state.Snapshot
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class BackupZipTest {
    private val a = "a".repeat(64)
    private val b = "b".repeat(64)
    private val household = Snapshot(BatchWiseDocument(recipes = listOf(Fixtures.bowl)), HouseholdData(recipeImages = mapOf("bowl" to a, "other" to b)))
    private fun temp() = File.createTempFile("backup", ".zip").also { it.deleteOnExit() }
    private fun info(s: Snapshot) = BackupInfo.of(s, "2026-10-01T08:00:00Z", "phone")

    @Test
    fun aBackupHoldsTheHouseholdItsPhotosAndWhatThePhoneKept() {
        val file = temp()
        val photo = ByteArray(100_000) { it.toByte() }
        BackupZip.write(file.outputStream(), household, info(household), PhoneData(listOf("bowl"))) { if (it == a) photo.inputStream() else null }
        BackupZip.open(file).use { f ->
            assertEquals(1, f.info.recipes)
            assertEquals(2, f.info.photos)
            assertEquals(household.library.recipes, f.snapshot().library.recipes)
            assertEquals(household.data, f.snapshot().data)
            assertEquals(listOf("bowl"), f.phone()!!.favorites)
            assertEquals(setOf(a), f.photos)
            assertContentEquals(photo, f.photo(a, 1_000_000))
            assertNull(f.photo(a, 99_999), "a photo over the limit isn't read")
            assertNull(f.photo(b, 1_000_000))
        }
    }

    @Test
    fun otherFilesAndDamagedOnesAreRefusedInPlainWords() {
        val notes = temp().apply { writeText("shopping: milk") }
        assertEquals(Backups.NOT_A_BACKUP, assertFailsWith<UnsupportedDocumentException> { BackupZip.open(notes) }.message)
        val zip = temp()
        ZipOutputStream(zip.outputStream()).use { it.putNextEntry(ZipEntry("photo.txt")); it.write(1); it.closeEntry() }
        assertEquals(Backups.NOT_A_BACKUP, assertFailsWith<UnsupportedDocumentException> { BackupZip.open(zip) }.message)
        val whole = temp()
        BackupZip.write(whole.outputStream(), household, info(household)) { null }
        val cut = temp().apply { writeBytes(whole.readBytes().copyOf(whole.length().toInt() / 2)) }
        assertEquals(BackupZip.DAMAGED, assertFailsWith<UnsupportedDocumentException> { BackupZip.open(cut) }.message)
        val noLibrary = temp()
        ZipOutputStream(noLibrary.outputStream()).use { it.putNextEntry(ZipEntry(Backups.INFO)); it.write(Backups.encode(info(household)).toByteArray()); it.closeEntry() }
        BackupZip.open(noLibrary).use { f -> assertEquals(BackupZip.DAMAGED, assertFailsWith<UnsupportedDocumentException> { f.snapshot() }.message) }
    }
}
