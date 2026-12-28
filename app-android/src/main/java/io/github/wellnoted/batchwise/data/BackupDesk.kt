package io.github.wellnoted.batchwise.data

import io.github.wellnoted.batchwise.core.backup.BackupOffer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.InputStream
import java.io.OutputStream
import kotlin.math.roundToInt

/** What the backup screen shows. */
sealed interface BackupState {
    data object Idle : BackupState

    /** Something is running; [part] is how much of it is done, from 0 to 1, or null when that isn't known. */
    data class Working(val what: String, val part: Float? = null) : BackupState

    /** A backup is ready to be restored, once someone says yes. */
    data class Ready(val offer: BackupOffer) : BackupState

    data class Done(val message: String) : BackupState
    data class Failed(val message: String) : BackupState
}

/** Runs [PhoneBackups] one thing at a time, and keeps going when the screen that asked for it closes. */
class BackupDesk(val backups: PhoneBackups, private val scope: CoroutineScope, private val restored: () -> Unit = {}) {
    private val _state = MutableStateFlow<BackupState>(BackupState.Idle)
    val state: StateFlow<BackupState> = _state.asStateFlow()

    /** Writes a backup to [open]'s stream. [discard] takes the unfinished file away when that fails. */
    fun save(photos: Boolean, open: () -> OutputStream?, discard: () -> Unit) = run("Saving the backup") {
        try {
            val saved = backups.save(open() ?: throw BackupProblem("That place can't be written to. Pick another."), photos) { done, all -> working("Saving photos", done, all) }
            val i = saved.info
            val left = saved.photosLeftOut
            BackupState.Done(
                "Backup saved: ${count(i.recipes, "recipe")}, ${count(i.meals, "planned meal")}, ${count(i.inventory, "kitchen item")} and ${count(i.photosInFile, "photo")}." +
                    if (left == 0) "" else " ${count(left, "photo")} ${if (left == 1) "isn't" else "aren't"} on this phone yet, so ${if (left == 1) "it's" else "they're"} not in the file.",
            )
        } catch (e: Exception) {
            runCatching(discard)
            throw if (e is BackupProblem) e else BackupProblem("The backup couldn't be saved. The place you picked may be full or no longer there.")
        }
    }

    /** Reads a backup file and offers to restore it. */
    fun open(input: () -> InputStream?) = run("Reading the backup") {
        val from = runCatching(input).getOrNull() ?: throw BackupProblem("The file couldn't be opened.")
        BackupState.Ready(backups.offer(from) { sent, all -> if (sent < all) working("Sending it to your server", (sent * 1000 / all).toInt(), 1000) else _state.value = BackupState.Working("Your server is reading it") })
    }

    /** Offers to restore a copy the server keeps. */
    fun openFromServer(id: String) = run("Reading the backup") { BackupState.Ready(backups.offerFromServer(id)) }

    fun restore(offer: BackupOffer) = run("Restoring") {
        val r = backups.restore(offer) { done, all -> working("Restoring photos", done, all) }
        restored()
        BackupState.Done(
            (if (r.changed) "Restored. " else "Everything was already as it is in the backup. ").trim() +
                if (r.photosMissing == 0) "" else " ${count(r.photosMissing, "photo")} ${if (r.photosMissing == 1) "wasn't" else "weren't"} in the backup.",
        )
    }

    fun undo() = run("Undoing the restore") {
        backups.undo()
        restored()
        BackupState.Done("The restore was undone. Everything is as it was before it.")
    }

    /** Puts away an offer or a message. */
    fun close() {
        val was = _state.value
        if (was is BackupState.Working) return
        _state.compareAndSet(was, BackupState.Idle)
        if (was is BackupState.Ready) backups.forget()
    }

    private fun working(what: String, done: Int, all: Int) {
        val part = if (all == 0) null else (done * 100f / all).roundToInt() / 100f
        _state.value = BackupState.Working(what, part)
    }

    private fun run(what: String, block: () -> BackupState) {
        while (true) {
            val was = _state.value
            if (was is BackupState.Working) return
            if (_state.compareAndSet(was, BackupState.Working(what))) break
        }
        scope.launch {
            _state.value = try {
                block()
            } catch (e: BackupProblem) {
                BackupState.Failed(e.message!!)
            } catch (e: OutOfMemoryError) {
                BackupState.Failed("This phone ran out of memory. Close other apps and try again.")
            } catch (e: Exception) {
                BackupState.Failed("Something went wrong: ${e.message ?: e::class.simpleName}")
            }
        }
    }

    private fun count(n: Int, one: String) = if (n == 1) "1 $one" else "$n ${one}s"
}
