package io.github.wellnoted.batchwise.screens

import android.net.Uri
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.runtime.CompositionLocalProvider
import androidx.core.app.ActivityOptionsCompat
import io.github.wellnoted.batchwise.core.state.Change
import io.github.wellnoted.batchwise.data.FirstRun
import io.github.wellnoted.batchwise.data.FirstRunStatus
import io.github.wellnoted.batchwise.ui.BatchWiseApp
import io.github.wellnoted.batchwise.ui.theme.BatchWiseTheme
import org.junit.Test
import java.io.File
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Saving a backup to a file and restoring it, the way a person does it. */
class BackupScreenTest : ScreenTest() {
    /** Where the phone's file picker saves to and opens from. */
    private var file = File(Files.createTempDirectory("bw-saved").toFile(), "backup.zip")

    private val picker = object : ActivityResultRegistryOwner {
        override val activityResultRegistry = object : ActivityResultRegistry() {
            override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?) {
                dispatchResult(requestCode, Uri.fromFile(file))
            }
        }
    }

    private fun open() {
        rule.setContent { CompositionLocalProvider(LocalActivityResultRegistryOwner provides picker) { BatchWiseTheme { BatchWiseApp() } } }
        settle()
    }


    private fun says(text: String) {
        rule.waitUntil(LOAD_MS) { Thread.sleep(50); words().any { text in it } }
        settle()
    }

    @Test
    fun aBackupIsSavedRestoredAndUndone() {
        household()
        val recipes = c.store.recipeCount()
        val meals = c.store.wholeSnapshot().data.plan.size
        c.store.setFavorite(c.store.summaries().first().id, true)
        open()
        tapIcon("Settings")
        tap("Back up and restore")
        look("backup-first")
        tap("Save a backup file")
        says("Backup saved: $recipes recipes, $meals planned meals")
        look("backup-saved")
        tap("OK")

        val gone = c.store.summaries().first().id
        c.store.commit("Oops", listOf(Change.DeleteRecipe(gone)) + c.store.wholeSnapshot().data.plan.take(3).map { Change.DeletePlanEntry(it.id) })
        settle()
        tap("Choose a backup file")
        says("Restore this backup?")
        assertTrue("3 come back" in words(), "${words()}")
        look("backup-offer")
        tab("Restore")
        says("Restored.")
        assertEquals(recipes, c.store.recipeCount())
        assertEquals(meals, c.store.wholeSnapshot().data.plan.size)
        look("backup-restored")
        tap("OK")
        tap("Undo")
        look("backup-undo")
        tap("Undo the restore")
        says("The restore was undone")
        assertEquals(recipes - 1, c.store.recipeCount())
        assertEquals(meals - 3, c.store.wholeSnapshot().data.plan.size)

        file = File(file.parentFile, "list.txt").apply { writeText("milk") }
        tap("Choose a backup file")
        says("This isn't a BatchWise backup file.")
    }

    @Test
    fun aNewPhoneIsSetUpFromABackup() {
        household()
        val recipes = c.store.recipeCount()
        file.outputStream().let { c.backups.backups.save(it, photos = true) }
        // The same phone, as if new.
        c.store.replaceWith(io.github.wellnoted.batchwise.core.state.Snapshot())
        c.store.setMeta(FirstRun.META, "")
        FirstRun.record(c.store, FirstRunStatus.STARTED)
        open()
        look("welcome")
        tap("Restore a backup")
        look("backup-in-setup")
        tap("Choose a backup file")
        says("Restore this backup?")
        tab("Restore")
        says("Start using BatchWise")
        tap("Start using BatchWise")
        settle()
        assertFalse(words().any { "Welcome to BatchWise" in it })
        assertTrue("Kitchen" in words(), "${words()}")
        assertEquals(recipes, c.store.recipeCount())
        assertFalse(FirstRun.decide(c.store))
    }
}
