package org.supla.android.features.supwall
// GPL-2.0-or-later. Extracted from SUPLA(t)/LocalPanelScreen.kt.
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.*
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.*
import androidx.compose.ui.unit.*
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.delay
import kotlin.math.*
import org.supla.android.R
import org.supla.android.features.localpanel.*
import org.supla.android.data.source.remote.hvac.SuplaHvacThermometerType

import androidx.compose.ui.platform.LocalContext

@Composable
internal fun ZigbeeTrvLinkedSensors(details: ZigbeeDevice, controller: ZigbeeController) {
  val state by controller.state.collectAsState()
  val context = LocalContext.current
  val revision = rememberPanelPreferenceRevision("suplat_zigbee_trv_links_v1")
  var localRevision by remember(details.eui64) { mutableIntStateOf(0) }
  val links = remember(details.eui64, revision, localRevision) { controller.trvThermometerLinks(details.eui64) }
  val binding = remember(details.eui64, revision, localRevision) { controller.trvWindowBinding(details.eui64) }
  fun trvLinkEui(trv: ZigbeeDevice, role: String): String? = if (role == "window") binding.assigned else links.main
  fun trvLinkedSensor(trv: ZigbeeDevice, window: Boolean): ZigbeeDevice? {
    val eui = if (window) binding.assigned else links.auxiliary?.takeUnless { links.auxiliaryType == SuplaHvacThermometerType.NOT_SET || it.equals(links.main ?: trv.eui64, true) }
    return state.devices.firstOrNull { it.eui64.equals(eui, true) && (if (window) it.isTrvWindowSensor else it.isTrvTemperatureSensor || it.eui64.equals(trv.eui64, true)) }
  }
  fun setTrvLinkedSensor(trv: ZigbeeDevice, window: Boolean, sensor: ZigbeeDevice?) {
    if (window) controller.setTrvWindowSensor(trv.eui64, sensor?.eui64) else controller.setTrvAuxiliarySensor(trv.eui64, sensor?.eui64)
    localRevision++
  }
  val zigbeeNamePrefs = context.getSharedPreferences("suplat_zigbee_device_names_v1", android.content.Context.MODE_PRIVATE)
  if (details.isThermostat) {
    Text("Czujniki powiązane", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
    for (window in listOf(false, true)) {
      var expanded by remember(details.eui64, window) { mutableStateOf(false) }
      val linked = trvLinkedSensor(details, window)
      val mainEui = trvLinkEui(details, "main") ?: details.eui64
      val candidates = state.devices.filter {
        if (window) it.isTrvWindowSensor
        else !it.eui64.equals(mainEui, true) &&
          (it.isTrvTemperatureSensor || it.eui64.equals(details.eui64, true))
      }
      fun sensorName(sensor: ZigbeeDevice): String =
        zigbeeNamePrefs.getString("name_${sensor.eui64.uppercase()}", "").orEmpty()
          .ifBlank { listOfNotNull(sensor.manufacturerName, sensor.modelId).joinToString(" ").ifBlank { sensor.eui64.takeLast(8) } }
      var menuWidth by remember(details.eui64, window) { mutableStateOf(0) }
      val density = LocalDensity.current
      Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(if (window) "Czujnik otwarcia okna" else "Termometr dodatkowy",
          modifier = Modifier.weight(0.38f))
        Box(Modifier.weight(0.62f)) {
          OutlinedButton(onClick = { expanded = true },
            modifier = Modifier.fillMaxWidth().onSizeChanged { menuWidth = it.width }) {
            val savedWindow = if (window) trvLinkEui(details, "window") else null
            Text(linked?.let { sensorName(it) }
              ?: savedWindow?.let { "Niedostępny (${it.takeLast(8)})" }
              ?: "Nieprzypisany",
              modifier = Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis)
            Icon(Icons.Filled.PlayArrow, contentDescription = "Wybierz",
              modifier = Modifier.size(20.dp).rotate(90f))
          }
          DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false },
            modifier = if (menuWidth > 0) Modifier.width(with(density) { menuWidth.toDp() })
              else Modifier.widthIn(min = 200.dp)) {
            DropdownMenuItem(text = { Text("Nieprzypisany") }, onClick = {
              expanded = false; setTrvLinkedSensor(details, window, null)
            })
            candidates.forEach { sensor ->
              DropdownMenuItem(text = { Text(sensorName(sensor)) }, onClick = {
                expanded = false; setTrvLinkedSensor(details, window, sensor)
              })
            }
          }
        }
      }
    }
    if (trvLinkEui(details, "window") != null) {
      var savedDelay by remember(details.eui64) {
        mutableStateOf(controller.trvWindowDelay(details.eui64))
      }
      var delayText by remember(details.eui64) { mutableStateOf(savedDelay.toString()) }
      var saveFailed by remember(details.eui64) { mutableStateOf(false) }
      var delaySavedNow by remember(details.eui64) { mutableStateOf(false) }
      val seconds = delayText.toIntOrNull()
      OutlinedTextField(
        value = delayText, onValueChange = {
          delayText = it.filter(Char::isDigit).take(3)
          saveFailed = false
        },
        label = { Text("Czas od otwarcia okna (s)") },
        singleLine = true, isError = seconds == null || seconds !in 0..600,
        modifier = Modifier.fillMaxWidth()
      )
      if (seconds != savedDelay || saveFailed) {
        Button(enabled = seconds != null && seconds in 0..600, onClick = {
          seconds?.let {
            saveFailed = !controller.setTrvWindowDelay(details.eui64, it) ||
              controller.trvWindowDelay(details.eui64) != it
            if (!saveFailed) {
              savedDelay = it
              delayText = it.toString()
              delaySavedNow = true
            }
          }
        }) { Text("Zapisz") }
        if (saveFailed) Text("Nie udało się zapisać czasu.", color = MaterialTheme.colorScheme.error)
      } else {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
          Icon(Icons.Default.Check, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
          Text(if (delaySavedNow) "Zapisano: $savedDelay s" else "Ustawiono: $savedDelay s",
            color = MaterialTheme.colorScheme.primary,
            fontWeight = FontWeight.Bold)
        }
      }
      Text("0–600 s. Po tym czasie następuje wstrzymanie termostatu. Ochrona przeciwzamrożeniowa ma pierwszeństwo.",
        style = MaterialTheme.typography.bodySmall)
    }
    HorizontalDivider()
  }
}
