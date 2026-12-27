package io.github.wellnoted.batchwise.web

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import io.github.wellnoted.batchwise.core.backup.BackupEntry
import io.github.wellnoted.batchwise.core.backup.BackupInfo
import io.github.wellnoted.batchwise.core.backup.BackupOffer
import kotlinx.coroutines.launch
import org.jetbrains.compose.web.attributes.InputType
import org.jetbrains.compose.web.attributes.disabled
import org.jetbrains.compose.web.dom.A
import org.jetbrains.compose.web.dom.Button
import org.jetbrains.compose.web.dom.Div
import org.jetbrains.compose.web.dom.H3
import org.jetbrains.compose.web.dom.Input
import org.jetbrains.compose.web.dom.Label
import org.jetbrains.compose.web.dom.Li
import org.jetbrains.compose.web.dom.P
import org.jetbrains.compose.web.dom.Span
import org.jetbrains.compose.web.dom.Table
import org.jetbrains.compose.web.dom.Tbody
import org.jetbrains.compose.web.dom.Td
import org.jetbrains.compose.web.dom.Text
import org.jetbrains.compose.web.dom.Tr
import org.jetbrains.compose.web.dom.Ul

/** The household's backups: a file to download, the copies the server keeps, and restoring any of them. */
class BackupModel(private val api: BatchWiseApi) {
    var copies: List<BackupEntry>? by mutableStateOf(null)
        private set
    /** A backup looked into and waiting for a yes. */
    var offer: BackupOffer? by mutableStateOf(null)
        private set
    /** What is being done, while it is. */
    var working: String? by mutableStateOf(null)
        private set
    var error: String? by mutableStateOf(null)
    var done: String? by mutableStateOf(null)
    /** The restore that can be undone from here. */
    var undoId: String? by mutableStateOf(null)
        private set

    suspend fun load() { tryApi({ error = it }) { copies = api.backups() } }

    /** Sends a file, through [upload], and shows what restoring it would do. */
    suspend fun open(upload: suspend () -> BackupOffer) = act("Reading the backup…") { offer = upload() }

    suspend fun openCopy(id: String) = act("Reading the backup…") { offer = api.backupOffer(id) }

    fun close() { offer = null }

    suspend fun restore() {
        val o = offer ?: return
        offer = null
        act("Restoring…") {
            val r = api.restoreBackup(o.id)
            undoId = r.auditId
            done = (if (r.auditId == null) "Everything was already as it is in the backup." else "Restored the backup of ${whenText(o.info.createdAt)}. Phones get it the next time they sync.") +
                if (r.photosMissing == 0) "" else " ${counted(r.photosMissing, "photo")} ${if (r.photosMissing == 1) "wasn't" else "weren't"} in it."
        }
        load()
    }

    suspend fun undo() {
        val id = undoId ?: return
        act("Undoing the restore…") {
            api.post("/api/audit/${BatchWiseApi.enc(id)}/undo", "{}")
            undoId = null
            done = "The restore was undone. Everything is as it was before it."
        }
    }

    private suspend fun act(what: String, block: suspend () -> Unit) {
        if (working != null) return
        working = what
        error = null
        done = null
        try { tryApi({ error = it }, block) } finally { working = null }
    }
}

internal fun counted(n: Int, one: String) = if (n == 1) "1 $one" else "$n ${one}s"

/** "120 recipes · 14 planned meals · 30 kitchen items". */
internal fun backupContents(i: BackupInfo) = listOf(counted(i.recipes, "recipe"), counted(i.meals, "planned meal"), counted(i.inventory, "kitchen item")).joinToString(" · ")

@Composable
internal fun BackupTab(model: BackupModel) {
    val scope = rememberScreenScope()
    var all by remember { mutableStateOf(false) }
    var undoing by remember { mutableStateOf(false) }
    val busy = model.working != null
    LoadEffect(Unit) { model.load() }
    model.working?.let { Div(attrs = { classes("banner"); attr("role", "status") }) { Text(it) } }
    model.done?.let { msg ->
        Div(attrs = { classes("banner", "row"); attr("role", "status") }) {
            Span(attrs = { classes("grow") }) { Text(msg) }
            if (model.undoId != null) Button(attrs = { classes("btn", "text"); if (busy) disabled(); onClick { undoing = true } }) { Text("Undo") }
            Button(attrs = { classes("btn", "text"); onClick { model.done = null } }) { Text("Dismiss") }
        }
    }
    model.error?.let { msg ->
        Div(attrs = { classes("banner", "error", "row"); attr("role", "alert") }) {
            Span(attrs = { classes("grow") }) { Text(msg) }
            Button(attrs = { classes("btn", "text"); onClick { model.error = null } }) { Text("Dismiss") }
        }
    }
    Div(attrs = { classes("grid", "wide", "section") }) {
        Div(attrs = { classes("card", "stack") }) {
            H3 { Text("Download a backup") }
            P(attrs = { classes("small", "muted") }) { Text("One file with every recipe and photo, and the people, plans, kitchen, shopping list and settings. Keep it somewhere other than the server.") }
            Div(attrs = { classes("row") }) { A(href = "/api/backup", attrs = { classes("btn", "tonal"); attr("download", "") }) { Text("Download backup") } }
            P(attrs = { classes("small", "muted") }) { Text("Not in it: history, devices and sign-ins, store and assistant keys, and proposals still waiting.") }
        }
        Div(attrs = { classes("card", "stack") }) {
            H3 { Text("Restore a backup") }
            P(attrs = { classes("small", "muted") }) { Text("Puts everything back as it was when the backup was made, on every phone. You see what would change first, and you can undo it. A file saved from a phone works too.") }
            Div(attrs = { classes("row") }) {
                Label(attrs = { classes("btn", "tonal", "file-btn"); if (busy) classes("off") }) {
                    Text("Choose a backup file")
                    Input(InputType.File, attrs = {
                        attr("accept", ".zip,application/zip")
                        if (busy) disabled()
                        onChange { e ->
                            val input = e.target
                            val file = input.files?.item(0) ?: return@onChange
                            scope.launch { model.open { uploadBackup(file) }; input.value = "" }
                        }
                    })
                }
            }
        }
    }
    H3(attrs = { classes("section") }) { Text("Kept by the server") }
    P(attrs = { classes("small", "muted") }) { Text("The server makes a copy each day something changed, and one before each restore. It keeps a week of days, two months of weeks and the last five before a restore.") }
    val copies = model.copies
    if (copies == null) { if (model.error == null) P(attrs = { classes("muted") }) { Text("Loading…") }; return }
    if (copies.isEmpty()) P(attrs = { classes("muted") }) { Text("There are no copies yet.") }
    Ul(attrs = { classes("list") }) {
        (if (all) copies else copies.take(8)).forEach { b ->
            Li {
                Div(attrs = { classes("grow") }) {
                    P {
                        Text(whenText(b.info.createdAt))
                        if (b.info.reason == BackupInfo.BEFORE_RESTORE) Span(attrs = { classes("chip") }) { Text("Before a restore") }
                    }
                    P(attrs = { classes("small", "muted") }) { Text(backupContents(b.info)) }
                }
                A(href = "/api/backups/${BatchWiseApi.enc(b.id)}", attrs = { classes("btn", "text"); attr("download", ""); attr("aria-label", "Download the copy of ${whenText(b.info.createdAt)}") }) { Text("Download") }
                Button(attrs = { classes("btn", "text"); if (busy) disabled(); attr("aria-label", "Restore the copy of ${whenText(b.info.createdAt)}"); onClick { scope.launch { model.openCopy(b.id) } } }) { Text("Restore") }
            }
        }
    }
    if (!all && copies.size > 8) Button(attrs = { classes("btn", "text"); onClick { all = true } }) { Text("Show all ${copies.size}") }
    model.offer?.let { o -> OfferDialog(o, onClose = model::close) { scope.launch { model.restore() } } }
    if (undoing) Dialog("Undo the restore?", { undoing = false }) {
        P { Text("Everything goes back to how it was before the restore. If something it brought back was changed since, nothing is undone.") }
        Div(attrs = { classes("row") }) { Button(attrs = { classes("btn"); onClick { undoing = false; scope.launch { model.undo() } } }) { Text("Undo the restore") } }
    }
}

@Composable
private fun OfferDialog(o: BackupOffer, onClose: () -> Unit, onRestore: () -> Unit) {
    val p = o.preview
    Dialog(if (p.nothing) "Nothing to restore" else "Restore this backup?", onClose) {
        P { Text("Made ${whenText(o.info.createdAt)} by ${if (o.info.source == "server") "a server" else "a phone"}.") }
        if (p.nothing) P { Text("Everything is already as it is in this backup.") }
        else {
            Table(attrs = { classes("plain") }) {
                Tbody {
                    p.rows.forEach { r ->
                        Tr {
                            Td { Text("${r.name} (${r.inBackup})") }
                            Td(attrs = { classes(if (r.removed > 0) "error" else "muted") }) { Text(r.describe()) }
                        }
                    }
                }
            }
            if (p.settings > 0) P { Text(if (p.settings == 1) "1 household setting, store or ingredient match changes." else "${p.settings} household settings, stores and ingredient matches change.") }
            if (p.photos > 0) P { Text(if (p.photos == 1) "1 photo changes." else "${p.photos} photos change.") }
        }
        if (p.missingPhotos > 0) P { Text(if (p.missingPhotos == 1) "1 photo isn't in the backup, so it can't come back." else "${p.missingPhotos} photos aren't in the backup, so they can't come back.") }
        if (!p.nothing) {
            P(attrs = { classes("small", "muted") }) { Text("What was added since the backup goes away. The server keeps a copy of how things are now, and you can undo the restore.") }
            Div(attrs = { classes("row") }) { Button(attrs = { classes("btn"); onClick { onRestore() } }) { Text("Restore") } }
        }
    }
}
