package io.github.wellnoted.batchwise.ui

import android.net.Uri
import android.provider.DocumentsContract
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.wellnoted.batchwise.core.backup.BackupEntry
import io.github.wellnoted.batchwise.core.backup.BackupInfo
import io.github.wellnoted.batchwise.core.backup.BackupOffer
import io.github.wellnoted.batchwise.data.BackupState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalDate

/**
 * Saves everything to a file and brings it back. [onStart] is set during the
 * first-time setup, and leaves it once a backup is restored.
 */
@Composable
fun BackupScreen(onBack: () -> Unit, onStart: (() -> Unit)? = null) {
    val c = appContainer()
    val context = LocalContext.current
    val desk = c.backups
    val state by desk.state.collectAsState()
    val busy = state is BackupState.Working
    val info by rememberQuery(state) { Triple(syncConfigured(), desk.backups.lastSaved(), desk.backups.lastRestore()) }
    var photos by rememberSaveable { mutableStateOf(true) }
    var undoing by remember { mutableStateOf(false) }

    val create = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        if (uri != null) desk.save(photos, open = { context.contentResolver.openOutputStream(uri) }, discard = { DocumentsContract.deleteDocument(context.contentResolver, uri) })
    }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) desk.open { context.contentResolver.openInputStream(uri) }
    }

    SettingsPage("Back up and restore", onBack = { desk.close(); onBack() }) {
        val (connected, saved, restored) = info ?: return@SettingsPage item { Loading() }
        when (val s = state) {
            is BackupState.Working -> item {
                Section(null) {
                    Text(s.what + "…", Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.titleMedium)
                    val part = s.part
                    if (part == null) LinearProgressIndicator(Modifier.fillMaxWidth()) else LinearProgressIndicator({ part }, Modifier.fillMaxWidth())
                    Small("Keep BatchWise open until this is done.")
                }
            }
            is BackupState.Done -> item {
                Section(null) {
                    Text(s.message, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.bodyLarge)
                    if (onStart != null && restored != null) Button(onClick = { desk.close(); onStart() }, Modifier.fillMaxWidth()) { Text("Start using BatchWise") }
                    else TextButton(onClick = desk::close, Modifier.align(Alignment.End)) { Text("OK") }
                }
            }
            is BackupState.Failed -> item {
                Section(null) {
                    Text(s.message, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.error)
                    TextButton(onClick = desk::close, Modifier.align(Alignment.End)) { Text("OK") }
                }
            }
            else -> Unit
        }
        if (onStart == null) item {
            Section("Save a backup") {
                Text("One file with your recipes, people, plans, kitchen, shopping list and household settings. Save it somewhere other than this phone, like a cloud drive.", style = MaterialTheme.typography.bodyMedium)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Include photos", style = MaterialTheme.typography.bodyLarge)
                        Small("The file gets larger.")
                    }
                    Switch(photos, { photos = it }, enabled = !busy)
                }
                Button(onClick = { create.launch("batchwise-backup-${LocalDate.now()}.zip") }, Modifier.fillMaxWidth(), enabled = !busy) { Text("Save a backup file") }
                Small(saved?.let { "Last saved ${at(it.createdAt)}: ${contents(it)}." } ?: "No backup has been saved from this phone yet.")
            }
        }
        item {
            Section("Restore a backup") {
                Text(
                    "Puts everything back as it was when the backup was made. You see what would change first, and you can undo it here." +
                        if (connected) " It happens on your server, so every phone gets it." else "",
                    style = MaterialTheme.typography.bodyMedium,
                )
                OutlinedButton(onClick = { pick.launch(arrayOf("application/zip", "application/octet-stream", "*/*")) }, Modifier.fillMaxWidth(), enabled = !busy) { Text("Choose a backup file") }
                if (restored != null) Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) { Small("Restored ${at(restored.at)}, from the backup of ${at(restored.backupAt)}.") }
                    TextButton(onClick = { undoing = true }, enabled = !busy) { Text("Undo") }
                }
            }
        }
        if (connected) item { ServerCopies(busy, state is BackupState.Done) { desk.openFromServer(it) } }
        if (onStart == null) item {
            Small("Not in a backup: History, sign-ins, assistant and store keys, and how the app looks on this phone.", Modifier.padding(horizontal = 28.dp, vertical = 8.dp))
        }
    }
    (state as? BackupState.Ready)?.let { RestoreDialog(it.offer, info?.first == true, onRestore = { desk.restore(it.offer) }, onClose = desk::close) }
    if (undoing) AlertDialog(
        onDismissRequest = { undoing = false },
        title = { Text("Undo the restore?") },
        text = { Text("Everything goes back to how it was before the restore. If something it brought back was changed since, nothing is undone.") },
        confirmButton = { TextButton(onClick = { undoing = false; desk.undo() }) { Text("Undo the restore") } },
        dismissButton = { TextButton(onClick = { undoing = false }) { Text("Cancel") } },
    )
}

/** The copies the server makes of the household by itself. */
@Composable
private fun ServerCopies(busy: Boolean, again: Boolean, onPick: (String) -> Unit) {
    val c = appContainer()
    var tries by remember { mutableIntStateOf(0) }
    var copies by remember { mutableStateOf<Result<List<BackupEntry>>?>(null) }
    var all by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(tries, again) { copies = withContext(Dispatchers.IO) { runCatching { c.backups.backups.onServer() } } }
    Section("Kept by your server") {
        Text("Your server makes a copy each day something changed, and one before each restore.", style = MaterialTheme.typography.bodyMedium)
        val list = copies ?: return@Section Loading(Modifier.fillMaxWidth().padding(16.dp))
        list.onFailure {
            Text(it.message ?: "Couldn't reach your server.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
            TextButton(onClick = { copies = null; tries++ }) { Text("Try again") }
        }
        val entries = list.getOrNull() ?: return@Section
        if (entries.isEmpty()) Small("There are no copies yet.")
        val shown = if (all) entries else entries.take(5)
        shown.forEachIndexed { i, e ->
            if (i > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(at(e.info.createdAt), style = MaterialTheme.typography.bodyLarge)
                    Small((if (e.info.reason == BackupInfo.BEFORE_RESTORE) "Before a restore. " else "") + contents(e.info, photos = false))
                }
                TextButton(onClick = { onPick(e.id) }, enabled = !busy) { Text("Restore") }
            }
        }
        if (entries.size > shown.size) TextButton(onClick = { all = true }) { Text("Show all ${entries.size}") }
    }
}

/** What restoring would do, before it's done. */
@Composable
private fun RestoreDialog(offer: BackupOffer, connected: Boolean, onRestore: () -> Unit, onClose: () -> Unit) {
    val p = offer.preview
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(if (p.nothing) "Nothing to restore" else "Restore this backup?") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Made ${at(offer.info.createdAt)} by ${if (offer.info.source == "server") "your server" else "a phone"}.")
                if (p.nothing) Text("Everything is already as it is in this backup.")
                else {
                    p.rows.forEach { row ->
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            Text("${row.name} (${row.inBackup})", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                            Text(row.describe(), Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, color = if (row.removed > 0) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    if (p.settings > 0) Text(if (p.settings == 1) "1 household setting, store or ingredient match changes." else "${p.settings} household settings, stores and ingredient matches change.", style = MaterialTheme.typography.bodyMedium)
                    if (p.photos > 0) Text(if (p.photos == 1) "1 photo changes." else "${p.photos} photos change.", style = MaterialTheme.typography.bodyMedium)
                }
                if (p.missingPhotos > 0) Text(if (p.missingPhotos == 1) "1 photo isn't in the backup, so it can't come back." else "${p.missingPhotos} photos aren't in the backup, so they can't come back.", style = MaterialTheme.typography.bodyMedium)
                if (!p.nothing) Small("What was added since the backup goes away. " + (if (connected) "This changes the household on every phone. " else "") + "You can undo it on this screen.")
            }
        },
        confirmButton = { if (!p.nothing) TextButton(onClick = onRestore) { Text("Restore") } },
        dismissButton = { TextButton(onClick = onClose) { Text(if (p.nothing) "Close" else "Cancel") } },
    )
}

@Composable
private fun Section(title: String?, content: @Composable ColumnScope.() -> Unit) {
    SettingsGroup {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            title?.let { Text(it, style = MaterialTheme.typography.titleLarge) }
            content()
        }
    }
}

@Composable
private fun Small(text: String, modifier: Modifier = Modifier) = Text(text, modifier, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

/** "Sun, Dec 27, 12:49", with the year when it isn't this one. */
private fun at(instant: String): String = runCatching {
    val t = Instant.parse(instant)
    val year = t.atZone(java.time.ZoneId.systemDefault()).year
    if (year == LocalDate.now().year) Dates.at(t) else "${Dates.at(t)}, $year"
}.getOrDefault("an unknown day")

/** "120 recipes, 14 planned meals, 80 photos". */
private fun contents(i: BackupInfo, photos: Boolean = true): String = listOfNotNull(
    count(i.recipes, "recipe"), count(i.meals, "planned meal"), count(i.inventory, "kitchen item"),
    if (!photos) null else if (i.photosInFile > 0) count(i.photosInFile, "photo") else "no photos",
).joinToString(", ")

private fun count(n: Int, one: String) = if (n == 1) "1 $one" else "$n ${one}s"
