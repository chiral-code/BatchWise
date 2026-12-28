package io.github.wellnoted.batchwise.core.backup

import io.github.wellnoted.batchwise.core.interchange.UnsupportedDocumentException
import io.github.wellnoted.batchwise.core.state.ImageHash
import io.github.wellnoted.batchwise.core.state.Snapshot
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipException
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/** Reads and writes backup files. Photos go straight from file to file, a piece at a time, however many there are. */
object BackupZip {
    /**
     * Writes a backup of [s] to [out], which it closes. [photo] opens a photo by
     * SHA-256, or returns null for one that isn't here, which is then left out.
     * [photos] is what to look for: none for a file without photos.
     * [progress] hears (photos done, photos in all).
     */
    fun write(
        out: OutputStream, s: Snapshot, info: BackupInfo, phone: PhoneData? = null,
        photos: Collection<String> = Backups.photosOf(s), progress: ((Int, Int) -> Unit)? = null, photo: (String) -> InputStream?,
    ) {
        ZipOutputStream(out.buffered(64 * 1024)).use { zip ->
            fun text(name: String, content: String) {
                zip.putNextEntry(ZipEntry(name))
                // Through a writer, so a large library isn't held a second time as bytes.
                zip.writer(Charsets.UTF_8).apply { write(content); flush() }
                zip.closeEntry()
            }
            text(Backups.INFO, Backups.encode(info))
            text(Backups.LIBRARY, Backups.encodeLibrary(s))
            text(Backups.HOUSEHOLD, Backups.encodeHousehold(s))
            phone?.let { text(Backups.PHONE, Backups.encode(it)) }
            // Photos are compressed already.
            zip.setLevel(Deflater.NO_COMPRESSION)
            val wanted = photos.filter(ImageHash::isValid).distinct()
            wanted.forEachIndexed { i, sha ->
                photo(sha)?.use { bytes ->
                    zip.putNextEntry(ZipEntry(Backups.IMAGES + sha))
                    bytes.copyTo(zip)
                    zip.closeEntry()
                }
                progress?.invoke(i + 1, wanted.size)
            }
        }
    }

    /** Opens a backup file. Throws [UnsupportedDocumentException], in words for a person, when it isn't one this version can read. */
    fun open(file: File): BackupFile = try {
        val zip = ZipFile(file)
        try {
            BackupFile(zip)
        } catch (e: Throwable) {
            zip.close()
            throw e
        }
    } catch (e: ZipException) {
        throw UnsupportedDocumentException(if (startsLikeZip(file)) DAMAGED else Backups.NOT_A_BACKUP)
    } catch (e: IOException) {
        throw UnsupportedDocumentException(DAMAGED)
    }

    private fun startsLikeZip(file: File): Boolean = runCatching { file.inputStream().use { it.read() == 'P'.code && it.read() == 'K'.code } }.getOrDefault(false)

    internal const val DAMAGED = "This backup file is damaged or incomplete. Try copying or downloading it again."
}

/** An open backup file. Only the parts it is meant to have are ever read, by name, and nothing in it is unpacked to a path it chose. */
class BackupFile internal constructor(private val zip: ZipFile) : Closeable {
    val info: BackupInfo = Backups.decodeInfo(text(Backups.INFO) ?: throw UnsupportedDocumentException(Backups.NOT_A_BACKUP))

    /** The household in the backup. */
    fun snapshot(): Snapshot = try {
        Backups.decode(
            library = text(Backups.LIBRARY) ?: throw UnsupportedDocumentException(BackupZip.DAMAGED),
            household = text(Backups.HOUSEHOLD) ?: throw UnsupportedDocumentException(BackupZip.DAMAGED),
        )
    } catch (e: UnsupportedDocumentException) {
        throw e
    } catch (e: IllegalArgumentException) {
        // kotlinx.serialization's own exceptions are IllegalArgumentExceptions.
        throw UnsupportedDocumentException(BackupZip.DAMAGED)
    }

    /** What only the phone that made it kept, or null in a server's backup. */
    fun phone(): PhoneData? = text(Backups.PHONE)?.let { runCatching { Backups.decodePhone(it) }.getOrNull() }

    /** The photos in the file, by SHA-256. */
    val photos: Set<String> by lazy {
        zip.entries().asSequence().map { it.name }.filter { it.startsWith(Backups.IMAGES) }.map { it.removePrefix(Backups.IMAGES) }.filter(ImageHash::isValid).toSet()
    }

    /** A photo's bytes, or null when it isn't in the file, is over [maxBytes] or can't be read. The caller checks they hash to [sha256]. */
    fun photo(sha256: String, maxBytes: Int): ByteArray? {
        if (sha256 !in photos) return null
        return try { read(Backups.IMAGES + sha256, maxBytes.toLong()) } catch (e: IOException) { null }
    }

    private fun text(name: String): String? = try {
        if (zip.getEntry(name) == null) null else (read(name, MAX_TEXT_BYTES) ?: throw UnsupportedDocumentException(BackupZip.DAMAGED)).toString(Charsets.UTF_8)
    } catch (e: IOException) {
        throw UnsupportedDocumentException(BackupZip.DAMAGED)
    }

    /** The bytes of [name], or null past [max]: a small zip can unpack to far more than fits in memory. */
    private fun read(name: String, max: Long): ByteArray? {
        val entry = zip.getEntry(name) ?: return null
        val out = ByteArrayOutputStream(entry.size.coerceIn(0, minOf(max, 16L shl 20)).toInt())
        zip.getInputStream(entry).use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                if (out.size() + n > max) return null
                out.write(buf, 0, n)
            }
        }
        return out.toByteArray()
    }

    override fun close() = zip.close()

    private companion object {
        const val MAX_TEXT_BYTES = 256L shl 20
    }
}
