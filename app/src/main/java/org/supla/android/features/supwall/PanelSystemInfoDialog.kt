package org.supla.android.features.supwall

// System Info port from SUPLA(t); reboot remains a separate confirmed root-only action.
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.supla.android.BuildConfig
import org.supla.android.features.localpanel.SystemController

@Composable
internal fun PanelSystemInfoDialog(onDismiss: () -> Unit) {
  val system = remember { SystemController() }
  val scope = rememberCoroutineScope()
  PanelFormDialog(onDismissRequest = onDismiss) {
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
      Column(Modifier.padding(20.dp)) {
        Text("System Info", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
        Spacer(Modifier.size(12.dp))
        var showConfirm by remember { mutableStateOf(false) }
        var restarting by remember { mutableStateOf(false) }
        val lastError by system.lastError.collectAsState()
        Text("SupWall Panel Lite · ${BuildConfig.VERSION_CODE}", style = MaterialTheme.typography.bodyMedium)
        Text("Bazowa aplikacja SUPLA: ${BuildConfig.VERSION_NAME}", style = MaterialTheme.typography.bodySmall,
          modifier = Modifier.padding(bottom = 8.dp))
        Button(colors = panelFormActionColors(), enabled = !restarting, onClick = { showConfirm = true }) {
          Text("Restart tabletu")
        }
        lastError?.let { Text(it, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 4.dp)) }
        if (showConfirm) {
          PanelFormAlertDialog(
            onDismissRequest = { showConfirm = false },
            title = { Text("Na pewno zrestartować tablet?") },
            text = { Text("Tablet uruchomi się ponownie za kilka sekund. Wymaga uprawnień root.") },
            confirmButton = {
              Button(colors = panelFormActionColors(), onClick = {
                showConfirm = false
                restarting = true
                scope.launch {
                  try { withContext(Dispatchers.IO) { system.rebootDevice() } }
                  finally { restarting = false }
                }
              }) { Text("Restartuj") }
            },
            dismissButton = { OutlinedButton(onClick = { showConfirm = false }) { Text("Anuluj") } }
          )
        }
        Button(colors = panelFormActionColors(), onClick = onDismiss, modifier = Modifier.fillMaxWidth().padding(top = 12.dp)) {
          Text("Zamknij")
        }
      }
    }
  }
}
