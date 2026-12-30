package org.supla.android.features.supwall

// GPL-2.0-or-later. Extracted from SUPLA(t)/LocalPanelScreen.kt.
import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.supla.android.R
import org.supla.android.features.localpanel.*
import kotlinx.coroutines.launch
import java.util.Locale

internal object PanelZigbee {
  val controller = ZigbeeController()
  fun start(context: Context) {
    controller.loadSavedMode(context.applicationContext)
    controller.start()
  }
}

private const val ZIGBEE_NAMES = "suplat_zigbee_device_names_v1"
private const val EWELINK_GU10_DISPLAY_NAME = "eWeLink CK-BL702-AL-01"
private fun isEwelinkGu10(device: ZigbeeDevice): Boolean =
  device.manufacturerName?.equals("eWeLink", ignoreCase = true) == true &&
    device.modelId?.startsWith("CK-BL702-AL-01", ignoreCase = true) == true

internal fun panelZigbeeName(context: Context, device: ZigbeeDevice): String =
  context.getSharedPreferences(ZIGBEE_NAMES, Context.MODE_PRIVATE)
    .getString("name_${device.eui64.uppercase(Locale.ROOT)}", "").orEmpty().trim()
    .ifBlank {
      if (isEwelinkGu10(device)) EWELINK_GU10_DISPLAY_NAME
      else listOfNotNull(device.manufacturerName?.trim(), device.modelId?.trim())
        .filter { it.isNotBlank() }.joinToString(" ").ifBlank { device.eui64.takeLast(8) }
    }

private fun isLight(device: ZigbeeDevice): Boolean = device.kind == "actuator" &&
  (DeviceCapabilityEngine.hasServerCluster(device, "0x0300") ||
   DeviceCapabilityEngine.hasServerCluster(device, "0x0008") ||
   device.z2sDriver?.contains("LIGHT", true) == true ||
   device.z2sDriver?.contains("BULB", true) == true)

private val zigbeeValveOutline = ImageVector.Builder(
  name = "ZigbeeValveOutline", defaultWidth = 24.dp, defaultHeight = 24.dp,
  viewportWidth = 24f, viewportHeight = 24f
).apply {
  addPath(
    pathData = PathParser().parsePathString("M3,12 H8 L16,18 H21 V10 H16 L8,16 H3 Z M12,14 V5 M7,5 H17 M9,3 H15 V5 M1,11 V17 M23,9 V19").toNodes(),
    stroke = SolidColor(Color.Black), strokeLineWidth = 1.4f,
    strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round
  )
}.build()

internal val zigbeeTrvOutline = ImageVector.Builder(
  name = "ZigbeeTrvOutline", defaultWidth = 24.dp, defaultHeight = 24.dp,
  viewportWidth = 24f, viewportHeight = 25f
).apply {
  addPath(
    pathData = PathParser().parsePathString("M4,7 C4,3.8 7.6,2 12,2 C16.4,2 20,3.8 20,7 C20,10.2 16.4,12 12,12 C7.6,12 4,10.2 4,7 Z M4,7 V17 C4,20 7.6,22 12,22 C16.4,22 20,20 20,17 V7 M6,19.5 V22 C6,23.2 9,24 12,24 C15,24 18,23.2 18,22 V19.5 M8,21.5 V23.2 M10.5,22 V23.8 M13.5,22 V23.8 M16,21.5 V23.2 M8,6.8 C8,5.4 9.8,4.5 12,4.5 C14.2,4.5 16,5.4 16,6.8 C16,8.2 14.2,9 12,9 C9.8,9 8,8.2 8,6.8 Z").toNodes(),
    stroke = SolidColor(Color.Black), strokeLineWidth = 1.4f,
    strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round
  )
}.build()

internal val zigbeeHeatingFlame = ImageVector.Builder(
  name = "ZigbeeHeatingFlame", defaultWidth = 24.dp, defaultHeight = 24.dp,
  viewportWidth = 24f, viewportHeight = 24f
).apply {
  addPath(
    pathData = PathParser().parsePathString("M12,1 C13,6 18,7 18,12 C20,10 20,8 20,7 C22,11 23,14 21,18 C19.5,21 16,23 12,23 C6,23 2,19 2,14 C2,10 5,7 7,5 C6,10 9,11 10,8 C11,5 12,3 12,1 Z M12,12 C12,15 8,16 8,19 C8,21 10,22 12,22 C15,22 16,20 16,18 C16,16 14,14 12,12 Z").toNodes(),
    pathFillType = androidx.compose.ui.graphics.PathFillType.EvenOdd,
    fill = SolidColor(Color.Black)
  )
}.build()

private val zigbeeWindowClosedOutline = ImageVector.Builder(
  name = "ZigbeeWindowClosedOutline", defaultWidth = 24.dp, defaultHeight = 24.dp,
  viewportWidth = 24f, viewportHeight = 24f
).apply {
  addPath(
    pathData = PathParser().parsePathString("M3,3 H21 V21 H3 Z M12,3 V21 M10,10.6 V13.4 M14,10.6 V13.4").toNodes(),
    stroke = SolidColor(Color.Black), strokeLineWidth = 1.5f,
    strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round
  )
}.build()

// One open right sash; the left half stays closed. Shared by the contact
// tile, thermostat tile and thermostat form.
private val zigbeeWindowOpenOutline = ImageVector.Builder(
  name = "ZigbeeWindowOpenOutline", defaultWidth = 24.dp, defaultHeight = 24.dp,
  viewportWidth = 24f, viewportHeight = 24f
).apply {
  addPath(
    pathData = PathParser().parsePathString(
      "M3,3 H21 V21 H3 Z M12,3 V21 M21,3 L15.65,6.38 V17.62 L21,21 M17.62,10.6 V13.4 M10,10.6 V13.4"
    ).toNodes(),
    stroke = SolidColor(Color.Black), strokeLineWidth = 1.5f,
    strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round
  )
}.build()

internal fun zigbeeWindowIcon(open: Boolean?): ImageVector =
  if (open == true) zigbeeWindowOpenOutline else zigbeeWindowClosedOutline
internal val zigbeeThermometerOutline = ImageVector.Builder(
  name = "ZigbeeThermometerOutline", defaultWidth = 24.dp, defaultHeight = 24.dp,
  viewportWidth = 24f, viewportHeight = 24f
).apply {
  addPath(
    pathData = PathParser().parsePathString("M9,14 V5 A3,3 0 0,1 15,5 V14 A5,5 0 1,1 9,14 Z M12,9 V18").toNodes(),
    stroke = SolidColor(Color.Black), strokeLineWidth = 1.4f,
    strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round
  )
  addPath(
    pathData = PathParser().parsePathString("M12,16 A2,2 0 1,1 12,20 A2,2 0 1,1 12,16 Z").toNodes(),
    fill = SolidColor(Color.Black)
  )
}.build()

internal val zigbeeHumidityOutline = ImageVector.Builder(
  name = "ZigbeeHumidityOutline", defaultWidth = 24.dp, defaultHeight = 24.dp,
  viewportWidth = 24f, viewportHeight = 24f
).apply {
  addPath(
    pathData = PathParser().parsePathString("M12,3 C10,7 5,12 5,15 A7,7 0 0,0 19,15 C19,12 14,7 12,3 Z").toNodes(),
    stroke = SolidColor(Color.Black), strokeLineWidth = 1.4f,
    strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round
  )
}.build()


@Composable
internal fun ZigbeeContent() {
  val context = LocalContext.current
  val controller = PanelZigbee.controller
  val state by controller.state.collectAsState()
  val broker by controller.brokerStatus.collectAsState()
  val contactReadings by controller.contactReadings.collectAsState()
  val revision = rememberPanelPreferenceRevision(ZIGBEE_NAMES)
  val trvLinksRevision = rememberPanelPreferenceRevision("suplat_zigbee_trv_links_v1")
  val scope = rememberCoroutineScope()
  var catalogLoading by remember { mutableStateOf(false) }
  var catalogMessage by remember { mutableStateOf("") }
  var showPairedZigbee by rememberSaveable { mutableStateOf(true) }
  var showGatewaySettings by remember { mutableStateOf(false) }
  var confirmGatewayLeave by remember { mutableStateOf(false) }
  var selectedZigbeeEui by rememberSaveable { mutableStateOf<String?>(null) }
  var selectedZigbeeOtaEui by rememberSaveable { mutableStateOf<String?>(null) }
  var selectedZigbeeExpertEui by rememberSaveable { mutableStateOf<String?>(null) }
  var selectedZigbeeFunctionsEui by rememberSaveable { mutableStateOf<String?>(null) }
  var selectedZigbeeInfoEui by rememberSaveable { mutableStateOf<String?>(null) }
  var selectedZigbeeControlEui by rememberSaveable { mutableStateOf<String?>(null) }

  val moduleOnline = state.gatewayConnected
  val connectedToNetwork = moduleOnline && state.networkUp
  // Nagłówek pokazuje tryb, a poniżej dwa osobne komunikaty stanu.
  // „Zigbee2MQTT” to nazwa skonfigurowanej sieci użytkownika, nie sesja TCP do aplikacji.
  val modeLabel = when (state.mode) {
    ZigbeeMode.ROUTER -> "Tryb Routera"
    ZigbeeMode.COORDINATOR -> "Tryb Koordynatora"
    null -> "Tryb Zigbee: nieustalony"
  } + (state.networkName?.let { " • $it" } ?: "")
  val networkColor = if (connectedToNetwork) Color(0xFF12A71E) else Color(0xFFD32F2F)
  Card(
    modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp),
    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
  ) {
    Column(
      modifier = Modifier.fillMaxWidth().padding(14.dp),
      verticalArrangement = Arrangement.spacedBy(5.dp)
    ) {
      Row(Modifier.fillMaxWidth().clickable { showGatewaySettings = true },
        verticalAlignment = Alignment.CenterVertically) {
        Text(text = modeLabel, style = MaterialTheme.typography.titleLarge,
          fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f),
          color = if (state.mode == null) Color(0xFFFFC107) else MaterialTheme.colorScheme.onSurface)
        Icon(Icons.Filled.Settings, contentDescription = "Ustawienia bramki Zigbee")
      }
      if (state.mode == ZigbeeMode.ROUTER) {
        Text(
          text = if (connectedToNetwork) "• Połączony z siecią Zigbee2MQTT" else "• Niepołączony z siecią Zigbee2MQTT",
          style = MaterialTheme.typography.bodyMedium,
          color = networkColor
        )
        Text(
          text = if (connectedToNetwork) "• Dołączył do lokalnej sieci Zigbee" else "• Nie dołączył do lokalnej sieci Zigbee",
          style = MaterialTheme.typography.bodyMedium,
          color = networkColor
        )
      } else if (state.mode == ZigbeeMode.COORDINATOR) {
        Text(
          text = if (connectedToNetwork) "• Własna sieć Zigbee aktywna" else "• Własna sieć Zigbee nieaktywna",
          style = MaterialTheme.typography.bodyMedium,
          color = networkColor
        )
      } else {
        Text(
          text = if (connectedToNetwork) "• Sieć Zigbee aktywna — tryb do potwierdzenia" else "• Sieć Zigbee nieaktywna",
          style = MaterialTheme.typography.bodyMedium,
          color = networkColor
        )
      }
      if (!moduleOnline) {
        Text(
          text = "Brak połączenia z modułem — tryb może pochodzić z pamięci aplikacji.",
          style = MaterialTheme.typography.bodySmall,
          color = Color(0xFFD32F2F)
        )
      }
    }
  }
  Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
    if (!broker.running) {
      Button(colors = panelFormActionColors(),
        enabled = !broker.starting,
        onClick = { PanelZigbee.start(context) }, modifier = Modifier.weight(1f)) {
        Text(if (broker.starting) "Uruchamianie…" else "Uruchom bramkę Zigbee")
      }
    } else {
      OutlinedButton(onClick = { controller.stop() }, modifier = Modifier.weight(1f)) {
        Text("Zatrzymaj bramkę Zigbee")
      }
    }
  }
  broker.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
  if (broker.running && !state.gatewayConnected) {
    Text("Serwer MQTT 127.0.0.1:1883 działa. Oczekiwanie na połączenie modułu Zigbee.",
      style = MaterialTheme.typography.bodyMedium)
  }
  if (state.gatewayConnected && state.networkUp && state.mode == null) {
    Text("Moduł należy już do sieci. Wskaż dotychczasowy tryb — nie zmienia to konfiguracji radia.")
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
      Button(colors = panelFormActionColors(), onClick = { controller.adoptExistingMode(ZigbeeMode.COORDINATOR) }, modifier = Modifier.weight(1f)) { Text("Koordynator") }
      Button(colors = panelFormActionColors(), onClick = { controller.adoptExistingMode(ZigbeeMode.ROUTER) }, modifier = Modifier.weight(1f)) { Text("Router") }
    }
  } else if (state.gatewayConnected && !state.networkUp && state.pendingCoordinatorStartSince == null && state.pendingRouterJoinSince == null) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
      Button(colors = panelFormActionColors(), onClick = { controller.startAsCoordinator() }, modifier = Modifier.weight(1f)) { Text("Utwórz sieć Koordynatora") }
      Button(colors = panelFormActionColors(), onClick = { controller.startAsRouter() }, modifier = Modifier.weight(1f)) { Text("Dołącz jako Router") }
    }
  }

  if (state.pendingRouterJoinSince != null) {
    Text("Łączę jako router z istniejącą siecią…", color = PanelFormActionGreen)
  } else if (state.pendingCoordinatorStartSince != null) {
    Text("Tworzę nową sieć Zigbee (koordynator)…", color = PanelFormActionGreen)
  } else if (state.mode == ZigbeeMode.COORDINATOR && state.networkUp) {
    Row(Modifier.fillMaxWidth().padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
      Button(colors = panelFormActionColors(), enabled = state.gatewayConnected,
        onClick = { if (state.pairingEndTimeMs == null) controller.searchDevices() else controller.cancelPairing() },
        modifier = Modifier.weight(1f)) { Text(if (state.pairingEndTimeMs == null) "Szukaj urządzeń" else "Anuluj parowanie") }
      Button(colors = panelFormDestructiveColors(),
        enabled = state.gatewayConnected, onClick = { confirmGatewayLeave = true },
        modifier = Modifier.weight(1f)) { Text("Opuść sieć Koordynatora") }
    }
  } else if (state.mode == ZigbeeMode.ROUTER && state.networkUp) {
    Button(colors = panelFormDestructiveColors(), enabled = state.gatewayConnected,
      onClick = { confirmGatewayLeave = true }) { Text("Opuść sieć Routera") }
  }

  if (broker.running) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp),
      verticalAlignment = Alignment.CenterVertically) {
      Button(colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF1976D2), contentColor = Color.White),
        enabled = !catalogLoading, modifier = Modifier.weight(1f), onClick = {
          scope.launch {
            catalogLoading = true
            val result = Z2sDeviceCatalog.refresh(context)
            if (result.isSuccess) controller.refreshDeviceCatalog()
            catalogMessage = result.fold(
              onSuccess = { "Baza Z2S: ${it.version}" },
              onFailure = { "Błąd aktualizacji bazy Z2S" }
            )
            catalogLoading = false
          }
        }) { Text(if (catalogLoading) "Pobieranie bazy…" else "Aktualizuj bazę Zigbee (Z2S)") }
      if (catalogMessage.isNotBlank()) Text(catalogMessage, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
      else Spacer(Modifier.weight(1f))
    }
  }
  if (state.mode == ZigbeeMode.COORDINATOR) {
    Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
      Icon(Icons.Filled.PlayArrow, contentDescription = if (showPairedZigbee) "Zwiń" else "Rozwiń",
        modifier = Modifier.size(32.dp).rotate(if (showPairedZigbee) 90f else 0f).clickable { showPairedZigbee = !showPairedZigbee })
      Text("1. Sparowane urządzenia (${state.devices.size}/10)", style = MaterialTheme.typography.titleLarge,
        fontWeight = FontWeight.Bold, modifier = Modifier.clickable { showPairedZigbee = !showPairedZigbee })
    }
    if (showPairedZigbee) {
      state.devices.chunked(3).forEach { group ->
        Row(Modifier.fillMaxWidth().padding(vertical = 3.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
          group.forEach { device ->
            val availability = controller.deviceAvailability(device)
            val contactOpen = controller.visibleContactState(device, contactReadings)
            val name = remember(device, revision) { panelZigbeeName(context, device) }
            ZigbeeDeviceTile(device, name, availability, contactOpen, state.gatewayConnected && state.networkUp,
              onSettings = { selectedZigbeeEui = device.eui64 },
              onInfo = { selectedZigbeeInfoEui = device.eui64 },
              onControl = { selectedZigbeeControlEui = device.eui64 },
              onToggle = { controller.setDeviceOn(device.eui64, it) }, modifier = Modifier.weight(1f))
          }
          repeat(3 - group.size) { Spacer(Modifier.weight(1f)) }
        }
      }
    }
  }
  if (showGatewaySettings) {
    var name by remember { mutableStateOf(state.networkName.orEmpty()) }
    PanelFormAlertDialog(onDismissRequest = { showGatewaySettings = false },
      title = { Text("Ustawienia bramki Zigbee") },
      text = {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
          OutlinedTextField(name, { name = it }, label = { Text("Nazwa sieci") }, singleLine = true)
          Text("PAN ID: ${state.networkPanId ?: "—"}")
          Text("Kanał: ${state.radioChannel ?: "—"}")
          Text("Wersja modułu: ${state.ncpStackVersion ?: "—"}")
        }
      },
      confirmButton = { TextButton(onClick = { controller.saveNetworkName(name); showGatewaySettings = false }) { Text("Zapisz") } },
      dismissButton = { TextButton(onClick = { showGatewaySettings = false }) { Text("Anuluj") } })
  }
  if (confirmGatewayLeave) {
    PanelFormAlertDialog(onDismissRequest = { confirmGatewayLeave = false },
      title = { Text("Opuścić sieć Zigbee?") },
      text = { Text("Moduł utraci członkostwo w obecnej sieci. Może być konieczne ponowne parowanie urządzeń.") },
      confirmButton = { Button(colors = panelFormDestructiveColors(), onClick = {
        confirmGatewayLeave = false
        if (state.gatewayConnected && state.networkUp) controller.leaveNetwork()
      }) { Text("Opuść sieć") } },
      dismissButton = { TextButton(onClick = { confirmGatewayLeave = false }) { Text("Anuluj") } })
  }
  state.devices.firstOrNull { it.eui64 == selectedZigbeeEui }?.let { device ->
    var name by remember(device.eui64) { mutableStateOf(panelZigbeeName(context, device)) }
    if (selectedZigbeeOtaEui == device.eui64) {
      ZigbeeOtaForm(device, panelZigbeeName(context, device), controller, onBack = { selectedZigbeeOtaEui = null })
    } else if (selectedZigbeeExpertEui == device.eui64) {
      ZigbeeSettingsFullPage("Tryb Expert", panelZigbeeName(context, device), onBack = { selectedZigbeeExpertEui = null }) {
        ZigbeeExpertPanel(device, controller, state.gatewayConnected && state.networkUp && controller.deviceAvailability(device) != false)
      }
    } else if (selectedZigbeeFunctionsEui == device.eui64) {
      ZigbeeDeviceFunctionsDialog(
        details = device,
        name = panelZigbeeName(context, device),
        gatewayOnline = state.gatewayConnected && state.networkUp && controller.deviceAvailability(device) != false,
        controller = controller,
        onDismiss = { selectedZigbeeFunctionsEui = null }
      )
    } else {
      PanelFormAlertDialog(onDismissRequest = { selectedZigbeeEui = null },
        title = { Text("Ustawienia urządzenia Zigbee") },
        text = {
          Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            OutlinedTextField(name, { name = it }, label = { Text("Nazwa urządzenia") }, singleLine = true,
              modifier = Modifier.fillMaxWidth())
            HorizontalDivider()
            Row(Modifier.fillMaxWidth().clickable { selectedZigbeeOtaEui = device.eui64 }.padding(vertical = 8.dp),
              verticalAlignment = Alignment.CenterVertically) {
              Icon(Icons.Filled.PlayArrow, contentDescription = "Otwórz", modifier = Modifier.size(32.dp))
              Text("Wersja oprogramowania i aktualizacja", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
            }
            Row(Modifier.fillMaxWidth().clickable { selectedZigbeeFunctionsEui = device.eui64 }.padding(vertical = 8.dp),
              verticalAlignment = Alignment.CenterVertically) {
              Icon(Icons.Filled.PlayArrow, contentDescription = "Otwórz", modifier = Modifier.size(32.dp))
              Text("Dodatkowe funkcje urządzenia", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
            }
            Row(Modifier.fillMaxWidth().clickable { selectedZigbeeExpertEui = device.eui64 }.padding(vertical = 8.dp),
              verticalAlignment = Alignment.CenterVertically) {
              Icon(Icons.Filled.PlayArrow, contentDescription = "Otwórz", modifier = Modifier.size(32.dp))
              Text("Tryb Expert", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
            }
          }
        },
        confirmButton = { TextButton(onClick = {
          context.getSharedPreferences(ZIGBEE_NAMES, Context.MODE_PRIVATE).edit()
            .putString("name_${device.eui64.uppercase(Locale.ROOT)}", name.trim()).apply()
          selectedZigbeeEui = null
        }) { Text("Zapisz") } },
        dismissButton = { TextButton(onClick = { selectedZigbeeEui = null }) { Text("Anuluj") } })
    }
  }
  state.devices.firstOrNull { it.eui64 == selectedZigbeeInfoEui }?.let { device ->
    PanelFormAlertDialog(onDismissRequest = { selectedZigbeeInfoEui = null },
      title = { Text(panelZigbeeName(context, device)) },
      text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
          Text("EUI64: ${device.eui64}")
          Text("Model: ${device.modelId ?: "—"}")
          Text("Producent: ${device.manufacturerName ?: "—"}")
          Text("Firmware: ${device.firmwareBuildId ?: "—"}")
          Text("Endpoint: ${device.endpointId}")
          Text("Z2S: ${device.z2sDriver ?: "—"}")
          Text(device.capabilityPlan)
          Text("Sygnał: ${device.signalPercent?.let { "$it%" } ?: "—"}")
        }
      },
      confirmButton = { TextButton(onClick = { selectedZigbeeInfoEui = null }) { Text("Zamknij") } })
  }
  state.devices.firstOrNull { it.eui64 == selectedZigbeeControlEui }?.let { device ->
    val available = state.gatewayConnected && state.networkUp && controller.deviceAvailability(device) != false
    if (device.isThermostat) {
      val links = remember(device.eui64, trvLinksRevision) { controller.trvThermometerLinks(device.eui64) }
      val binding = remember(device.eui64, trvLinksRevision) { controller.trvWindowBinding(device.eui64) }
      val main = if (links.main == null || links.main.equals(device.eui64, true)) device
        else state.devices.firstOrNull { it.eui64.equals(links.main, true) && it.isTrvTemperatureSensor }
      val auxiliaryEui = links.auxiliary?.takeUnless {
        links.auxiliaryType == org.supla.android.data.source.remote.hvac.SuplaHvacThermometerType.NOT_SET ||
          it.equals(links.main ?: device.eui64, true)
      }
      val auxiliary = if (device.eui64.equals(auxiliaryEui, true)) device
        else state.devices.firstOrNull { it.eui64.equals(auxiliaryEui, true) && it.isTrvTemperatureSensor }
      val window = state.devices.firstOrNull { it.eui64.equals(binding.assigned, true) && it.isTrvWindowSensor }
      ZigbeeTrvControlDialog(device, state.gatewayConnected && state.networkUp,
        mainTemperatureSensor = main, auxiliaryTemperatureSensor = auxiliary,
        auxiliaryAssigned = auxiliaryEui != null, windowAssigned = binding.assigned != null,
        windowEnabled = binding.enabled, windowSensor = window,
        windowOpen = controller.visibleContactState(window, contactReadings), windowSyncPending = binding.pending,
        sensorName = { sensor -> when {
          sensor == null -> "Źródło nierozpoznane"
          sensor.eui64.equals(device.eui64, true) -> "Temperatura z Głowicy"
          else -> panelZigbeeName(context, sensor)
        } },
        controller = controller, onDismiss = { selectedZigbeeControlEui = null })
    } else if (ZigbeeMetering.supports(device)) {
      ZigbeeEnergyDialog(device, panelZigbeeName(context, device), available, controller,
        onDismiss = { selectedZigbeeControlEui = null })
    } else if (isLight(device)) {
      ZigbeeLightControlDialog(device, available, controller, onDismiss = { selectedZigbeeControlEui = null })
    }
  }
}

@Composable
private fun ZigbeeDeviceTile(
  device: ZigbeeDevice, name: String, availability: Boolean?, contactOpen: Boolean?, gatewayOnline: Boolean,
  onSettings: () -> Unit, onInfo: () -> Unit, onControl: () -> Unit, onToggle: (Boolean) -> Unit, modifier: Modifier
) {
  val clusters = device.endpointClusters[device.endpointId] ?: device.clusterSummary
  val hasTemperature = clusters.contains("0x0402", true)
  val hasHumidity = clusters.contains("0x0405", true)
  val light = isLight(device)
  val iconColor = if (MaterialTheme.colorScheme.background.luminance() > 0.5f) Color.Black else Color.White
  Card(modifier = modifier.height(240.dp),
    colors = CardDefaults.cardColors(containerColor = if (MaterialTheme.colorScheme.background.luminance() > 0.5f)
      Color(0xFFDDE2E5) else MaterialTheme.colorScheme.surfaceVariant)) {
    Column(Modifier.fillMaxSize().padding(8.dp), horizontalAlignment = Alignment.CenterHorizontally,
      verticalArrangement = Arrangement.spacedBy(5.dp)) {
      Box(Modifier.fillMaxWidth().height(56.dp), contentAlignment = Alignment.Center) {
        when {
          device.isThermostat -> Icon(zigbeeTrvOutline, "Głowica termostatyczna", Modifier.size(48.dp).clickable(onClick = onControl), tint = iconColor)
          device.isTrvWindowSensor -> Icon(zigbeeWindowIcon(contactOpen), "Czujnik okna", Modifier.size(52.dp),
            tint = if (contactOpen == true) MaterialTheme.colorScheme.error else iconColor)
          device.modelId?.equals("SWV-ZF2E", true) == true -> Icon(zigbeeValveOutline, "Zawór wody Zigbee", Modifier.size(52.dp), tint = iconColor)
          ZigbeeMetering.supports(device) -> Box(
            modifier = Modifier.size(56.dp).clickable(onClick = onControl),
            contentAlignment = Alignment.Center
          ) {
            if (device.canToggle) ZigbeeSocketIcon(energized = device.on, iconSize = 48.dp)
            else Icon(Icons.Default.Sensors, "Licznik energii", Modifier.size(48.dp))
          }
          light -> Icon(painterResource(if (device.on) R.drawable.ic_zigbee_gu10_bulb_on else R.drawable.ic_zigbee_gu10_bulb),
            "Otwórz sterowanie żarówką", Modifier.size(52.dp).rotate(180f).clickable(onClick = onControl), tint = Color.Unspecified)
          device.canToggle && device.kind == "actuator" -> Icon(Icons.Default.PowerSettingsNew, "Przekaźnik Zigbee", Modifier.size(52.dp),
            tint = if (device.on) Color(0xFF42A35F) else MaterialTheme.colorScheme.onSurface)
          hasTemperature || hasHumidity -> Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center) {
            if (hasTemperature) Icon(zigbeeThermometerOutline, "Temperatura", Modifier.size(48.dp), tint = iconColor)
            if (hasHumidity) Icon(zigbeeHumidityOutline, "Wilgotność", Modifier.size(if (hasTemperature) 33.dp else 48.dp), tint = iconColor)
          }
          else -> Icon(Icons.Default.Sensors, "Urządzenie Zigbee", Modifier.size(48.dp))
        }
      }
      Text(name, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold,
        textAlign = TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis)
      if (device.isTrvWindowSensor) {
        Text(when(contactOpen) { true -> "Otwarte"; false -> "Zamknięte"; null -> "Brak odczytu" },
          style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold,
          color = if (contactOpen == true) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
      } else if (hasTemperature || hasHumidity || device.isThermostat) {
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
          if (hasTemperature || device.isThermostat) {
            Icon(zigbeeThermometerOutline, "Temperatura", Modifier.size(19.dp), tint = iconColor)
            Text(device.temperatureCelsius?.takeIf { availability == true }?.let { String.format(Locale.forLanguageTag("pl-PL"), "%.1f°C", it) } ?: "— °C",
              style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
          }
          if (hasHumidity) {
            Icon(zigbeeHumidityOutline, "Wilgotność", Modifier.size(19.dp), tint = iconColor)
            Text(device.humidityPercent?.takeIf { availability == true }?.let { String.format(Locale.forLanguageTag("pl-PL"), "%.1f%%", it) } ?: "— %",
              style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
          }
        }
      }
      Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp, Alignment.CenterHorizontally)) {
        device.batteryPercent?.let {
          Icon(Icons.Default.BatteryStd, "Bateria", Modifier.size(16.dp), tint = if (it < 20) Color(0xFFD64545) else Color(0xFF42A35F))
          Text("$it%", style = MaterialTheme.typography.labelSmall, maxLines = 1)
        }
        Icon(Icons.Default.SignalCellularAlt, "Sygnał Zigbee", Modifier.size(16.dp), tint = Color(0xFF42A35F))
        Text(device.signalPercent?.let { "$it%" } ?: "—", style = MaterialTheme.typography.labelSmall, maxLines = 1)
        Text(when (availability) { true -> "Online"; false -> "Offline"; null -> "Sprawdzanie" },
          style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis,
          color = if (availability == false) Color(0xFFD64545) else MaterialTheme.colorScheme.onSurfaceVariant)
      }
      Spacer(Modifier.weight(1f))
      Row(Modifier.fillMaxWidth().height(40.dp), horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = onSettings, modifier = Modifier.size(40.dp)) {
          Icon(Icons.Default.Settings, "Ustawienia urządzenia Zigbee", Modifier.size(25.dp))
        }
        if (device.kind == "actuator" && device.canToggle && !device.isThermostat) {
          Switch(checked = device.on, onCheckedChange = onToggle,
            enabled = availability != false && gatewayOnline, modifier = Modifier.height(40.dp))
        }
        IconButton(onClick = onInfo, modifier = Modifier.size(40.dp)) {
          Icon(Icons.Default.Info, "Informacje i diagnostyka Zigbee", Modifier.size(25.dp))
        }
      }
    }
  }
}

@Composable
private fun ZigbeeLightControlDialog(
  device: ZigbeeDevice,
  gatewayOnline: Boolean,
  controller: ZigbeeController,
  onDismiss: () -> Unit
) {
  val available = gatewayOnline && device.reachable != false
  val clusters = device.endpointClusters[device.endpointId] ?: device.clusterSummary
  fun supports(clusterId: String): Boolean = runCatching {
    val items = io.vertx.core.json.JsonArray(clusters)
    (0 until items.size()).any { i ->
      val item = items.getJsonObject(i)
      item?.getString("clusterId")?.equals(clusterId, true) == true &&
        item.getString("clusterType")?.equals("In", true) == true
    }
  }.getOrDefault(false)
  val hasLevel = supports("0x0008")
  val hasColor = supports("0x0300")
  var brightness by remember(device.eui64) {
    mutableStateOf((device.brightnessPercent ?: 100).toFloat().coerceIn(1f, 100f))
  }
  // SUPLA / Z2S have independent intensity controls for white and RGB.
  // Selecting a color must use a non-zero RGB level even after CCT mode.
  var rgbBrightness by remember(device.eui64) {
    mutableStateOf((if (device.rgbMode) device.brightnessPercent ?: 100 else 100)
      .toFloat().coerceIn(1f, 100f))
  }
  var kelvin by remember(device.eui64) {
    mutableStateOf((device.colorTemperatureMired?.takeIf { it > 0 }
      ?.let { 1_000_000f / it } ?: 4000f).coerceIn(2000f, 6500f))
  }
  // Reflect Cloud and Zigbee updates, without overriding an actively dragged slider.
  var dimmerDragging by remember(device.eui64) { mutableStateOf(false) }
  var rgbDragging by remember(device.eui64) { mutableStateOf(false) }
  var kelvinDragging by remember(device.eui64) { mutableStateOf(false) }
  LaunchedEffect(device.eui64, device.brightnessPercent, device.rgbMode) {
    val reported = device.brightnessPercent?.toFloat()?.coerceIn(1f, 100f)
    if (reported != null) {
      // Zigbee exposes one physical level, but the UI remembers white and RGB
      // levels independently. Only refresh the slider of the active mode.
      if (!device.rgbMode && !dimmerDragging) brightness = reported
      if (device.rgbMode && !rgbDragging) rgbBrightness = reported
    }
  }
  LaunchedEffect(device.eui64, device.colorTemperatureMired) {
    val reported = device.colorTemperatureMired?.takeIf { it in 154..500 }
      ?.let { 1_000_000f / it }
    if (reported != null && !kelvinDragging) kelvin = reported.coerceIn(2000f, 6500f)
  }
  LaunchedEffect(device.eui64) {
    if (hasColor && available) controller.inspectDeviceColorCapabilities(device.eui64)
  }
  PanelFormDialog(onDismissRequest = onDismiss) {
    Card(
      modifier = Modifier.fillMaxWidth(),
      colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
    ) {
      Column(
        modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
      ) {
        Row(
          modifier = Modifier.fillMaxWidth(),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
          Icon(
            painter = painterResource(
              if (device.on) R.drawable.ic_zigbee_gu10_bulb_on
              else R.drawable.ic_zigbee_gu10_bulb
            ),
            contentDescription = "Żarówka GU10",
            tint = Color.Unspecified,
            modifier = Modifier.size(56.dp).rotate(180f)
          )
          Column(modifier = Modifier.weight(1f)) {
            Text(if (isEwelinkGu10(device)) EWELINK_GU10_DISPLAY_NAME else "Żarówka GU10",
              style = MaterialTheme.typography.titleLarge,
              fontWeight = FontWeight.Bold)
            if (!isEwelinkGu10(device)) {
              Text(
                listOfNotNull(device.manufacturerName, device.modelId)
                  .filter { it.isNotBlank() }.joinToString(" "),
                style = MaterialTheme.typography.bodySmall,
                maxLines = 2, overflow = TextOverflow.Ellipsis
              )
            }
            Text(
              if (!available) "Zigbee Offline" else "Zigbee Online",
              style = MaterialTheme.typography.labelSmall,
              color = if (!available) Color(0xFFD64545) else Color(0xFF42A35F)
            )
          }
          IconButton(
            onClick = { controller.toggleDevice(device.eui64) },
            enabled = available && device.canToggle
          ) {
            Icon(
              Icons.Default.PowerSettingsNew,
              contentDescription = if (device.on) "Wyłącz" else "Włącz",
              tint = if (device.on) Color(0xFF35D65A)
                else MaterialTheme.colorScheme.onSurfaceVariant,
              modifier = Modifier.size(30.dp)
            )
          }
        }
        HorizontalDivider()
        // Keep white/CCT and RGB as independent, visually separated controls.
        if (hasLevel || hasColor) {
          Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
          ) {
            Column(
              modifier = Modifier.fillMaxWidth().padding(14.dp),
              verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
              Text("Ściemniacz", style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold)
              if (hasLevel) {
                Row(modifier = Modifier.fillMaxWidth(),
                  horizontalArrangement = Arrangement.SpaceBetween) {
                  Text("Jasność", style = MaterialTheme.typography.bodyMedium)
                  Text("${brightness.toInt()}%", style = MaterialTheme.typography.bodyMedium)
                }
                Slider(
                  value = brightness,
                  onValueChange = { dimmerDragging = true; brightness = it },
                  valueRange = 1f..100f,
                  enabled = available,
                  onValueChangeFinished = {
                    controller.setDeviceBrightness(device.eui64, brightness.toInt())
                    dimmerDragging = false
                  }
                )
              }
              if (hasColor) {
                Text("Barwa światła", style = MaterialTheme.typography.titleMedium,
                  fontWeight = FontWeight.SemiBold)
                Text("${kelvin.toInt()} K  •  ciepła — zimna",
                  style = MaterialTheme.typography.bodySmall,
                  color = MaterialTheme.colorScheme.onSurfaceVariant)
                Box(
                  modifier = Modifier.fillMaxWidth().height(10.dp).clip(CircleShape)
                    .background(Brush.horizontalGradient(
                      listOf(Color(0xFFFFB45C), Color(0xFFFFEDCF), Color(0xFFE0EEFF))))
                )
                Slider(
                  value = kelvin,
                  onValueChange = { kelvinDragging = true; kelvin = it },
                  valueRange = 2000f..6500f,
                  enabled = available,
                  onValueChangeFinished = {
                    controller.setDeviceColorTemperature(device.eui64, kelvin.toInt())
                    kelvinDragging = false
                  }
                )
                Row(modifier = Modifier.fillMaxWidth(),
                  horizontalArrangement = Arrangement.SpaceEvenly) {
                  OutlinedButton(
                    colors = panelFormActionColors(), border = null,
                    enabled = available,
                    onClick = {
                      kelvin = 2700f
                      controller.setDeviceColorTemperature(device.eui64, 2700)
                    }
                  ) { Text("Ciepła biel") }
                  OutlinedButton(
                    colors = panelFormActionColors(), border = null,
                    enabled = available,
                    onClick = {
                      kelvin = 6000f
                      controller.setDeviceColorTemperature(device.eui64, 6000)
                    }
                  ) { Text("Zimna biel") }
                }
              }
            }
          }
        }
        if (hasColor) {
          Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
          ) {
            Column(
              modifier = Modifier.fillMaxWidth().padding(14.dp),
              verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
              Text("RGB", style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold)
              Row(modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween) {
                Text("Jasność RGB", style = MaterialTheme.typography.bodyMedium)
                Text("${rgbBrightness.toInt()}%", style = MaterialTheme.typography.bodyMedium)
              }
              Slider(
                value = rgbBrightness,
                onValueChange = { rgbDragging = true; rgbBrightness = it },
                valueRange = 1f..100f,
                enabled = available,
                onValueChangeFinished = {
                  if (device.rgbMode) {
                    controller.setDeviceBrightness(device.eui64, rgbBrightness.toInt())
                  }
                  rgbDragging = false
                }
              )
              val actualRgb = device.selectedRgb
              Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
              ) {
                Box(
                  modifier = Modifier.size(44.dp).clip(CircleShape)
                    .background(if (device.rgbMode && actualRgb != null)
                      Color(actualRgb) else MaterialTheme.colorScheme.surface)
                    .border(2.dp, MaterialTheme.colorScheme.onSurface, CircleShape)
                )
                Column {
                  Text("Aktualny kolor", style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold)
                  Text(
                    if (device.rgbMode && actualRgb != null)
                      String.format("#%06X", actualRgb and 0xFFFFFF)
                    else "Tryb białego światła",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                  )
                }
              }
              Row(modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically
              ) {
                listOf(
                  Triple("Czerwony", 0f, Color.Red),
                  Triple("Zielony", 120f, Color.Green),
                  Triple("Niebieski", 240f, Color.Blue),
                  Triple("Żółty", 60f, Color.Yellow),
                  Triple("Fiolet", 280f, Color.Magenta)
                ).forEach { (name, hue, color) ->
                  val matches = device.rgbMode && actualRgb != null &&
                    kotlin.math.abs(android.graphics.Color.red(actualRgb) - (color.red * 255).toInt()) < 16 &&
                    kotlin.math.abs(android.graphics.Color.green(actualRgb) - (color.green * 255).toInt()) < 16 &&
                    kotlin.math.abs(android.graphics.Color.blue(actualRgb) - (color.blue * 255).toInt()) < 16
                  Column(horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Box(
                      modifier = Modifier.size(40.dp).clip(CircleShape)
                        .background(color)
                        .then(if (matches) Modifier.border(3.dp,
                          MaterialTheme.colorScheme.onSurface, CircleShape) else Modifier)
                        .clickable(enabled = available) {
                          controller.setDeviceColor(device.eui64, hue, 100f, rgbBrightness.toInt())
                        },
                      contentAlignment = Alignment.Center
                    ) {
                      if (matches) {
                        Icon(Icons.Default.Check, contentDescription = "Wybrany kolor",
                          tint = if (color.luminance() > 0.5f) Color.Black else Color.White,
                          modifier = Modifier.size(22.dp))
                      }
                    }
                    Text(name, style = MaterialTheme.typography.labelSmall,
                      maxLines = 1)
                  }
                }
              }
            }
          }
        }
        if (!available) {
          Text("Sterowanie niedostępne – brak połączenia Zigbee.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error)
        }
        Row(modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.End) {
          OutlinedButton(colors = panelFormActionColors(), border = null, onClick = onDismiss) { Text("Zamknij") }
        }
      }
    }
  }
}
