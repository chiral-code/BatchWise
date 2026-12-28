package io.github.wellnoted.batchwise.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import io.github.wellnoted.batchwise.data.Updates
import io.github.wellnoted.batchwise.update.UpdateStatus
import io.github.wellnoted.batchwise.update.Updater
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/** The installed version, whether newer ones install by themselves, and checking or updating by hand. */
@Composable
fun UpdatesScreen(onBack: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val c = appContainer()
    val status by Updater.status.collectAsState()
    val data by rememberQuery { Updates.automatic(store) to Updates.available(store) }
    val installed = remember { Updater.installedVersion(context) }
    val working = status == UpdateStatus.Checking || status == UpdateStatus.Downloading || status == UpdateStatus.Installing
    SettingsPage(SettingsCategory.Updates.title, onBack) {
        val (automatic, release) = data ?: return@SettingsPage item { Loading() }
        item {
            SettingsGroup {
                SettingSwitch(
                    Icons.Filled.SystemUpdate, Tint.Sky, "Automatic updates",
                    "Looks on GitHub once a day and installs new versions while you aren't using the app. Android may ask you to confirm.",
                    automatic,
                ) { on -> c.background.launch { Updates.setAutomatic(c.store, on) } }
            }
        }
        item {
            SettingsGroup {
                Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        if (release == null) "You have version $installed" else "Version ${release.version} is available",
                        style = MaterialTheme.typography.titleMedium,
                    )
                    if (release != null) Text(
                        "You have $installed. Updating closes the app and keeps your data.",
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    when (val s = status) {
                        UpdateStatus.Checking -> Progress("Checking…")
                        UpdateStatus.UpToDate -> Text("That's the latest version.", style = MaterialTheme.typography.bodyMedium)
                        UpdateStatus.Downloading -> Progress("Downloading…")
                        UpdateStatus.Installing -> Progress("Installing…")
                        is UpdateStatus.Failed -> Text(s.message, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
                        UpdateStatus.Idle -> {}
                    }
                    if (release != null) Button(
                        onClick = { c.background.launch(Dispatchers.IO) { Updater.install(context, release) } },
                        enabled = !working,
                    ) { Text("Update now") }
                    OutlinedButton(
                        onClick = { c.background.launch(Dispatchers.IO) { Updater.checkNow(context) } },
                        enabled = !working,
                    ) { Text("Check now") }
                }
            }
        }
    }
}

@Composable
private fun Progress(label: String) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(label, style = MaterialTheme.typography.bodyMedium)
        LinearProgressIndicator(Modifier.fillMaxWidth())
    }
}
