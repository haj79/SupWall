package org.supla.android.features.supwall

// SPDX-License-Identifier: GPL-2.0-or-later
// Adaptation of SUPLA(t) ZigbeeLightControlDialog; SUPLA carries separate white/RGB levels and CCT percentage.

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.supla.android.R
import timber.log.Timber
import java.util.Locale

@Composable
internal fun SupWallLightTile(channel: SupWallChannel, editing: Boolean) {
  val context = LocalContext.current
  val commands = remember(context) { supWallChannelEntryPoint(context) }
  val scope = rememberCoroutineScope()
  var dialog by remember(channel.widgetId) { mutableStateOf(false) }
  var error by remember(channel.widgetId) { mutableStateOf(false) }
  var busy by remember(channel.widgetId) { mutableStateOf(false) }
  val available = channel.online && !editing && !busy
  fun send(action: suspend SupWallChannelEntryPoint.() -> Unit) {
    if (!available) return
    busy = true
    scope.launch {
      try { commands.action() }
      catch (e: CancellationException) { throw e }
      catch (e: Throwable) { Timber.w(e, "SupWall light action failed"); error = true }
      finally { busy = false }
    }
  }
  Card(
    modifier = Modifier.fillMaxSize(),
    colors = CardDefaults.cardColors(containerColor =
      if (channel.on && channel.online) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface),
    elevation = CardDefaults.cardElevation(defaultElevation = 4.dp)
  ) {
    Column(Modifier.fillMaxSize().padding(start = 14.dp, end = 8.dp, top = 12.dp, bottom = 8.dp),
      verticalArrangement = Arrangement.SpaceBetween) {
      Row(Modifier.fillMaxWidth().clickable(enabled = !editing) { dialog = true },
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        LightIcon(channel, Modifier.size(30.dp))
        Text(channel.name, modifier = Modifier.weight(1f), fontWeight = FontWeight.Bold,
          style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
      }
      Text(stringResource(if (!channel.online) R.string.supwall_channel_offline else if (channel.on)
        R.string.supwall_channel_on else R.string.supwall_channel_off), style = MaterialTheme.typography.bodyMedium)
      Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween) {
        TextButton(onClick = { dialog = true }, enabled = !editing, contentPadding = PaddingValues(0.dp)) {
          Text(stringResource(R.string.supwall_light_control), maxLines = 1)
        }
        Switch(checked = channel.on && channel.online, enabled = available,
          onCheckedChange = { on -> send { setLightPower(channel, on) } })
      }
    }
  }
  if (dialog && !editing) {
    SupWallLightControlDialog(channel, available, onDismiss = { dialog = false },
      onPower = { send { setLightPower(channel, !channel.on) } },
      onWhite = { value -> send { setLightValues(channel, brightness = value) } },
      onCct = { value -> send { setLightValues(channel, cct = value) } },
      onRgbBrightness = { value -> send { setLightValues(channel, rgbBrightness = value) } },
      onColor = { color, level -> send {
        setLightValues(channel, rgbBrightness = level, color = color.toArgb().toLong())
      } })
  }
  if (error) {
    AlertDialog(onDismissRequest = { error = false },
      title = { Text(stringResource(R.string.supwall_channel_action_error)) },
      confirmButton = { TextButton(onClick = { error = false }) { Text(stringResource(android.R.string.ok)) } })
  }
}

@Composable
private fun LightIcon(channel: SupWallChannel, modifier: Modifier) {
  val icon = if (channel.rgb) {
    if (channel.on) R.drawable.fnc_rgb_on else R.drawable.fnc_rgb_off
  } else {
    if (channel.on) R.drawable.fnc_dimmer_on else R.drawable.fnc_dimmer_off
  }
  Icon(painterResource(icon), contentDescription = null, tint = Color.Unspecified, modifier = modifier)
}

@Composable
private fun SupWallLightControlDialog(
  channel: SupWallChannel, available: Boolean, onDismiss: () -> Unit,
  onPower: () -> Unit, onWhite: (Int) -> Unit, onCct: (Int) -> Unit,
  onRgbBrightness: (Int) -> Unit, onColor: (Color, Int) -> Unit
) {
  val value = channel.lightValue
  var brightness by remember(channel.widgetId) { mutableStateOf(value.brightness.coerceIn(1, 100).toFloat()) }
  var rgbBrightness by remember(channel.widgetId) { mutableStateOf(value.colorBrightness.coerceIn(1, 100).toFloat()) }
  var cct by remember(channel.widgetId) { mutableStateOf(value.cct.toFloat()) }
  var dimmerDragging by remember(channel.widgetId) { mutableStateOf(false) }
  var rgbDragging by remember(channel.widgetId) { mutableStateOf(false) }
  var cctDragging by remember(channel.widgetId) { mutableStateOf(false) }
  LaunchedEffect(value.brightness) { if (!dimmerDragging && value.brightness > 0) brightness = value.brightness.toFloat() }
  LaunchedEffect(value.colorBrightness) { if (!rgbDragging && value.colorBrightness > 0) rgbBrightness = value.colorBrightness.toFloat() }
  LaunchedEffect(value.cct) { if (!cctDragging) cct = value.cct.toFloat() }

  Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
    Card(modifier = Modifier.fillMaxWidth(0.94f).widthIn(max = 640.dp),
      colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
      Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(12.dp)) {
          LightIcon(channel, Modifier.size(56.dp))
          Column(Modifier.weight(1f)) {
            Text(channel.name, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
            Text(channel.location, style = MaterialTheme.typography.bodySmall)
            Text(if (channel.online) "SUPLA Online" else "SUPLA Offline",
              style = MaterialTheme.typography.labelSmall,
              color = if (channel.online) Color(0xFF42A35F) else Color(0xFFD64545))
          }
          IconButton(onClick = onPower, enabled = available) {
            Icon(painterResource(R.drawable.ic_power_button),
              contentDescription = stringResource(if (channel.on) R.string.supwall_channel_off else R.string.supwall_channel_on),
              tint = if (channel.on) Color(0xFF35D65A) else MaterialTheme.colorScheme.onSurfaceVariant,
              modifier = Modifier.size(30.dp))
          }
        }
        HorizontalDivider()
        if (channel.white) {
          Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
            Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
              Text("Dimmer", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
              Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(stringResource(R.string.supwall_light_brightness)); Text("${brightness.toInt()}%")
              }
              Slider(value = brightness, onValueChange = { dimmerDragging = true; brightness = it },
                valueRange = 1f..100f, enabled = available,
                onValueChangeFinished = { dimmerDragging = false; onWhite(brightness.toInt()) })
              if (channel.cct) {
                Text(stringResource(R.string.supwall_light_temperature), style = MaterialTheme.typography.titleMedium,
                  fontWeight = FontWeight.SemiBold)
                Text("${cct.toInt()}%", style = MaterialTheme.typography.bodySmall)
                Box(Modifier.fillMaxWidth().height(10.dp).clip(CircleShape)
                  .background(Brush.horizontalGradient(listOf(Color(0xFFE0EEFF), Color(0xFFFFEDCF), Color(0xFFFFB45C)))))
                Slider(value = cct, onValueChange = { cctDragging = true; cct = it },
                  valueRange = 0f..100f, enabled = available,
                  onValueChangeFinished = { cctDragging = false; onCct(cct.toInt()) })
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                  // SUPLA defines 0 as cool white and 100 as warm white, without an absolute kelvin range.
                  OutlinedButton(enabled = available, onClick = { cct = 100f; onCct(100) }) {
                    Text(stringResource(R.string.supwall_light_warm))
                  }
                  OutlinedButton(enabled = available, onClick = { cct = 0f; onCct(0) }) {
                    Text(stringResource(R.string.supwall_light_cool))
                  }
                }
              }
            }
          }
        }
        if (channel.rgb) {
          Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
            Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
              Text("RGB", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
              Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(stringResource(R.string.supwall_light_rgb_brightness)); Text("${rgbBrightness.toInt()}%")
              }
              Slider(value = rgbBrightness, onValueChange = { rgbDragging = true; rgbBrightness = it },
                valueRange = 1f..100f, enabled = available,
                onValueChangeFinished = { rgbDragging = false; onRgbBrightness(rgbBrightness.toInt()) })
              val actual = Color(value.rgb or 0xFF000000.toInt())
              Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Box(Modifier.size(44.dp).clip(CircleShape)
                  .background(if (value.colorBrightness > 0) actual else MaterialTheme.colorScheme.surface)
                  .border(2.dp, MaterialTheme.colorScheme.onSurface, CircleShape))
                Column {
                  Text(stringResource(R.string.supwall_light_current_color), fontWeight = FontWeight.SemiBold)
                  Text(if (value.colorBrightness > 0) String.format(Locale.ROOT, "#%06X", value.rgb)
                    else stringResource(R.string.supwall_channel_off), style = MaterialTheme.typography.bodySmall)
                }
              }
              Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                listOf(
                  R.string.supwall_light_red to Color.Red, R.string.supwall_light_green to Color.Green,
                  R.string.supwall_light_blue to Color.Blue, R.string.supwall_light_yellow to Color.Yellow,
                  R.string.supwall_light_purple to Color(0xFFAA00FF)
                ).forEach { (label, color) ->
                  val matches = value.colorBrightness > 0 && value.rgb == (color.toArgb() and 0xFFFFFF)
                  Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Box(Modifier.size(40.dp).clip(CircleShape).background(color)
                      .then(if (matches) Modifier.border(3.dp, MaterialTheme.colorScheme.onSurface, CircleShape) else Modifier)
                      .clickable(enabled = available) { onColor(color, rgbBrightness.toInt()) },
                      contentAlignment = Alignment.Center) {
                      if (matches) Text("✓", color = if (color.luminance() > 0.5f) Color.Black else Color.White)
                    }
                    Text(stringResource(label), style = MaterialTheme.typography.labelSmall, maxLines = 1)
                  }
                }
              }
            }
          }
        }
        if (!channel.online) Text(stringResource(R.string.supwall_channel_offline), color = MaterialTheme.colorScheme.error)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
          OutlinedButton(onClick = onDismiss) { Text(stringResource(R.string.supwall_done)) }
        }
      }
    }
  }
}
