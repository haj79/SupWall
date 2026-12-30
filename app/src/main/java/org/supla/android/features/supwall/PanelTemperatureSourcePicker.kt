package org.supla.android.features.supwall

// SPDX-License-Identifier: GPL-2.0-or-later

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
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
  var anchorWidthPx by remember { mutableIntStateOf(0) }
  val density = LocalDensity.current
  val selected = sources.firstOrNull { it.id == sourceId }
  Text(title)
  Box(Modifier.fillMaxWidth().onSizeChanged { anchorWidthPx = it.width }) {
    OutlinedButton(onClick = { expanded = true }, enabled = enabled, modifier = Modifier.fillMaxWidth()) {
      Text(selected?.label ?: androidx.compose.ui.res.stringResource(org.supla.android.R.string.supwall_saver_source_unavailable), maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
    DropdownMenu(
      expanded = expanded,
      onDismissRequest = { expanded = false },
      modifier = if (anchorWidthPx > 0) Modifier.width(with(density) { anchorWidthPx.toDp() }) else Modifier
    ) {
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
