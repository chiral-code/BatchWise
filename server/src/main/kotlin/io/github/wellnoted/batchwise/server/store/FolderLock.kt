package io.github.wellnoted.batchwise.server.store

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.concurrent.ConcurrentHashMap

/**
 * One writer at a time in a data folder: a mutex within this process, and a lock on the empty file
 * `.lock` between processes, since `token`, `pair` and `oauth` commands run beside the server.
 * The system lets go of the file when a process ends, however it ends.
 *
 * Some network folders can't lock files, or the file may belong to another user. Then it says so once and
 * carries on with the mutex alone.
 */
internal class FolderLock private constructor(private val file: Path) {
    private val mutex = Mutex()
    private var unavailable = false

    suspend fun <T> withLock(block: () -> T): T = mutex.withLock {
        val held = if (unavailable) null else try {
            FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE).also { ch ->
                try { ch.lock() } catch (e: IOException) { ch.close(); throw e }
            }
        } catch (e: IOException) {
            unavailable = true
            System.err.println("Can't lock $file ($e). Stop the server before using the token, pair or oauth commands.")
            null
        }
        try { block() } finally { held?.close() }
    }

    companion object {
        /** One per folder: a process can't take the same file's lock twice. */
        private val locks = ConcurrentHashMap<Path, FolderLock>()

        fun of(dir: Path): FolderLock = dir.toRealPath().let { d -> locks.computeIfAbsent(d) { FolderLock(it.resolve(".lock")) } }
    }
}
