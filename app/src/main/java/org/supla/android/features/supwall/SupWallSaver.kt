package org.supla.android.features.supwall

// SPDX-License-Identifier: GPL-2.0-or-later
// Settings extracted from SUPLA(t)/LocalPanelScreen.kt; no hardware-specific backlight operations.

import android.app.TimePickerDialog
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import org.supla.android.R
import org.supla.android.data.source.local.entity.custom.ChannelWithChildren
import org.supla.core.shared.data.model.general.SuplaFunction
import java.util.Locale

@Composable
internal fun SupWallSaver(
  channels: List<SupWallChannel>,
  content: @Composable (Modifier, () -> Unit) -> Unit
) {
  val context = LocalContext.current
  val prefs = remember(context) { PanelScreensaverPreferences(context.applicationContext) }
  var enabled by remember { mutableStateOf(prefs.enabled) }
  var minutes by remember { mutableStateOf(prefs.minutes) }
  var brightness by remember { mutableStateOf(prefs.brightness) }
  var nightEnabled by remember { mutableStateOf(prefs.nightEnabled) }
  var nightStart by remember { mutableStateOf(prefs.nightStart) }
  var nightEnd by remember { mutableStateOf(prefs.nightEnd) }
  var indoor by remember { mutableStateOf(prefs.indoorSource) }
  var outdoor by remember { mutableStateOf(prefs.outdoorSource) }
  var settings by remember { mutableStateOf(false) }
  val entryPoint = remember(context) { supWallChannelEntryPoint(context) }
  val sources = remember(channels, entryPoint) {
    channels.filter {
      it.entity.function == SuplaFunction.THERMOMETER || it.entity.function == SuplaFunction.HUMIDITY_AND_TEMPERATURE
    }.map { channel ->
      val value = if (channel.online) runCatching {
        entryPoint.channelValue().invoke<Double>(ChannelWithChildren(channel.entity))
      }.getOrNull() else null
      PanelTemperatureSource(
        PanelTemperatureSourceId.supla(channel.entity.profileId, channel.entity.remoteId),
        listOf("SUPLA", channel.location, channel.name).filter { it.isNotBlank() }.joinToString(" · "),
        panelTemperatureText(value)
      )
    }
  }
  val none = PanelTemperatureSource(PanelTemperatureSourceId.NONE, stringResource(R.string.supwall_saver_hide))
  val weather = PanelTemperatureSource(PanelTemperatureSourceId.WEATHER, stringResource(R.string.supwall_weather))
  val indoorChoices = listOf(none) + sources
  val outdoorChoices = listOf(none, weather) + sources
  val temperatures = resolvePanelTemperatures(indoor, outdoor, sources, SupWallWeatherService.load(context) != null)
  PanelScreensaverHost(enabled && !settings, minutes, brightness, temperatures,
    weatherRefreshToken = 0, nightEnabled = nightEnabled, nightStart = nightStart, nightEnd = nightEnd)

  // Observe touches in the dashboard only, without consuming events or modifying MainActivity.
  content(Modifier.pointerInput(Unit) {
    awaitPointerEventScope {
      while (true) {
        val event = awaitPointerEvent(PointerEventPass.Initial)
        if (event.changes.any { it.pressed }) PanelIdleClock.touch()
      }
    }
  }) { settings = true }

  if (settings) {
    AlertDialog(
      onDismissRequest = { settings = false },
      title = { Text(stringResource(R.string.supwall_saver)) },
      text = {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
          verticalArrangement = Arrangement.spacedBy(8.dp)) {
          Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.supwall_saver_enable), Modifier.weight(1f))
            Switch(checked = enabled, onCheckedChange = { enabled = it; prefs.enabled = it })
          }
          PanelTemperatureSourcePicker(stringResource(R.string.supwall_saver_indoor), indoor, indoorChoices, enabled) {
            indoor = it; prefs.indoorSource = it
          }
          PanelTemperatureSourcePicker(stringResource(R.string.supwall_saver_outdoor), outdoor, outdoorChoices, enabled) {
            outdoor = it; prefs.outdoorSource = it
          }
          Text(stringResource(R.string.supwall_saver_idle, minutes))
          Slider(value = minutes.toFloat(), onValueChange = { minutes = it.toInt().coerceIn(1, 30) },
            onValueChangeFinished = { prefs.minutes = minutes }, valueRange = 1f..30f, steps = 28, enabled = enabled)
          Text(stringResource(R.string.supwall_saver_brightness, brightness))
          Slider(value = brightness.toFloat(), onValueChange = { brightness = it.toInt().coerceIn(0, 100) },
            onValueChangeFinished = { prefs.brightness = brightness }, valueRange = 0f..100f, enabled = enabled)
          Text(stringResource(R.string.supwall_saver_black), style = MaterialTheme.typography.bodySmall)
          Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.supwall_saver_night), Modifier.weight(1f))
            Switch(checked = nightEnabled, enabled = enabled,
              onCheckedChange = { nightEnabled = it; prefs.nightEnabled = it })
          }
          Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            SaverTimeButton(stringResource(R.string.supwall_saver_from), nightStart, enabled && nightEnabled, Modifier.weight(1f)) {
              nightStart = it; prefs.nightStart = it
            }
            SaverTimeButton(stringResource(R.string.supwall_saver_to), nightEnd, enabled && nightEnabled, Modifier.weight(1f)) {
              nightEnd = it; prefs.nightEnd = it
            }
          }
          if (nightEnabled && nightStart == nightEnd) {
            Text(stringResource(R.string.supwall_saver_different_times), style = MaterialTheme.typography.bodySmall)
          }
        }
      },
      confirmButton = { TextButton(onClick = { settings = false }) { Text(stringResource(R.string.supwall_done)) } }
    )
  }
}

@Composable
private fun SaverTimeButton(label: String, minuteOfDay: Int, enabled: Boolean, modifier: Modifier, onSave: (Int) -> Unit) {
  val context = LocalContext.current
  Column(modifier) {
    Text(label, style = MaterialTheme.typography.bodySmall)
    OutlinedButton(enabled = enabled, onClick = {
      TimePickerDialog(context, { _, h, m -> onSave(h * 60 + m) }, minuteOfDay / 60, minuteOfDay % 60, true).show()
    }, modifier = Modifier.fillMaxWidth()) {
      Text(String.format(Locale.getDefault(), "%02d:%02d", minuteOfDay / 60, minuteOfDay % 60))
    }
  }
}
