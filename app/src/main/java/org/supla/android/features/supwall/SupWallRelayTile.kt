package org.supla.android.features.supwall

// SPDX-License-Identifier: GPL-2.0-or-later
// Port of DashboardRelayTile in SUPLA(t)/TouchDashboard.kt.

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.supla.android.R
import timber.log.Timber

@Composable
internal fun SupWallRelayTile(channel: SupWallChannel, editing: Boolean) {
  val context = LocalContext.current
  val entryPoint = remember(context) { supWallChannelEntryPoint(context) }
  val scope = rememberCoroutineScope()
  val prefs = remember(context) { context.getSharedPreferences("supwall_channel_names_v1", android.content.Context.MODE_PRIVATE) }
  var alias by remember(channel.widgetId) { mutableStateOf(prefs.getString(channel.widgetId, "").orEmpty()) }
  var renaming by remember { mutableStateOf(false) }
  var proposed by remember { mutableStateOf("") }
  var error by remember(channel.widgetId) { mutableStateOf(false) }
  var busy by remember(channel.widgetId) { mutableStateOf(false) }
  val name = alias.ifBlank { channel.name }
  val checked = channel.on
  val available = channel.online && !editing && !busy

  Card(modifier = Modifier.fillMaxSize(),
    colors = CardDefaults.cardColors(containerColor =
      if (checked && channel.online) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface),
    elevation = CardDefaults.cardElevation(defaultElevation = 4.dp)) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
      val compact = maxWidth < 220.dp
      Column(modifier = Modifier.fillMaxSize().padding(start = 14.dp, end = 8.dp, top = 12.dp, bottom = 8.dp),
        verticalArrangement = Arrangement.SpaceBetween) {
        Row(verticalAlignment = Alignment.CenterVertically) {
          Icon(painterResource(R.drawable.ic_power_button), contentDescription = null,
            tint = if (checked && channel.online) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(23.dp))
          Spacer(modifier = Modifier.width(6.dp))
          Text(name, style = if (compact) MaterialTheme.typography.titleMedium else MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
          IconButton(onClick = { proposed = alias; renaming = true }, modifier = Modifier.size(36.dp), enabled = !editing) {
            Icon(painterResource(R.drawable.pencil), contentDescription = stringResource(R.string.supwall_rename_channel))
          }
        }
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
          Text(stringResource(if (!channel.online) R.string.supwall_channel_offline else if (checked)
            R.string.supwall_channel_on else R.string.supwall_channel_off),
            style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f))
          Switch(checked = checked && channel.online, enabled = available, onCheckedChange = { on ->
            if (!available) return@Switch
            busy = true
            scope.launch {
              try { entryPoint.setRelay(channel, on) }
              catch (e: CancellationException) { throw e }
              catch (e: Throwable) { Timber.w(e, "SupWall relay action failed"); error = true }
              finally { busy = false }
            }
          })
        }
      }
    }
  }
  if (renaming) {
    AlertDialog(
      onDismissRequest = { renaming = false },
      title = { Text(stringResource(R.string.supwall_rename_channel)) },
      text = {
        OutlinedTextField(value = proposed, onValueChange = { proposed = it }, singleLine = true,
          placeholder = { Text(channel.name) })
      },
      confirmButton = { TextButton(onClick = {
        alias = proposed.trim()
        prefs.edit().putString(channel.widgetId, alias).apply()
        renaming = false
      }) { Text(stringResource(R.string.supwall_done)) } },
      dismissButton = { TextButton(onClick = { renaming = false }) { Text(stringResource(R.string.supwall_cancel)) } }
    )
  }
  if (error) {
    AlertDialog(onDismissRequest = { error = false },
      title = { Text(stringResource(R.string.supwall_channel_action_error)) },
      confirmButton = { TextButton(onClick = { error = false }) { Text(stringResource(android.R.string.ok)) } })
  }
}
