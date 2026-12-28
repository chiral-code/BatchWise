package io.github.wellnoted.batchwise.web

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.jetbrains.compose.web.attributes.disabled
import org.jetbrains.compose.web.dom.Button
import org.jetbrains.compose.web.dom.Div
import org.jetbrains.compose.web.dom.Span
import org.jetbrains.compose.web.dom.Text

/**
 * What a screen just did, and the way back. [show] takes the server's answers to the writes: each applied change names
 * its event in the history, which is what Undo reverses. A change that's waiting for approval has none, so it offers no
 * Undo.
 */
class LastAction(private val api: BatchWiseApi) {
    var note: String? by mutableStateOf(null)
        private set
    /** Counts what's been shown, so the same words twice still start their time over. */
    var shown by mutableStateOf(0)
        private set
    private var events: List<String> by mutableStateOf(emptyList())
    private var onUndone: suspend () -> Unit = {}

    val canUndo: Boolean get() = events.isNotEmpty()

    fun show(text: String, answers: List<JsonElement> = emptyList(), onUndone: suspend () -> Unit = {}) {
        note = text
        events = answers.flatMap(::eventIds)
        this.onUndone = onUndone
        shown++
    }

    fun clear() {
        note = null
        events = emptyList()
        onUndone = {}
    }

    /** Reverses it, newest change first. The server refuses when something else changed the same records since. */
    suspend fun undo() {
        val ids = events.asReversed()
        val then = onUndone
        clear()
        ids.forEach { api.post("/api/audit/${BatchWiseApi.enc(it)}/undo", "{}") }
        then()
        show("Undone")
    }

    private fun eventIds(e: JsonElement): List<String> = when (e) {
        is JsonObject -> listOfNotNull((e["auditId"] as? JsonPrimitive)?.takeIf { it.isString }?.content) + e.values.flatMap(::eventIds)
        is JsonArray -> e.flatMap(::eventIds)
        else -> emptyList()
    }
}

/** The line at the top of a screen saying what was just done. With an Undo it stays long enough to reach it. */
@Composable
fun ActionBanner(action: LastAction, busy: Boolean, onUndo: suspend () -> Unit) {
    val scope = rememberScreenScope()
    LoadEffect(action.shown) {
        if (action.note != null) {
            delay(if (action.canUndo) UNDO_MILLIS else NOTE_MILLIS)
            action.clear()
        }
    }
    val note = action.note ?: return
    Div(attrs = { classes("banner", "row"); attr("role", "status") }) {
        Span(attrs = { classes("grow") }) { Text(note) }
        if (action.canUndo) Button(attrs = { classes("btn", "text"); if (busy) disabled(); onClick { scope.launch { onUndo() } } }) { Text("Undo") }
    }
}

private const val NOTE_MILLIS = 3_000L
private const val UNDO_MILLIS = 10_000L
