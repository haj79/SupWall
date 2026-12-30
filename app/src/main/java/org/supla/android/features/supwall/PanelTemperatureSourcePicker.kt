package org.supla.android.features.supwall

// SPDX-License-Identifier: GPL-2.0-or-later

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow

@Composable
internal fun PanelTemperatureSourcePicker(
  title: String,
  sourceId: String,
  sources: List<PanelTemperatureSource>,
  enabled: Boolean,
  onSelect: (String) -> Unit
) {
  var expanded by remember { mutableStateOf(false) }
  val selected = sources.firstOrNull { it.id == sourceId }
  Text(title)
  Box(Modifier.fillMaxWidth()) {
    OutlinedButton(onClick = { expanded = true }, enabled = enabled, modifier = Modifier.fillMaxWidth()) {
      Text(selected?.label ?: androidx.compose.ui.res.stringResource(org.supla.android.R.string.supwall_saver_source_unavailable), maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
    DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
      sources.forEach { source ->
        DropdownMenuItem(
          text = { Text(source.label) },
          onClick = {
            expanded = false
            onSelect(source.id)
          }
        )
      }
    }
  }
}
