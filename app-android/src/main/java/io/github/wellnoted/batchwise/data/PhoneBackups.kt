package io.github.wellnoted.batchwise.data

import io.github.wellnoted.batchwise.core.backup.BackupEntry
import io.github.wellnoted.batchwise.core.backup.BackupInfo
import io.github.wellnoted.batchwise.core.backup.BackupOffer
import io.github.wellnoted.batchwise.core.backup.BackupZip
import io.github.wellnoted.batchwise.core.backup.Backups
import io.github.wellnoted.batchwise.core.backup.PhoneData
import io.github.wellnoted.batchwise.core.backup.Restore
import io.github.wellnoted.batchwise.core.interchange.UnsupportedDocumentException
import io.github.wellnoted.batchwise.core.state.Change
import io.github.wellnoted.batchwise.core.state.Snapshot
import kotlinx.serialization.Serializable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.time.Instant

/** Something about a backup that didn't work, in words for a person. */
class BackupProblem(message: String) : Exception(message)

/**
 * Backups on the phone (docs/FORMAT.md, "Backup files"): saves everything
 * this phone has to a file, and restores one.
 *
 * With a server set up, the household is the server's, so a restore happens
 * there and reaches this phone, like the others, by syncing. Without one, it
 * is this phone's own edit. Either way it can be undone from here.
 *
 * Everything here blocks: call it off the main thread.
 */
class PhoneBackups(
    private val store: Store,
    private val imagesDir: File,
    /** Where a file being restored is kept until it's done with. */
    private val workDir: File,
    private val matching: Matching? = null,
    private val server: () -> SyncClient? = { SyncClient.configured(store, SERVER_TIMEOUT_MS) },
    private val clock: () -> Instant = Instant::now,
) {
    private val incoming get() = File(workDir, "restore.zip")

    // ---- Saving ----

    /** A backup that was saved. [photosLeftOut] is how many photos the household has that aren't on this phone. */
    class Saved(val info: BackupInfo, val photosLeftOut: Int)

    /** Writes everything this phone has to [out], which it closes, and remembers when. [progress] hears (photos done, photos in all). */
    fun save(out: OutputStream, photos: Boolean, progress: (Int, Int) -> Unit = { _, _ -> }): Saved = out.use {
        val here = PhotoSync.onPhone(store, imagesDir)
        val s = snapshot(here)
        val named = Backups.photosOf(s)
        val inFile = if (photos) named.filter { it in here.files } else emptyList()
        val info = BackupInfo.of(s, clock().toString(), source = "phone", photosInFile = inFile.size)
        BackupZip.write(out, s, info, phoneData(), inFile, progress) { here.files[it]?.takeIf(File::isFile)?.inputStream() }
        store.setMeta(META_SAVED, AppJson.encodeToString(BackupInfo.serializer(), info))
        Saved(info, if (photos) named.size - inFile.size else 0)
    }

    /** The household, with the photos its recipes show on this phone, wherever they came from. */
    private fun snapshot(here: PhotoSync.OnPhone): Snapshot = store.atOneMoment { store.wholeSnapshot() }
        .let { s -> s.copy(data = s.data.copy(recipeImages = s.data.recipeImages + here.recipes)) }

    private fun phoneData() = PhoneData(store.favorites().sorted(), variants(), MyList.items(store))

    private fun variants(): Map<String, String> = store.summaries().mapNotNull { r -> r.variantOf?.let { r.id to it } }.toMap()

    // ---- Looking ----

    /**
     * Keeps a copy of a backup file someone picked, and says what restoring it
     * would do. Nothing changes until [restore]. With a server, that's where the
     * file goes; [progress] hears how much of it has gone, in bytes.
     */
    fun offer(input: InputStream, progress: (Long, Long) -> Unit = { _, _ -> }): BackupOffer {
        forget()
        try {
            workDir.mkdirs()
            input.use { from -> incoming.outputStream().use { from.copyTo(it) } }
        } catch (e: IOException) {
            forget()
            throw BackupProblem("The file couldn't be read, or this phone is out of space.")
        }
        try {
            // Read here first, so a wrong file is noticed before it's sent anywhere.
            return BackupZip.open(incoming).use { f ->
                val backup = f.snapshot()
                val client = server()
                if (client == null) {
                    val here = PhotoSync.onPhone(store, imagesDir)
                    BackupOffer("", f.info, Restore.preview(snapshot(here), backup) { it in f.photos || it in here.files })
                } else asking("backups") {
                    client.sync(photoBudgetMs = 0)
                    client.sendBackup(incoming) { progress(it, incoming.length()) }
                }
            }
        } catch (e: UnsupportedDocumentException) {
            forget()
            throw BackupProblem(e.message ?: Backups.NOT_A_BACKUP)
        } catch (e: BackupProblem) {
            forget()
            throw e
        }
    }

    /** The copies the server keeps, newest first; none without a server. */
    fun onServer(): List<BackupEntry> = server()?.let { asking("backups") { it.serverBackups() } }.orEmpty()

    /** What restoring the server's copy [id] would do. */
    fun offerFromServer(id: String): BackupOffer {
        forget()
        val client = server() ?: throw BackupProblem(NO_SERVER)
        return asking("that backup") { client.sync(photoBudgetMs = 0); client.offerServerBackup(id) }
    }

    /** Drops the copy kept by [offer]. */
    fun forget() { incoming.delete() }

    // ---- Restoring ----

    /** The last restore done from this phone, for undoing it. */
    @Serializable
    data class LastRestore(
        val at: String,
        /** When the backup it put back was made. */
        val backupAt: String,
        /** The server's change, when the server did it. */
        val auditId: String? = null,
        /** This phone's changes, when it did it itself, in order. */
        val localIds: List<Long> = emptyList(),
        /** The photo files that recipes showed before, for those whose photo changed or that went away. */
        val photos: Map<String, String?> = emptyMap(),
        /** What only this phone keeps, as it was before. Null when that didn't change. */
        val phone: PhoneData? = null,
        /** Names the restore put up for match review. */
        val review: List<String> = emptyList(),
    )

    /** [changed] is false when everything was already as it is in the backup. */
    class Restored(val changed: Boolean, val photosMissing: Int)

    /** Restores what [offer] or [offerFromServer] showed. [progress] hears (photos done, photos in all). */
    fun restore(offer: BackupOffer, progress: (Int, Int) -> Unit = { _, _ -> }): Restored {
        val done = if (offer.id.isEmpty()) restoreHere(progress) else restoreOnServer(offer)
        forget()
        return done
    }

    private fun restoreOnServer(offer: BackupOffer): Restored {
        val client = server() ?: throw BackupProblem(NO_SERVER)
        val phone = if (incoming.isFile) BackupZip.open(incoming).use { it.phone() } else null
        val done = asking("that backup", "The server didn't answer, so the restore may or may not have happened. Check what's there, and try again if it didn't.") {
            // What this phone hasn't sent yet belongs to what is being replaced.
            client.sync(photoBudgetMs = 0)
            client.restoreOnServer(offer.id)
        }
        store.atomically {
            val before = phoneData()
            val changed = phone != null && phone.over(before) != before
            if (changed) setPhoneData(phone!!)
            if (done.auditId != null || changed) remember(LastRestore(clock().toString(), offer.info.createdAt, done.auditId, phone = before.takeIf { changed }))
        }
        // The restore is done; if it can't be fetched now, the next sync brings it.
        runCatching { client.sync(photoBudgetMs = 0) }
        return Restored(done.auditId != null, done.photosMissing)
    }

    private fun restoreHere(progress: (Int, Int) -> Unit): Restored = try {
        BackupZip.open(incoming).use { f ->
            val here = PhotoSync.onPhone(store, imagesDir)
            val backup = f.snapshot()

            // The photos first: files no one points at yet do no harm if this stops halfway.
            val recipePhotos = backup.data.recipeImages.filter { (id, sha) -> here.recipes[id] != sha }.values.toSet()
            val inventoryPhotos = backup.data.inventoryImages.values.toSet()
            val wanted = (recipePhotos + inventoryPhotos).toList()
            val own = hashMapOf<String, File>()
            val have = here.files.keys.toHashSet()
            var given = false
            wanted.forEachIndexed { i, sha ->
                fun bytes() = f.photo(sha, MAX_PHOTO_BYTES) ?: here.files[sha]?.takeIf { it.length() <= MAX_PHOTO_BYTES }?.let { runCatching { it.readBytes() }.getOrNull() }
                have -= sha
                // A recipe's photo is a file of this phone's own, so a server it syncs with later is sent it.
                val recipeFile = if (sha !in recipePhotos) null else here.files[sha]?.takeIf { !it.name.startsWith("server-") } ?: bytes()?.let { PhotoSync.save(imagesDir, OWN, sha, it) }
                recipeFile?.let { own[sha] = it }
                val item = if (sha !in inventoryPhotos) null else PhotoSync.inventoryFile(imagesDir, sha) ?: bytes()?.let { PhotoSync.save(imagesDir, "server-", sha, it) }?.also { given = true }
                if ((sha !in recipePhotos || recipeFile != null) && (sha !in inventoryPhotos || item != null)) have += sha
                progress(i + 1, wanted.size)
            }

            val missing = Backups.photosOf(backup).count { it !in have }
            val phone = f.phone()
            val known = store.summaries().mapTo(hashSetOf()) { it.id }
            val review = matching?.takeIf { it.canMatch }?.let { m ->
                runCatching { m.matchNew(backup.library.recipes.filter { it.id !in known }).second }.getOrNull()
            }.orEmpty()
            val queued = store.reviewQueue().mapTo(hashSetOf()) { it.name }
            val summary = "Restore the backup from ${day(f.info.createdAt)}"
            store.batched {
                store.atomically {
                    val now = snapshot(here)
                    val (photos, rest) = Restore.changes(now, backup, have::contains).partition { it is Change.SetRecipeImage }
                    val before = phoneData()
                    if (photos.isEmpty() && rest.isEmpty() && (phone == null || phone.over(before) == before)) return@atomically Restored(false, missing)
                    val paths = store.summaries().associate { it.id to it.imagePath }
                    val parts = parts(rest, now)
                    val ids = parts.mapIndexedNotNull { i, part -> store.commit(if (parts.size == 1) summary else "$summary, part ${i + 1} of ${parts.size}", part) }
                    photos.forEach { c -> c as Change.SetRecipeImage; store.setImagePath(c.recipeId, c.sha256?.let { own.getValue(it).path }) }
                    // Recipes that came back have lost which of them are sizes of another, so that's set even when it's the same.
                    phone?.let(::setPhoneData)
                    matching?.addToReview(review)
                    if (given) store.setMeta(SyncClient.META_GIVE_BACK, "1")
                    remember(LastRestore(
                        clock().toString(), f.info.createdAt, localIds = ids, phone = before,
                        photos = photos.associate { c -> (c as Change.SetRecipeImage).recipeId.let { it to paths[it] } },
                        review = review.map { it.name }.filter { it !in queued },
                    ))
                    Restored(true, missing)
                }
            }
        }
    } catch (e: UnsupportedDocumentException) {
        throw BackupProblem(e.message ?: Backups.NOT_A_BACKUP)
    }

    /** What restoring this leaves on the phone: a backup from before the phone's own shopping list leaves that as it is. */
    private fun PhoneData.over(now: PhoneData) = if (myList == null) copy(myList = now.myList) else this

    private fun setPhoneData(d: PhoneData) {
        val now = store.favorites()
        (now - d.favorites.toSet()).forEach { store.setFavorite(it, false) }
        (d.favorites - now).forEach { store.setFavorite(it, true) }
        if (variants() != d.variants) store.setVariants(d.variants)
        d.myList?.let { if (MyList.items(store) != it) MyList.set(store, it) }
    }

    /**
     * [changes] in pieces small enough for the log. Android reads a row of at most 2 MB,
     * and a row of it holds a piece's changes and what they replaced.
     */
    private fun parts(changes: List<Change>, now: Snapshot): List<List<Change>> {
        val recipes = now.library.recipes.associateBy { it.id }
        fun size(c: Change): Int {
            val replaced = when (c) { is Change.UpsertRecipe -> recipes[c.recipe.id]; is Change.DeleteRecipe -> recipes[c.id]; else -> null }
            return AppJson.encodeToString(Change.serializer(), c).length + (replaced?.let { AppJson.encodeToString(io.github.wellnoted.batchwise.core.recipe.Recipe.serializer(), it).length } ?: 0)
        }
        val out = mutableListOf(mutableListOf<Change>())
        var length = 0
        for (c in changes) {
            val n = size(c)
            if (out.last().isNotEmpty() && (length + n > MAX_PART_CHARS || out.last().size >= SyncClient.MAX_CHANGES_PER_PUSH)) { out += mutableListOf<Change>(); length = 0 }
            out.last() += c
            length += n
        }
        return out.filter { it.isNotEmpty() }
    }

    // ---- Undoing ----

    fun lastRestore(): LastRestore? = store.meta(META_RESTORED)?.takeIf { it.isNotBlank() }?.let { runCatching { AppJson.decodeFromString(LastRestore.serializer(), it) }.getOrNull() }

    private fun remember(r: LastRestore) = store.setMeta(META_RESTORED, AppJson.encodeToString(LastRestore.serializer(), r))

    /** Puts everything back as it was before [lastRestore]. Throws a [BackupProblem] when something it touched was changed since. */
    fun undo() {
        val last = lastRestore() ?: throw BackupProblem("There's no restore to undo.")
        if (last.auditId != null) {
            val client = server() ?: throw BackupProblem(NO_SERVER)
            asking("that change") { client.undoOnServer(last.auditId) }
            store.atomically { last.phone?.let(::setPhoneData); store.setMeta(META_RESTORED, "") }
            runCatching { client.sync(photoBudgetMs = 0) }
            return
        }
        try {
            store.batched {
                store.atomically {
                    last.localIds.asReversed().forEach(store::undo)
                    last.photos.forEach { (id, path) -> store.setImagePath(id, path) }
                    last.phone?.let(::setPhoneData)
                    if (last.review.isNotEmpty()) store.replaceReview(store.reviewQueue().filter { it.name !in last.review }, store.unitProblems())
                    store.setMeta(META_RESTORED, "")
                }
            }
        } catch (e: UndoRefused) {
            throw BackupProblem(e.message ?: "The restore can't be undone any more.")
        }
        val used = store.summaries().mapNotNullTo(hashSetOf()) { it.imagePath }
        imagesDir.listFiles { f -> f.name.startsWith(OWN) && f.path !in used }?.forEach(File::delete)
    }

    /** The last backup saved from this phone. */
    fun lastSaved(): BackupInfo? = store.meta(META_SAVED)?.takeIf { it.isNotBlank() }?.let { runCatching { AppJson.decodeFromString(BackupInfo.serializer(), it) }.getOrNull() }

    /** Runs [block] against the server, turning what goes wrong into words. [what] is what a 404 means it doesn't have. */
    private fun <T> asking(what: String, unanswered: String = "Couldn't reach your server. This needs it, because it keeps the household. Check that it's on, then try again.", block: () -> T): T = try {
        block()
    } catch (e: SyncHttpException) {
        val said = Regex("\"error\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"").find(e.message.orEmpty())?.groupValues?.get(1)?.replace("\\\"", "\"")
        throw BackupProblem(when {
            e.code == 404 && what == "backups" -> "Your server doesn't do backups yet. Update it, then try again."
            e.code == 404 -> "The server no longer has $what."
            e.code == 401 -> "The server didn't accept this phone. Connect it again in Server sync."
            said != null -> said
            else -> "The server couldn't do it (HTTP ${e.code})."
        })
    } catch (e: IOException) {
        throw BackupProblem(unanswered)
    }

    private fun day(at: String) = runCatching { DAY.format(Instant.parse(at).atZone(java.time.ZoneId.systemDefault())) }.getOrDefault("an unknown day")

    private companion object {
        const val META_SAVED = "last_backup"
        const val META_RESTORED = "last_restore"
        /** How a recipe photo from a backup is named, so it counts as this phone's own. */
        const val OWN = "restored-"
        const val MAX_PHOTO_BYTES = 32 * 1024 * 1024
        const val MAX_PART_CHARS = 700_000
        /** Checking and restoring a large household can take the server a while. */
        const val SERVER_TIMEOUT_MS = 600_000
        const val NO_SERVER = "This phone isn't connected to a server any more."
        val DAY: java.time.format.DateTimeFormatter = java.time.format.DateTimeFormatter.ofPattern("MMM d, yyyy", java.util.Locale.ENGLISH)
    }
}
