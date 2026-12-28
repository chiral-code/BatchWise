package io.github.wellnoted.batchwise.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.NotificationsOff
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import io.github.wellnoted.batchwise.data.ThawWorker
import io.github.wellnoted.batchwise.ui.theme.Card

/** The phone's own page for this app's notifications. */
internal fun Context.openNotificationSettings() = startActivity(
    Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
)

/**
 * Says the phone won't remind about [what] and turns the reminders on: Android's own question where it still asks, else
 * its notification settings. Shows nothing while they're on. Checked again on coming back from those settings.
 */
@Composable
internal fun RemindersOff(what: String, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    var on by remember { mutableStateOf(ThawWorker.canRemind(context)) }
    LifecycleResumeEffect(Unit) {
        on = ThawWorker.canRemind(context)
        onPauseOrDispose { }
    }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        on = ThawWorker.canRemind(context)
        // Refused before for good: Android answers no without asking, so its settings are the only way left.
        val asksAgain = context.findActivity()?.shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS) == true
        if (!on && (granted || !asksAgain)) context.openNotificationSettings()
    }
    if (on) return
    Card(modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer)) {
        Row(Modifier.padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Icon(Icons.Outlined.NotificationsOff, null)
            Text("Reminders are off, so this phone won't tell you $what.", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
            TextButton(colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.onTertiaryContainer), onClick = {
                val granted = Build.VERSION.SDK_INT < 33 || context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == android.content.pm.PackageManager.PERMISSION_GRANTED
                if (granted) context.openNotificationSettings() else ask.launch(Manifest.permission.POST_NOTIFICATIONS)
            }) { Text("Turn on") }
        }
    }
}
