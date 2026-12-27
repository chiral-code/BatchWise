package io.github.wellnoted.batchwise.server

import io.github.wellnoted.batchwise.core.backup.BackupEntry
import io.github.wellnoted.batchwise.core.backup.BackupFile
import io.github.wellnoted.batchwise.core.backup.BackupInfo
import io.github.wellnoted.batchwise.core.backup.BackupOffer
import io.github.wellnoted.batchwise.core.backup.BackupZip
import io.github.wellnoted.batchwise.core.backup.Backups
import io.github.wellnoted.batchwise.core.backup.Restore
import io.github.wellnoted.batchwise.core.backup.RestoreDone
import io.github.wellnoted.batchwise.core.state.ImageHash
import io.github.wellnoted.batchwise.core.state.Snapshot
import io.github.wellnoted.batchwise.server.auth.Principal
import io.github.wellnoted.batchwise.server.store.ImageRejected
import io.github.wellnoted.batchwise.server.store.ImageStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.IsoFields
import java.util.Locale
import java.util.UUID

/** A backup request that can't be done. [status] is the HTTP status to answer with. */
class BackupException(val status: Int, message: String) : RuntimeException(message)

/**
 * The household's backups: files to download and restore ([BackupZip]), and
 * the copies this server makes of itself every day something changed.
 *
 * The daily copies are zips in [dir] without photos. The image store never
 * deletes one, so a copy in the data directory needs no photos of its own.
 * With [ownDisk] set, [dir] is somewhere else (another disk), and every photo
 * is copied once into `images/` there, so that folder alone is enough.
 */
class ServerBackups(
    private val service: BatchWiseService,
    private val images: ImageStore,
    private val dir: Path,
    private val ownDisk: Boolean,
    private val clock: Clock = Clock.systemUTC(),
) {
    private val store get() = service.store
    private val lock = Mutex()
    private val uploads = dir.resolve("uploads")
    private val photoCopies = dir.resolve("images")

    // ---- Making ----

    /** Writes a backup of the household as it is now, with its photos, to [out]. */
    suspend fun writeNow(out: OutputStream) = withContext(Dispatchers.IO) {
        val (s, event) = current()
        BackupZip.write(out, s, info(s, BackupInfo.DOWNLOAD, event, withPhotos = true), photo = ::photo)
    }

    /** Writes the backup kept as [id] to [out], with its photos put back in. */
    suspend fun writeStored(id: String, out: OutputStream) = withContext(Dispatchers.IO) {
        BackupZip.open(file(id).toFile()).use { f ->
            val s = f.snapshot()
            val photos = Backups.photosOf(s)
            BackupZip.write(out, s, f.info.copy(photosInFile = photos.count(::hasPhoto)), photo = ::photo)
        }
    }

    /**
     * Makes today's copy, unless there is one or nothing has changed since the
     * last, and drops the ones [keep] no longer wants. Null when it made none.
     */
    suspend fun daily(): BackupEntry? = lock.withLock {
        withContext(Dispatchers.IO) {
            val (s, event) = current()
            if (isEmpty(s)) return@withContext null
            val last = list().firstOrNull { it.info.reason == BackupInfo.DAILY }
            if (last != null && (day(last.info) == day(clock.instant()) || (event != null && last.info.event == event))) return@withContext null
            save(s, BackupInfo.DAILY, event)
        }
    }

    private suspend fun current(): Pair<Snapshot, String?> {
        val (seq, s) = store.versioned()
        return s to store.auditIndex.lastOrNull { it.seq <= seq }?.id
    }

    private fun save(s: Snapshot, reason: String, event: String?): BackupEntry {
        Files.createDirectories(dir)
        // Photos first: a copy never names a photo its folder doesn't have.
        if (ownDisk) copyPhotos(s)
        val id = "batchwise-${NAME.format(clock.instant().atZone(service.zone()))}-$reason.zip"
        val target = dir.resolve(id)
        val tmp = dir.resolve(".$id.tmp")
        val info = info(s, reason, event, withPhotos = false)
        try {
            BackupZip.write(Files.newOutputStream(tmp), s, info, photos = emptyList()) { null }
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } finally {
            Files.deleteIfExists(tmp)
        }
        val all = list()
        (all.toSet() - keep(all, service.zone())).forEach { Files.deleteIfExists(dir.resolve(it.id)) }
        return BackupEntry(id, info, Files.size(target))
    }

    private fun copyPhotos(s: Snapshot) {
        Files.createDirectories(photoCopies)
        for (sha in Backups.photosOf(s)) {
            val to = photoCopies.resolve(sha)
            val from = images.path(sha) ?: continue
            if (Files.isRegularFile(to)) continue
            val tmp = photoCopies.resolve(".$sha.tmp")
            try {
                Files.copy(from, tmp, StandardCopyOption.REPLACE_EXISTING)
                Files.move(tmp, to, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } finally {
                Files.deleteIfExists(tmp)
            }
        }
    }

    private fun info(s: Snapshot, reason: String, event: String?, withPhotos: Boolean) = BackupInfo.of(
        s, clock.instant().toString(), source = "server", reason = reason, event = event,
        photosInFile = if (withPhotos) Backups.photosOf(s).count(::hasPhoto) else 0,
    )

    private fun hasPhoto(sha: String) = images.has(sha) || copy(sha) != null

    private fun photo(sha: String): InputStream? = (images.path(sha) ?: copy(sha))?.let(Files::newInputStream)

    private fun copy(sha: String): Path? = sha.takeIf(ImageHash::isValid)?.let(photoCopies::resolve)?.takeIf { Files.isRegularFile(it) }

    // ---- Keeping ----

    /** The copies this server has, newest first. A file here that can't be read is left alone and left out. */
    fun list(): List<BackupEntry> {
        if (!Files.isDirectory(dir)) return emptyList()
        val files = Files.newDirectoryStream(dir).use { all -> all.filter { STORED.matches(it.fileName.toString()) && Files.isRegularFile(it) } }
        return files.mapNotNull { f ->
            runCatching { BackupZip.open(f.toFile()).use { BackupEntry(f.fileName.toString(), it.info, Files.size(f)) } }.getOrNull()
        }.sortedByDescending { at(it.info) }
    }

    // ---- Restoring ----

    /** Takes a backup file someone sent, and says what restoring it would do. Nothing changes until [restore]. */
    suspend fun receive(length: Long?, body: suspend (OutputStream) -> Unit): BackupOffer {
        val id = "upload-${UUID.randomUUID()}"
        val target = uploads.resolve("$id.zip")
        try {
            withContext(Dispatchers.IO) {
                Files.createDirectories(uploads)
                dropUploads(olderThanMinutes = 60)
                if (length != null && length > Files.getFileStore(uploads).usableSpace) throw IOException("the file is larger than the space left")
                Files.newOutputStream(target).use { body(it) }
            }
            return offer(id)
        } catch (e: Throwable) {
            Files.deleteIfExists(target)
            if (e is IOException) throw BackupException(507, "The server couldn't keep the file: ${e.message ?: "its disk may be full"}.")
            throw e
        }
    }

    /** What's in backup [id], one kept here or one just sent, and what restoring it would do. */
    suspend fun offer(id: String): BackupOffer = withContext(Dispatchers.IO) {
        BackupZip.open(file(id).toFile()).use { f -> BackupOffer(id, f.info, Restore.preview(service.snapshot, f.snapshot()) { it in f.photos || hasPhoto(it) }) }
    }

    /**
     * Makes the household what it is in backup [id], as one change in the
     * history: phones get it by syncing, and it can be undone. What was here
     * is kept as a backup of its own first.
     */
    suspend fun restore(principal: Principal, id: String): RestoreDone = lock.withLock {
        withContext(Dispatchers.IO) {
            val path = file(id)
            val done = BackupZip.open(path.toFile()).use { f ->
                val backup = f.snapshot()
                val added = Backups.photosOf(backup).count { !images.has(it) && takePhoto(f, it) }
                val missing = Backups.photosOf(backup).count { !images.has(it) }
                val (now, event) = current()
                val changes = Restore.changes(now, backup, images::has)
                if (changes.isEmpty()) return@use RestoreDone(photosAdded = added, photosMissing = missing)
                if (!isEmpty(now)) save(now, BackupInfo.BEFORE_RESTORE, event)
                val e = store.commit(principal.id, principal.name, "Restore the backup from ${spoken(f.info)}", changes, service.nowInstant(), deviceId = principal.deviceId)
                RestoreDone(e.id, e.seq, changes.size, added, missing)
            }
            if (path.startsWith(uploads)) Files.deleteIfExists(path)
            done
        }
    }

    /** Stores photo [sha] from the file, or from the copies beside it. False when neither has it whole. */
    private fun takePhoto(f: BackupFile, sha: String): Boolean {
        val bytes = f.photo(sha, images.maxBytes) ?: copy(sha)?.takeIf { Files.size(it) <= images.maxBytes }?.let(Files::readAllBytes) ?: return false
        return try {
            images.put(sha, null, bytes)
            true
        } catch (e: ImageRejected) {
            false
        }
    }

    /** The file of backup [id]. Only names this class makes are looked up, so an id can't reach another file. */
    private fun file(id: String): Path {
        val path = when {
            STORED.matches(id) -> dir.resolve(id)
            UPLOAD.matches(id) -> uploads.resolve("$id.zip")
            else -> null
        }
        return path?.takeIf { Files.isRegularFile(it) } ?: throw NotFoundException("backup $id")
    }

    /** Files sent but not restored. Called with 0 when the server starts. */
    fun dropUploads(olderThanMinutes: Long) {
        if (!Files.isDirectory(uploads)) return
        val limit = Instant.now().minusSeconds(olderThanMinutes * 60)
        Files.newDirectoryStream(uploads, "upload-*.zip").use { all -> all.forEach { if (!Files.getLastModifiedTime(it).toInstant().isAfter(limit)) Files.deleteIfExists(it) } }
    }

    private fun spoken(info: BackupInfo) = SPOKEN.format(at(info).atZone(service.zone()))

    private fun day(info: BackupInfo) = day(at(info))
    private fun day(at: Instant) = at.atZone(service.zone()).toLocalDate()

    companion object {
        private val NAME = DateTimeFormatter.ofPattern("yyyy-MM-dd-HHmmss", Locale.ROOT)
        private val SPOKEN = DateTimeFormatter.ofPattern("MMM d, yyyy 'at' HH:mm", Locale.ENGLISH)
        private val STORED = Regex("""batchwise-\d{4}-\d{2}-\d{2}-\d{6}-(daily|before-restore)\.zip""")
        private val UPLOAD = Regex("""upload-[0-9a-f-]{36}""")

        const val DAYS = 7
        const val WEEKS = 8
        const val BEFORE_RESTORES = 5

        /** A household with nothing in it. Copies of it would only push out the ones worth having. */
        fun isEmpty(s: Snapshot) = s.library.recipes.isEmpty() && s.library.foods.isEmpty() && s.data.household.people.isEmpty() && s.data.plan.isEmpty() && s.data.inventory.isEmpty()

        /**
         * The copies worth keeping of [all]: the newest [DAYS] days that have
         * one, the newest of each of the last [WEEKS] weeks that have one, and
         * the last [BEFORE_RESTORES] made before a restore.
         */
        fun keep(all: List<BackupEntry>, zone: ZoneId): Set<BackupEntry> {
            val newest = all.sortedByDescending { at(it.info) }
            val daily = newest.filter { it.info.reason == BackupInfo.DAILY }
            fun date(e: BackupEntry) = at(e.info).atZone(zone).toLocalDate()
            return (daily.distinctBy(::date).take(DAYS) +
                daily.distinctBy { date(it).let { d -> d.get(IsoFields.WEEK_BASED_YEAR) to d.get(IsoFields.WEEK_OF_WEEK_BASED_YEAR) } }.take(WEEKS) +
                newest.filter { it.info.reason == BackupInfo.BEFORE_RESTORE }.take(BEFORE_RESTORES)).toSet()
        }

        private fun at(info: BackupInfo): Instant = runCatching { Instant.parse(info.createdAt) }.getOrDefault(Instant.EPOCH)

        /** The name a downloaded backup is saved under. */
        fun downloadName(info: BackupInfo, zone: ZoneId) = "batchwise-backup-${at(info).atZone(zone).toLocalDate()}.zip"
    }
}
