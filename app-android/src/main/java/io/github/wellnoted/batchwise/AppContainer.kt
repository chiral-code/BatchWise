package io.github.wellnoted.batchwise

import android.app.Application
import android.content.Context
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.driver.bundled.SQLITE_OPEN_READONLY
import androidx.sqlite.db.SupportSQLiteDatabase
import app.cash.sqldelight.driver.android.AndroidSqliteDriver
import io.github.wellnoted.batchwise.data.AppCatalog
import io.github.wellnoted.batchwise.data.AppSchema
import io.github.wellnoted.batchwise.data.Matching
import io.github.wellnoted.batchwise.data.Store
import io.github.wellnoted.batchwise.data.SyncClient
import io.github.wellnoted.batchwise.data.SyncToken
import io.github.wellnoted.batchwise.data.SyncWorker
import io.github.wellnoted.batchwise.data.UsdaDatabase
import java.io.File

/** The app's singletons, built once per process. */
class AppContainer(context: Context) {
    private val app = context.applicationContext

    val store = openStore("batchwise.db")

    private fun openStore(file: String) = Store(
        AndroidSqliteDriver(
            AppSchema, app, file,
            callback = object : AndroidSqliteDriver.Callback(AppSchema) {
                // Screens read while a sync writes. With write-ahead logging they read the last
                // commit instead of waiting, which matters most for a first sync's long snapshot write.
                override fun onConfigure(db: SupportSQLiteDatabase) {
                    super.onConfigure(db)
                    db.enableWriteAheadLogging()
                }
            },
        ),
    )

    val usda: UsdaDatabase? = runCatching { openFoods(app) }.getOrNull()

    val catalog = AppCatalog(store, usda)

    val matching = Matching(store, catalog)

    val imagesDir = File(app.filesDir, "images")

    /** Work that should finish even if the screen that started it closes (approving, then syncing). */
    val background = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO)

    /** Saving and restoring backups. */
    val backups = io.github.wellnoted.batchwise.data.BackupDesk(
        io.github.wellnoted.batchwise.data.PhoneBackups(store, imagesDir, File(app.cacheDir, "backups"), matching), background,
        restored = { if (syncConfigured()) SyncWorker.now(app) },
    )

    /** Theme, colours and accessibility options on this phone, read by the app's theme. */
    val display = io.github.wellnoted.batchwise.data.DisplayPrefs(store, background)

    /** The in-app assistant's conversation, kept while the app runs. */
    val agent by lazy { io.github.wellnoted.batchwise.agent.AgentSession(store, catalog, matching, imagesDir = imagesDir) }

    /** Other households this phone belongs to, for their shopping lists. */
    val others by lazy {
        io.github.wellnoted.batchwise.data.OtherHouseholds(store, usda, { openStore("household-$it.db") }, { app.deleteDatabase("household-$it.db") })
            .apply { onCommit = { SyncWorker.soon(app) } }
    }

    init {
        SyncClient.defaultImagesDir = imagesDir
        // Every logged edit goes to the server shortly after, when sync is set up.
        store.onCommit = { if (syncConfigured()) SyncWorker.soon(app) }
    }

    fun syncConfigured() = !store.meta(SyncClient.META_URL).isNullOrBlank() && SyncToken.isSet(store)

    /** Whether there's any server to sync with: this phone's household's, or another's whose list it shows. */
    private fun anyServer() = syncConfigured() || others.all.value.isNotEmpty()

    /** Called each time the app comes into view. */
    fun onOpened() {
        Thread { runCatching { if (anyServer()) SyncWorker.opened(app) } }.start()
    }

    /** Called once per process start. */
    fun onStart() {
        // Server tokens saved in plain text by an earlier build are encrypted.
        for (s in listOf(store) + others.all.value.map { it.store }) {
            runCatching { SyncToken.migrate(s) }.onFailure { android.util.Log.w("BatchWise", "A server token isn't encrypted yet", it) }
        }
        // Store names typed on this phone in earlier builds become synced stores.
        Thread {
            runCatching { io.github.wellnoted.batchwise.data.Stores.migrateLocalNames(store) }
            // Dislikes kept on this phone in earlier builds become household data.
            runCatching { io.github.wellnoted.batchwise.data.PlanGenerator.migrateLocalDislikes(store) }
            // Avatars picked on this phone in earlier builds go on their people. With sync set up,
            // that waits for a sync, so each person is saved from the household as it is now.
            if (!syncConfigured()) runCatching { store.migrateLocalAvatars() }
        }.start()
        io.github.wellnoted.batchwise.data.ThawWorker.schedule(app)
        runCatching { io.github.wellnoted.batchwise.data.Updates.forgetInstalled(store, io.github.wellnoted.batchwise.update.Updater.installedVersion(app)) }
        io.github.wellnoted.batchwise.update.UpdateWorker.schedule(app)
        if (anyServer()) {
            SyncWorker.schedulePeriodic(app)
            SyncWorker.soon(app, 0)
        }
    }

    companion object {
        private const val FOODS_ASSET = "foods.sqlite"

        /**
         * Copies the bundled USDA database out of the APK on first run, or when
         * a new app version ships a different one, and opens it read-only.
         */
        fun openFoods(context: Context): UsdaDatabase {
            val dest = context.getDatabasePath(FOODS_ASSET)
            val assetLength = context.assets.openFd(FOODS_ASSET).use { it.length }
            if (!dest.exists() || dest.length() != assetLength) {
                dest.parentFile?.mkdirs()
                val tmp = File(dest.parentFile, "$FOODS_ASSET.tmp")
                context.assets.open(FOODS_ASSET).use { input -> tmp.outputStream().use { input.copyTo(it) } }
                if (!tmp.renameTo(dest)) {
                    dest.delete()
                    check(tmp.renameTo(dest)) { "couldn't install $FOODS_ASSET" }
                }
            }
            return UsdaDatabase(BundledSQLiteDriver().open(dest.path, SQLITE_OPEN_READONLY))
        }
    }
}

class BatchWiseApplication : Application() {
    val container by lazy { AppContainer(this) }

    override fun onCreate() {
        super.onCreate()
        CrashLog.install(this)
        Thread { runCatching { container.onStart() } }.start()
    }
}

val Context.container: AppContainer get() = (applicationContext as BatchWiseApplication).container
