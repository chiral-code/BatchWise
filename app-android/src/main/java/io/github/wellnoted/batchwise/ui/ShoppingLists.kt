package io.github.wellnoted.batchwise.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import io.github.wellnoted.batchwise.AppContainer
import io.github.wellnoted.batchwise.data.AppCatalog
import io.github.wellnoted.batchwise.data.AppJson
import io.github.wellnoted.batchwise.data.OtherHousehold
import io.github.wellnoted.batchwise.data.OtherHouseholds
import io.github.wellnoted.batchwise.data.Pairing
import io.github.wellnoted.batchwise.data.PairingLink
import io.github.wellnoted.batchwise.data.Store
import io.github.wellnoted.batchwise.data.SyncClient
import io.github.wellnoted.batchwise.data.SyncReport
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Instant

/** Which shopping list the phone shows: one of its households', or the person's own. */
internal object ShownList {
    /** This phone's own household. */
    const val MAIN = "household"

    /** The person's own list ([io.github.wellnoted.batchwise.data.MyList]). */
    const val MINE = "mine"
    private const val META = "shopping_list_shown"

    fun get(store: Store): String = store.meta(META)?.takeIf { it.isNotBlank() } ?: MAIN
    fun set(store: Store, id: String) = store.setMeta(META, id)
}

/** A household's shopping list: whose records it's built from and saved to. */
internal class ListSource(val id: String, val name: String, val store: Store, val catalog: AppCatalog, val sync: () -> SyncReport?) {
    val isMain: Boolean get() = id == ShownList.MAIN

    /** Offers to undo the change [localId], in the store it was made in. */
    fun offerUndo(message: String, localId: Long?) {
        if (localId == null) return
        if (isMain) UndoBus.offer(message, localId)
        else UndoBus.offer(message) { runCatching { store.undo(localId); null }.getOrElse { (it as? io.github.wellnoted.batchwise.data.UndoRefused)?.message ?: "Couldn't undo" } }
    }

    companion object {
        fun main(c: AppContainer, name: String) = ListSource(ShownList.MAIN, name, c.store, c.catalog) {
            SyncClient.configured(c.store)?.let { client ->
                runCatching { client.syncRecords() }.getOrElse { SyncReport(Instant.now().toString(), error = it.message ?: it::class.simpleName) }
                    // An edit of this phone's that lost to someone else's is told in Settings, as after any sync.
                    .also { if (it.conflicts.isNotEmpty()) c.store.setMeta(SyncClient.META_REPORT, AppJson.encodeToString(SyncReport.serializer(), it)) }
            }
        }

        fun of(c: AppContainer, h: OtherHousehold) = ListSource(h.id, h.name, h.store, h.catalog) { c.others.sync(h) }

        /** What this phone's household is called: its server's name, unless that's only the product's. */
        fun mainName(store: Store): String = store.meta(Pairing.META_SERVER_NAME)?.takeIf { it.isNotBlank() && !it.equals("BatchWise", ignoreCase = true) } ?: "Household"
    }
}

/** [rememberQuery] over the household [src] is the list of. */
@Composable
internal fun <T> rememberListQuery(src: ListSource, vararg keys: Any?, block: suspend ListSource.() -> T): State<T?> =
    produceState<T?>(initialValue = null, src, *keys) { reloadOnChange(src.store.changes) { value = withContext(Dispatchers.IO) { src.block() } } }

/**
 * Keeps [src] up to date with its server while it's on screen, so two people in the store see what the other has
 * picked up: every [everyMs], and at once after the function this returns is called. It asks less often while the
 * server can't be reached. Does nothing without a server.
 */
@Composable
internal fun keepCurrent(src: ListSource, everyMs: Long): () -> Unit {
    val nudge = remember(src) { Channel<Unit>(Channel.CONFLATED) }
    val owner = LocalLifecycleOwner.current
    LaunchedEffect(src, owner, everyMs) {
        owner.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            var wait = everyMs
            while (true) {
                val report = withContext(Dispatchers.IO) { src.sync() } ?: break
                wait = if (report.error == null && report.conflicts.isEmpty()) everyMs else (wait * 2).coerceAtMost(MAX_WAIT_MS)
                withTimeoutOrNull(wait) { nudge.receive() }
            }
        }
    }
    return { nudge.trySend(Unit) }
}

private const val MAX_WAIT_MS = 60_000L

/** The lists to choose from, across the top of the Shopping tab. */
@Composable
internal fun ListSwitcher(shown: String, mainName: String, others: List<OtherHousehold>, onPick: (String) -> Unit, onAdd: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically,
    ) {
        (listOf(ShownList.MAIN to mainName) + others.map { it.id to it.name } + (ShownList.MINE to "My list")).forEach { (id, name) ->
            FilterChip(selected = id == shown, onClick = { onPick(id) }, label = { Text(name, maxLines = 1) })
        }
        IconButton(onClick = onAdd) { Icon(Icons.Outlined.Add, "Add another household's list") }
    }
}

/** How to get another household's list here, then its pairing code. */
@Composable
internal fun AddHouseholdDialog(onDismiss: () -> Unit, onJoined: () -> Unit) {
    val context = LocalContext.current
    var link by remember { mutableStateOf<PairingLink?>(null) }
    link?.let { l -> JoinServerDialog(l, listOnly = true) { joined -> if (joined == Joined.LIST) onJoined(); onDismiss() }; return }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Add another household's list") },
        text = {
            Text(
                "If you also shop for another household that has a BatchWise server, its list can be here beside your own. " +
                    "On a phone in that household, open Settings → Sync and history → Server sync → Add another phone. Then scan the code it shows.",
            )
        },
        confirmButton = {
            TextButton(onClick = { scanPairingCode(context) { l -> if (l != null) link = l else context.toast("That isn't a BatchWise pairing code.") } }) { Text("Scan code") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/** Above another household's list, when it may be out of date. */
@Composable
internal fun ListFreshness(src: ListSource) {
    if (src.isMain) return
    val line by rememberListQuery(src) {
        val synced = OtherHouseholds.lastSynced(store)
        val error = OtherHouseholds.lastError(store) ?: return@rememberListQuery if (synced == null) "Getting $name's list…" else null
        val at = synced?.let { " This is the list as of ${Dates.at(it)}." }.orEmpty()
        if ("HTTP 401" in error) "This phone no longer has access to $name.$at" else "Couldn't reach $name.$at"
    }
    line?.let { Text(it, Modifier.padding(horizontal = 16.dp, vertical = 4.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.tertiary) }
}

@Composable
internal fun RenameListDialog(name: String, onDismiss: () -> Unit, onSave: (String) -> Unit) {
    var text by rememberSaveable { mutableStateOf(name) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Rename list") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(text, { text = it }, label = { Text("Name") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                Text("Only this phone uses this name.", style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = { TextButton(enabled = text.isNotBlank(), onClick = { onSave(text.trim()) }) { Text("Save") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
internal fun LeaveListDialog(name: String, onDismiss: () -> Unit, onLeave: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Remove $name from this phone?") },
        text = { Text("Its list goes from this phone, and this phone's access to that household ends. Nothing changes for the people in it. Items you changed here while offline that weren't sent yet are lost.") },
        confirmButton = { TextButton(onClick = onLeave) { Text("Remove") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
