package org.supla.android.features.localpanel

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.supla.android.R
import org.supla.android.features.supwall.PanelFormAlertDialog
import org.supla.android.features.supwall.panelFormActionColors
import org.supla.android.features.localpanel.bleota.BleOtaEngine
import org.supla.android.features.localpanel.bleota.OtaProtocol


@Composable
internal fun BleOtaForm(image: BlePrepared, eui64: String, onClose: (Boolean) -> Unit) {
  val context = LocalContext.current
  val bleAccent = Color(0xFF2196F3)
  val isTrvZbt = image.model.trim().substringAfterLast(' ').equals("TRV-ZBT", ignoreCase = true)
  val engine = remember(image, eui64) { BleOtaEngine(context, image.installed, isTrvZbt) }
  DisposableEffect(engine) { onDispose { engine.close() } }
  var revision by remember { mutableStateOf(0) }
  LaunchedEffect(engine) { while (true) { delay(250); revision++ } }
  val snapshot = revision
  val scope = rememberCoroutineScope()
  var exporting by remember(engine) { mutableStateOf(false) }
  var exportStatus by remember(engine) { mutableStateOf("") }
  val busy = snapshot.let { engine.busy() } || exporting
  val status = snapshot.let { engine.status() }
  val devices = snapshot.let { engine.devices() }
  var selected by remember(engine, eui64) { mutableStateOf("") }
  var showConfirmation by remember(engine) { mutableStateOf(false) }
  val scanning = snapshot.let { engine.isScanning() }
  val verified = snapshot.let { engine.verified() }
  val probedAddress = snapshot.let { engine.capabilityAddress() }
  val detectedVersion = snapshot.let { engine.detectedVersion() }
  val compatible = selected.isNotBlank() && selected == probedAddress
  val selectedDevice = devices.firstOrNull { it.mac == selected }
  LaunchedEffect(compatible) { if (!compatible) showConfirmation = false }
  fun scan() {
    if (exporting || engine.busy() || engine.verified()) return
    selected = ""
    engine.scan()
  }
  fun select(address: String) {
    if (exporting || engine.verified() || (engine.busy() && !engine.isScanning())) return
    selected = address
    engine.probe(address)
  }
  var diagnostics by remember { mutableStateOf(false) }
  val clipboard = LocalClipboardManager.current
  val permissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
    if (result.values.all { it }) scan()
  }
  PanelFormAlertDialog(
    onDismissRequest = {},
    autoDismiss = false,
    properties = DialogProperties(usePlatformDefaultWidth = false, dismissOnBackPress = false, dismissOnClickOutside = false),
    modifier = Modifier.fillMaxWidth(0.88f),
    title = {
      Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Icon(painterResource(R.drawable.ic_panel_bluetooth_on), contentDescription = null,
          tint = bleAccent, modifier = Modifier.size(24.dp))
        Text("Aktualizacja Bluetooth OTA", fontWeight = FontWeight.Bold, color = bleAccent)
      }
    },
    text = {
      Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(image.model, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
        Text("Wersja Zigbee: ${OtaProtocol.installedName(image.installed)} → ${image.target}", fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
        OutlinedButton(colors = panelFormActionColors(), border = null, enabled = !busy, onClick = {
          exporting = true
          exportStatus = "Zapisywanie plików OTA…"
          scope.launch {
            try {
              val paths = withContext(Dispatchers.IO) { BleOtaExport.save(context.applicationContext, image) }
              exportStatus = paths.joinToString("\n", prefix = "Zapisano:\n")
            } catch (e: kotlinx.coroutines.CancellationException) {
              throw e
            } catch (e: Exception) {
              exportStatus = "Nie zapisano plików OTA: ${e.message ?: "nieznany błąd"}"
            } finally { exporting = false }
          }
        }) { Text("Zapisz pliki OTA") }
        if (exportStatus.isNotBlank()) Text(exportStatus, style = MaterialTheme.typography.bodySmall)
        HorizontalDivider(color = bleAccent, thickness = 2.dp)
        Text(
          if (isTrvZbt)
            "Wybudź wyświetlacz. Krótko naciśnij środkowy przycisk, następnie w ciągu 3 s naciśnij go ponownie i przytrzymaj przez 5 s. Parowanie Zigbee pozostanie bez zmian. Po restarcie krótko naciśnij przycisk."
          else "Krótko naciśnij przycisk urządzenia przed skanowaniem i po restarcie.",
          fontSize = 16.sp, fontWeight = FontWeight.Medium
        )
        Button(enabled = !busy && !verified, colors = panelFormActionColors(), onClick = {
          val required = if (android.os.Build.VERSION.SDK_INT >= 31) arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT) else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
          if (required.all { context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }) scan()
          else permissions.launch(required)
        }) { Text("Szukaj urządzeń BLE", fontSize = 16.sp, fontWeight = FontWeight.SemiBold) }
        if (devices.isNotEmpty()) {
          Text("Wybierz urządzenie — zgodność OTA sprawdzimy automatycznie.", fontSize = 15.sp)
        }
        devices.forEach { device -> key(device.mac) {
          val canSelect = !verified && (!busy || scanning)
          Row(Modifier.fillMaxWidth().clickable(enabled = canSelect) { select(device.mac) }.padding(vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            RadioButton(selected = selected == device.mac, enabled = canSelect, onClick = null)
            Column(Modifier.weight(1f)) {
              Text(device.name.ifBlank { "Brak nazwy BLE" }, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
              Text(device.mac, style = MaterialTheme.typography.bodySmall)
              if (device.mac == selected && detectedVersion.isNotBlank()) {
                Text("Firmware BLE: $detectedVersion", fontSize = 15.sp, fontWeight = FontWeight.Medium)
              }
            }
            Text("${device.rssi} dBm", fontSize = 15.sp, fontWeight = FontWeight.Medium)
          }
        } }
        if (selectedDevice != null && !busy && !verified && !compatible) {
          OutlinedButton(colors = panelFormActionColors(), border = null,
            onClick = { select(selected) }) { Text("Ponów sprawdzanie") }
        }
        Button(colors = panelFormActionColors(), enabled = !busy && compatible && !verified,
          onClick = { showConfirmation = true }) { Text("Aktualizuj przez Bluetooth", fontSize = 16.sp, fontWeight = FontWeight.SemiBold) }
        HorizontalDivider(color = MaterialTheme.colorScheme.primary)
        LinearProgressIndicator(progress = { snapshot.let { engine.percent() / 100f } },
          modifier = Modifier.fillMaxWidth().height(8.dp), color = bleAccent)
        Text(status, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
        Text(snapshot.let { engine.stats() }, fontSize = 15.sp, fontWeight = FontWeight.Medium)
        OutlinedButton(colors = panelFormActionColors(), border = null, onClick = { diagnostics = !diagnostics }) { Text("Diagnostyka", fontSize = 16.sp, fontWeight = FontWeight.SemiBold) }
        if (diagnostics) {
          OutlinedButton(colors = panelFormActionColors(), border = null, onClick = { clipboard.setText(AnnotatedString(engine.logs())) }) { Text("Kopiuj logi", fontSize = 16.sp, fontWeight = FontWeight.SemiBold) }
          Text(snapshot.let { engine.logs() }.takeLast(12000), fontSize = 14.sp, fontWeight = FontWeight.Medium)
        }
      }
    },
    confirmButton = { Button(colors = panelFormActionColors(), enabled = !busy, onClick = { onClose(engine.verified()) }) { Text("Powrót", fontSize = 16.sp, fontWeight = FontWeight.SemiBold) } },
    dismissButton = { if (scanning) OutlinedButton(colors = panelFormActionColors(), border = null, onClick = { engine.endScan() }) { Text("Zakończ skanowanie", fontSize = 16.sp, fontWeight = FontWeight.SemiBold) } }
  )
  if (showConfirmation && selectedDevice != null) {
    AlertDialog(
      onDismissRequest = { showConfirmation = false },
      title = { Text("Potwierdź aktualizację Bluetooth OTA") },
      text = {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
          Text("${selectedDevice.name.ifBlank { "Brak nazwy BLE" }} (${selectedDevice.mac})")
          Text("${image.model}: $detectedVersion → ${image.target}", fontWeight = FontWeight.SemiBold)
          Text("Zgodna wersja firmware nie potwierdza tożsamości urządzenia. Kontynuuj tylko, jeśli to właściwe urządzenie Zigbee i plik pochodzi z zaufanego źródła.")
        }
      },
      confirmButton = {
        Button(colors = panelFormActionColors(), enabled = !busy && compatible && !verified, onClick = {
          showConfirmation = false
          engine.start(selected, image.raw, image.manufacturer, image.imageType, image.installed)
        }) { Text("Aktualizuj przez Bluetooth") }
      },
      dismissButton = { TextButton(onClick = { showConfirmation = false }) { Text("Anuluj") } }
    )
  }
}
