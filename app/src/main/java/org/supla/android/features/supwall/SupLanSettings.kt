package org.supla.android.features.supwall

// SPDX-License-Identifier: GPL-2.0-or-later

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

@Composable
internal fun SupLanSettings() {
  val context = LocalContext.current
  LaunchedEffect(context) { SupLanDiscovery.initialize(context) }
  val state by SupLanDiscovery.state.collectAsState()
  Card(
    modifier = Modifier.fillMaxWidth(),
    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    elevation = CardDefaults.cardElevation(defaultElevation = 4.dp)
  ) {
    Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
      Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween) {
        Text("SupLAN", style = MaterialTheme.typography.titleLarge,
          fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
        Switch(checked = state.enabled, onCheckedChange = { SupLanDiscovery.setEnabled(context, it) },
          modifier = Modifier.semantics { contentDescription = "SupLAN" })
      }
      if (state.enabled) {
        val status = when (state.phase) {
          SupLanDiscoveryPhase.OFF -> "Wyłączony"
          SupLanDiscoveryPhase.STARTING -> "Uruchamianie nasłuchu…"
          SupLanDiscoveryPhase.WAITING_FOR_NETWORK -> "Oczekiwanie na Wi-Fi lub Ethernet"
          SupLanDiscoveryPhase.LISTENING -> "Nasłuch lokalny • 239.255.201.6:2016"
          SupLanDiscoveryPhase.ERROR -> "Błąd nasłuchu • ponawianie"
        }
        Text(status, style = MaterialTheme.typography.bodyMedium)
        Text("Ramki LOCATE (v1): ${state.locateFrames}", style = MaterialTheme.typography.bodyMedium)
        state.lastSource?.let { Text("Ostatni nadawca: $it", style = MaterialTheme.typography.bodySmall) }
        state.error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
        Text("Diagnostyka wykrywania; bez autoryzacji i odczytu kanałów.",
          color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
      }
    }
  }
}
