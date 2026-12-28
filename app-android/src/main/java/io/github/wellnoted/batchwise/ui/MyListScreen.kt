package io.github.wellnoted.batchwise.ui

import android.content.Intent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.RadioButtonUnchecked
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import io.github.wellnoted.batchwise.core.backup.MyListItem
import io.github.wellnoted.batchwise.data.MyList
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The person's own shopping list: what they type, and nothing from any household's plan or kitchen. */
@Composable
internal fun MyListScreen(switcher: @Composable () -> Unit) {
    val c = appContainer()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val items by rememberQuery { MyList.items(store) }
    var renaming by remember { mutableStateOf<MyListItem?>(null) }

    fun edit(message: String?, change: () -> MyList.Edit) = scope.launch {
        val done = withContext(Dispatchers.IO) { change() }
        if (message != null) UndoBus.offer(message) { done.undo(); null }
    }

    ScreenScaffold("Shopping list", inbox = true) { pad ->
        Column(Modifier.fillMaxSize().padding(pad)) {
            switcher()
            AddItemRow { name -> edit(null) { MyList.add(c.store, name) } }
            val all = items ?: return@Column Loading()
            if (all.isEmpty()) return@Column EmptyState("Your own list", "Add things to buy that aren't for the household. Only you see this list: it stays on this phone.")
            val done = all.filter { it.checked }
            Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    if (done.isEmpty()) "Only on this phone" else "${done.size} of ${all.size} checked", Modifier.weight(1f),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (done.isNotEmpty()) TextButton(onClick = {
                    edit("Removed ${done.size} checked item${if (done.size == 1) "" else "s"}") { MyList.remove(c.store, done.map { it.id }.toSet()) }
                }) { Text("Remove checked") }
                IconButton(onClick = {
                    context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, MyList.asText(all)), "Share shopping list"))
                }) { Icon(Icons.Outlined.Share, "Share as text") }
            }
            LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp)) {
                items(all, key = { it.id }) { i ->
                    MyListRow(
                        i, onCheck = { on -> edit(null) { MyList.check(c.store, i.id, on) } }, onRename = { renaming = i },
                        onRemove = { edit("Removed ${i.name}") { MyList.remove(c.store, setOf(i.id)) } },
                    )
                }
            }
        }
    }

    renaming?.let { i ->
        var text by remember(i) { mutableStateOf(i.name) }
        AlertDialog(
            onDismissRequest = { renaming = null },
            title = { Text("Edit item") },
            text = { OutlinedTextField(text, { text = it }, singleLine = true, modifier = Modifier.fillMaxWidth()) },
            confirmButton = { TextButton(enabled = text.isNotBlank(), onClick = { renaming = null; edit(null) { MyList.rename(c.store, i.id, text) } }) { Text("Save") } },
            dismissButton = { TextButton(onClick = { renaming = null }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun MyListRow(i: MyListItem, onCheck: (Boolean) -> Unit, onRename: () -> Unit, onRemove: () -> Unit) {
    var menu by remember { mutableStateOf(false) }
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    Row(Modifier.fillMaxWidth().toggleable(i.checked, role = Role.Checkbox, onValueChange = onCheck).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(
            if (i.checked) Icons.Filled.CheckCircle else Icons.Outlined.RadioButtonUnchecked, null, Modifier.padding(12.dp),
            tint = if (i.checked) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline,
        )
        Text(
            i.name, Modifier.weight(1f).padding(vertical = 12.dp), style = MaterialTheme.typography.bodyLarge,
            textDecoration = if (i.checked) TextDecoration.LineThrough else null, color = if (i.checked) muted else MaterialTheme.colorScheme.onSurface,
        )
        IconButton(onClick = { menu = true }) {
            Icon(Icons.Outlined.MoreVert, "More for ${i.name}", tint = muted)
            DropdownMenu(menu, { menu = false }) {
                DropdownMenuItem(text = { Text("Edit") }, onClick = { menu = false; onRename() })
                DropdownMenuItem(text = { Text("Remove") }, onClick = { menu = false; onRemove() })
            }
        }
    }
}
