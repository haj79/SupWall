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

@Composable
internal fun ZigbeeExpertPanel(device: ZigbeeDevice, controller: ZigbeeController, online: Boolean) {
  val result by controller.expertResult.collectAsState()
  val rawResult by controller.expertRaw.collectAsState()
  val reporting by controller.expertReporting.collectAsState()
  var showExpertRaw by remember(device.eui64) { mutableStateOf(false) }
  val bindingSnapshot by controller.bindingSnapshot.collectAsState()
  val availableDevices by controller.state.collectAsState()
  var chooseBindingTarget by remember(device.eui64) { mutableStateOf(false) }
  var reportExpanded by remember(device.eui64) { mutableStateOf(false) }
  var bindExpanded by remember(device.eui64) { mutableStateOf(false) }
  var tableExpanded by remember(device.eui64) { mutableStateOf(false) }
  var rawExpanded by remember(device.eui64) { mutableStateOf(false) }
  var allClusters by remember(device.eui64) { mutableStateOf(false) }
  var allAttributes by remember(device.eui64) { mutableStateOf(false) }
  var decimalInput by remember(device.eui64) { mutableStateOf(false) }
  var ep by remember(device.eui64) { mutableStateOf(device.endpointId.toString()) }
  // Default only to a verified server cluster of this device.
  val initialCluster = listOf("0402", "0405", "0201", "0006", "0008", "0001")
    .firstOrNull { DeviceCapabilityEngine.hasServerCluster(device, "0x$it") }.orEmpty()
  val initialAttribute = when (initialCluster) { "0001" -> "0021"; "" -> ""; else -> "0000" }
  val initialType = when (initialCluster) {
    "0402", "0201" -> "29"
    "0405" -> "21"
    "0006" -> "10"
    "0008", "0001" -> "20"
    else -> ""
  }
  var cluster by remember(device.eui64) { mutableStateOf(initialCluster) }
  var attr by remember(device.eui64) { mutableStateOf(initialAttribute) }
  var type by remember(device.eui64) { mutableStateOf(initialType) }
  var min by remember(device.eui64) { mutableStateOf("0") }
  var max by remember(device.eui64) { mutableStateOf("300") }
  var payload by remember(device.eui64) { mutableStateOf("") }
  var reportPayload by remember(device.eui64) { mutableStateOf("") }
  var rawPayload by remember(device.eui64) { mutableStateOf("") }
  var dest by remember(device.eui64) { mutableStateOf("") }
  var destEp by remember(device.eui64) { mutableStateOf("1") }
  var confirm by remember(device.eui64) { mutableStateOf<String?>(null) }
  // Do not fill from an old response when opening the panel. Only a new
  // response for the current device/endpoint/attribute can populate fields.
  var lastReportingToken by remember(device.eui64) { mutableStateOf(reporting?.token) }
  val endpointNumber = ep.toIntOrNull()
  fun hexDigits(value: String, limit: Int): String =
    value.trim().removePrefix("0x").removePrefix("0X").filter { it in "0123456789abcdefABCDEF" }.uppercase().take(limit)
  fun hexBytes(value: String): String =
    value.trimStart().removePrefix("0x").removePrefix("0X").uppercase().take(160)
  val hex = { value: String -> value.removePrefix("0x").removePrefix("0X").toIntOrNull(16) }
  val clusterNumber = hex(cluster)
  val attributeNumber = hex(attr)
  val typeNumber = hex(type)
  LaunchedEffect(reporting) {
    val reply = reporting ?: return@LaunchedEffect
    if (reply.token != lastReportingToken) {
      lastReportingToken = reply.token
      if (reply.eui.equals(device.eui64, true) && reply.ep == endpointNumber &&
          reply.cluster == clusterNumber && reply.attribute == attributeNumber) {
        min = reply.minimum.toString()
        max = reply.maximum.toString()
        type = reply.type.toString(16).uppercase().padStart(2, '0')
        reportPayload = if (ZigbeeExpertCatalog.decimalReportDelta(type))
          ZigbeeExpertCatalog.decodeReportDelta(reply.delta, type).orEmpty() else reply.delta
      }
    }
  }
  val enabled = online && device.otaPendingVersion == null &&
    endpointNumber != null && endpointNumber in 1..240 && clusterNumber != null && clusterNumber in 0..65535
  val summary = device.endpointClusters[endpointNumber] ?: if (endpointNumber == device.endpointId) device.clusterSummary else ""
  val detected = Regex("0[xX]([0-9a-fA-F]{4})").findAll(summary).map { it.groupValues[1].uppercase() }.distinct().toList()
  val wirePayload = if (decimalInput) ZigbeeExpertCatalog.encodeDecimal(payload, type) else hexBytes(payload)
  val reportDecimal = ZigbeeExpertCatalog.decimalReportDelta(type)
  val reportWirePayload = if (type == "10") ""
    else if (reportDecimal) ZigbeeExpertCatalog.encodeReportDelta(reportPayload, type)
    else hexBytes(reportPayload).takeIf { it.replace(" ", "").matches(Regex("([0-9A-Fa-f]{2})*")) }
  fun execute(op: String) {
    if (op == "write" && wirePayload.isNullOrBlank()) return
    if (op == "reportWrite" && reportWirePayload == null) return
    controller.expertExecute(device.eui64, endpointNumber ?: -1, clusterNumber ?: -1,
      attributeNumber ?: -1, typeNumber ?: (if (op == "read") 0 else -1), min.toIntOrNull() ?: -1,
      max.toIntOrNull() ?: -1, when (op) {
        "reportRead" -> ""
         "reportWrite" -> reportWirePayload.orEmpty()
        "raw" -> rawPayload
        "read" -> ""
        "write" -> wirePayload.orEmpty()
        else -> ""
      }, op, dest.trim(), destEp.toIntOrNull() ?: -1)
  }
  if (controller.monitorSettings(device).batteryPowered) {
    Text("Urządzenie bateryjne: przed odczytem lub zapisem wybudź czujnik zgodnie z instrukcją producenta.",
      color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)
  }
  @Composable
  fun Section(label: String, expanded: Boolean, toggle: () -> Unit) {
    HorizontalDivider()
    Row(modifier = Modifier.fillMaxWidth().clickable(onClick = toggle).padding(vertical = 6.dp),
      verticalAlignment = Alignment.CenterVertically) {
      Icon(Icons.Filled.PlayArrow, contentDescription = if (expanded) "Zwiń" else "Rozwiń",
        modifier = Modifier.size(28.dp).rotate(if (expanded) 90f else 0f))
      Text(label, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleMedium)
    }
  }
  @Composable
  fun Picker(label: String, selected: String, options: List<Pair<String, String>>, fallback: String? = null, choose: (String) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box(Modifier.fillMaxWidth()) {
      OutlinedButton(
        onClick = { expanded = true },
        modifier = Modifier.fillMaxWidth().heightIn(min = 60.dp),
        shape = RoundedCornerShape(8.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
        colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.onSurface),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp)
      ) {
        Column(Modifier.weight(1f)) {
          Text(label, style = MaterialTheme.typography.labelSmall)
          Text(options.firstOrNull { it.first == selected }?.second ?: fallback ?: "Wybierz lub wpisz ręcznie",
            style = MaterialTheme.typography.bodyMedium)
        }
        Icon(Icons.Filled.PlayArrow, contentDescription = "Rozwiń", modifier = Modifier.size(20.dp).rotate(90f))
      }
      DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false },
        modifier = Modifier.heightIn(max = 360.dp)) {
        options.forEach { (key, title) ->
          DropdownMenuItem(text = { Text(title) }, onClick = { expanded = false; choose(key) })
        }
      }
    }
  }
  val fieldModifier = Modifier.fillMaxWidth()
  val catalog = ZigbeeExpertCatalog

  // Keep selection and manual editing in the same slot instead of showing the
  // selected identifier again in a separate, permanently visible input.
  @Composable
  fun PickerOrInput(label: String, manualLabel: String, value: String,
                    options: List<Pair<String, String>>, isHex: Boolean = true,
                    change: (String) -> Unit, choose: (String) -> Unit) {
    var manual by remember(device.eui64) { mutableStateOf(false) }
    if (manual) {
      OutlinedTextField(value, change,
        label = { Text(manualLabel) },
        prefix = { if (isHex) Text("0x") },
        trailingIcon = {
          IconButton(onClick = { manual = false }) {
            Icon(Icons.Filled.PlayArrow, contentDescription = "Wróć do listy",
              modifier = Modifier.size(20.dp).rotate(90f))
          }
        },
        singleLine = true, shape = RoundedCornerShape(8.dp), modifier = fieldModifier)
    } else {
      Picker(label, value, options + ("manual" to "Wpisz ręcznie"),
        fallback = value.takeIf { it.isNotBlank() }?.let { if (isHex) "0x$it" else it }) {
        if (it == "manual") manual = true else choose(it)
      }
    }
  }

  fun changeEndpoint(value: String) {
    ep = value.filter(Char::isDigit).take(3)
    cluster = ""; attr = ""; type = ""; payload = ""; reportPayload = ""
  }
  PickerOrInput("Endpoint", "Endpoint", ep, (device.endpointClusters.keys + device.endpointId).distinct().sorted()
    .map { it.toString() to "Endpoint $it" }, isHex = false,
    change = ::changeEndpoint, choose = ::changeEndpoint)

  fun changeCluster(value: String) {
    cluster = hexDigits(value, 4)
    attr = ""; type = ""; payload = ""; reportPayload = ""
  }
  val clusterOptions = (if (allClusters) (catalog.clusters.keys + detected) else detected).distinct().sorted()
  PickerOrInput("Klaster", "ID klastra (HEX)", cluster,
    clusterOptions.map { it to "0x$it – ${catalog.clusters[it] ?: "Klaster urządzenia"}" },
    change = ::changeCluster, choose = ::changeCluster)
  Row(verticalAlignment = Alignment.CenterVertically) {
    Checkbox(checked = allClusters, onCheckedChange = { allClusters = it })
    Text("Pokaż wszystkie klastry")
  }

  val presets = catalog.attributes(cluster, device.modelId, device.manufacturerName, allAttributes)
  val selectedPreset = presets.firstOrNull { it.id == attr && it.type == type }
  PickerOrInput("Atrybut", "ID atrybutu (HEX)", attr,
    presets.sortedBy { it.id }.map { it.id to "0x${it.id} – ${it.name}" }.distinctBy { it.first },
    change = { attr = hexDigits(it, 4); type = ""; payload = ""; reportPayload = "" },
    choose = { id ->
      val preset = presets.firstOrNull { it.id == id }
      attr = preset?.id.orEmpty()
      type = preset?.type.orEmpty()
      payload = ""; reportPayload = ""
    })
  if (cluster == "FC11") {
    Row(verticalAlignment = Alignment.CenterVertically) {
      Checkbox(checked = allAttributes, onCheckedChange = { allAttributes = it })
      Text("Pokaż także atrybuty innych modeli")
    }
  }
  Text("Lista referencyjna – obsługę potwierdza odczyt z urządzenia.", style = MaterialTheme.typography.bodySmall)
  fun changeType(value: String) {
    type = hexDigits(value, 2); payload = ""; reportPayload = ""
  }
  PickerOrInput("Typ danych", "Typ danych (HEX)", type,
    catalog.types.map { it.id to "0x${it.id} – ${it.name}" },
    change = ::changeType, choose = ::changeType)
  catalog.types.firstOrNull { it.id == type }?.let {
    Text("Rozmiar danych: " + (it.bytes?.let { n -> "$n B" } ?: "zmienny"), style = MaterialTheme.typography.bodySmall)
  }
  val values = selectedPreset?.values?.takeIf { it.isNotEmpty() } ?: if (type == "10") catalog.binary else emptyList()
  if (values.isNotEmpty()) {
    val selected = values.firstOrNull { catalog.encodeDecimal(it.second.toString(), type) == wirePayload }
    Picker("Gotowa wartość", selected?.second?.toString().orEmpty(),
      values.map { it.second.toString() to "${it.first} (${it.second})" } + ("manual" to "Wpisz ręcznie")) {
      if (it == "manual") payload = "" else {
        decimalInput = true
        payload = it
      }
    }
  }
  Row(verticalAlignment = Alignment.CenterVertically) {
    RadioButton(selected = !decimalInput, onClick = { if (decimalInput) { decimalInput = false; payload = "" } })
    Text("HEX (little endian)")
    RadioButton(selected = decimalInput, onClick = { if (!decimalInput) { decimalInput = true; payload = "" } })
    Text("DEC")
  }
  OutlinedTextField(payload, { payload = if (decimalInput) it.take(24) else hexBytes(it) },
    label = { Text(if (decimalInput) "Wartość dziesiętna" else "Wartość HEX – do zapisu") },
    singleLine = true, modifier = fieldModifier)
  if (decimalInput && payload.isNotBlank()) {
    Text(wirePayload?.let { "Dane HEX: 0x$it" } ?: "Nieprawidłowa wartość lub typ – użyj HEX dla danych złożonych.",
      style = MaterialTheme.typography.bodySmall)
  }
  val attributeEnabled = enabled && attributeNumber != null && typeNumber != null
  val rawHex = wirePayload.orEmpty().replace(" ", "")
  val writeEnabled = attributeEnabled && rawHex.isNotEmpty() && rawHex.length % 2 == 0 &&
    rawHex.matches(Regex("[0-9a-fA-F]+"))
  run {
    Text("Wynik ostatniej operacji", fontWeight = FontWeight.Bold)
    val zclType = Regex("\\nTyp ZCL: (0x[0-9A-Fa-f]+)").find(result)?.groupValues?.get(1)
    val displayResult = result.replace(Regex("\\nTyp ZCL: 0x[0-9A-Fa-f]+"), "")
    Text(displayResult, style = MaterialTheme.typography.bodyMedium,
      color = when {
        result.startsWith("Odczyt zakończony pomyślnie") || result.startsWith("Odczyt konfiguracji raportowania: OK") ||
          result.startsWith("Zapis potwierdzony; wartość zgodna") || result.startsWith("Zapis potwierdzony; czasy zgodne") -> Color(0xFF12A71E)
        result.startsWith("Nie") || result.startsWith("Brak") || result.startsWith("Urządzenie odrzuciło") -> MaterialTheme.colorScheme.error
        else -> MaterialTheme.colorScheme.onSurface
      })
    if (rawResult != null || zclType != null) {
      OutlinedButton(colors = panelFormActionColors(), border = null, onClick = { showExpertRaw = !showExpertRaw }) {
        Text(if (showExpertRaw) "Ukryj dane techniczne" else "Pokaż dane techniczne")
      }
      if (showExpertRaw) {
        zclType?.let { Text("Typ ZCL: $it", style = MaterialTheme.typography.bodySmall) }
        rawResult?.let { Text("HEX: $it", style = MaterialTheme.typography.bodySmall) }
      }
    }
  }
  Row(modifier = fieldModifier, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
    OutlinedButton(colors = panelFormActionColors(), border = null, onClick = { execute("read") }, enabled = enabled && attributeNumber != null,
      modifier = Modifier.weight(1f)) { Text("Odczytaj") }
    Button(colors = panelFormActionColors(), onClick = { confirm = "write" }, enabled = writeEnabled,
      modifier = Modifier.weight(1f)) { Text("Zapisz") }
  }
  Section("Konfiguracja raportowania", reportExpanded) { reportExpanded = !reportExpanded }
  if (reportExpanded) {
      Text("Endpoint $ep · Klaster 0x$cluster · Atrybut 0x$attr",
        style = MaterialTheme.typography.bodySmall)
      OutlinedTextField(min, { min = it.filter(Char::isDigit).take(5) }, label = { Text("Minimum (s)") }, singleLine = true, modifier = fieldModifier)
      OutlinedTextField(max, { max = it.filter(Char::isDigit).take(5) }, label = { Text("Maksimum (s)") }, singleLine = true, modifier = fieldModifier)
      if (reportDecimal) {
        OutlinedTextField(reportPayload, { reportPayload = it.take(24) },
          label = { Text("Minimalna zmiana (delta)") }, singleLine = true, modifier = fieldModifier,
          isError = reportPayload.isNotEmpty() && reportWirePayload == null)
        if (cluster == "0402" && attr == "0000")
          Text("Jednostka 0,01°C (np. 20 = 0,20°C).", style = MaterialTheme.typography.bodySmall)
        else if (cluster == "0405" && attr == "0000")
          Text("Jednostka 0,01% (np. 100 = 1%).", style = MaterialTheme.typography.bodySmall)
        else Text("Minimalna zmiana w jednostkach ZCL.", style = MaterialTheme.typography.bodySmall)
      } else if (type == "10") {
        Text("Stan binarny – minimalna zmiana nie jest wymagana.", style = MaterialTheme.typography.bodySmall)
      } else {
        OutlinedTextField(reportPayload, { reportPayload = hexBytes(it) },
          label = { Text("Minimalna zmiana (HEX – typ specjalny)") }, prefix = { Text("0x") },
          singleLine = true, modifier = fieldModifier)
      }
      Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(colors = panelFormActionColors(), border = null, onClick = { execute("reportRead") }, enabled = attributeEnabled) { Text("Odczytaj") }
        Button(colors = panelFormActionColors(), onClick = { confirm = "reportWrite" }, enabled = attributeEnabled && reportWirePayload != null) { Text("Zapisz") }
      }
  }
  Section("Tablica powiązań", tableExpanded) { tableExpanded = !tableExpanded }
  if (tableExpanded) {
      val snapshot = bindingSnapshot?.takeIf { it.eui.equals(device.eui64, true) }
      Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(colors = panelFormActionColors(), border = null, onClick = { controller.readBindingTable(device.eui64) },
          enabled = online && device.otaPendingVersion == null) { Text("Odczytaj") }
        Text(snapshot?.status ?: "Nie odczytano tablicy",
          modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
      }
      snapshot?.entries?.forEachIndexed { index, entry ->
        val item = runCatching { io.vertx.core.json.JsonObject(entry) }.getOrNull()
        fun field(vararg keys: String): String? = keys.firstNotNullOfOrNull { key -> item?.getValue(key)?.toString() }
        fun number(value: String?): Int? = value?.let {
          if (it.startsWith("0x", true)) it.substring(2).toIntOrNull(16) else it.toIntOrNull()
        }
        val clusterId = number(field("clusterId", "cluster"))
        val clusterName = when (clusterId) {
          0x0006 -> "Stan ON/OFF"
          0x0008 -> "Jasność"
          0x0300 -> "Kolor"
          0x0402 -> "Temperatura"
          0x0405 -> "Wilgotność"
          0xFC11 -> "Klaster producenta (0xFC11)"
          else -> "Klaster " + (field("clusterId", "cluster") ?: "nieznany")
        }
        val addressMode = number(field("addressMode", "destAddrMode", "destinationAddressMode", "dstAddrMode"))
        val target = field("destEui64", "destinationEui64", "destAddress", "destinationAddress", "dstAddress", "groupId", "destGroupId")
        val normalized = target?.removePrefix("0x")?.removePrefix("0X")
        val name = availableDevices.devices.firstOrNull { it.eui64.equals(normalized, true) }?.modelId
        Text("${index + 1}. $clusterName", fontWeight = FontWeight.Bold)
        Text("Endpoint źródłowy: " + (field("sourceEndpoint", "srcEndpoint", "endpoint") ?: "—"))
        Text("Typ powiązania: " + when (addressMode) { 1 -> "Grupowe"; 3 -> "Bezpośrednie"; else -> "Nieznany" })
        Text("Cel: " + (name ?: target ?: "—"))
        if (addressMode != 1) Text("Endpoint docelowy: " + (field("destEndpoint", "destinationEndpoint", "dstEndpoint") ?: "—"))
        if (item == null) Text(entry, style = MaterialTheme.typography.bodySmall)
        HorizontalDivider()
      }
      if (snapshot?.raw != null) {
        var showRaw by remember(device.eui64) { mutableStateOf(false) }
        OutlinedButton(colors = panelFormActionColors(), border = null, onClick = { showRaw = !showRaw }) { Text(if (showRaw) "Ukryj odpowiedź ZDO" else "Pokaż odpowiedź ZDO") }
        if (showRaw) {
          snapshot.entries.forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
          Text(snapshot.raw.orEmpty(), style = MaterialTheme.typography.bodySmall)
        }
      }
  }
  Section("Bind / Unbind", bindExpanded) { bindExpanded = !bindExpanded }
  if (bindExpanded) {
      OutlinedButton(colors = panelFormActionColors(), border = null, onClick = { chooseBindingTarget = true }) { Text("Wybierz urządzenie docelowe") }
      if (chooseBindingTarget) {
        PanelFormAlertDialog(onDismissRequest = { chooseBindingTarget = false },
          title = { Text("Urządzenie docelowe") },
          text = {
            Column(Modifier.height(280.dp).verticalScroll(rememberScrollState())) {
              OutlinedButton(colors = panelFormActionColors(), border = null, onClick = { dest = ""; destEp = "1"; chooseBindingTarget = false }) {
                Text("Koordynator Zigbee")
              }
              availableDevices.devices.filterNot { it.eui64.equals(device.eui64, true) }.forEach { target ->
                (target.endpointClusters.keys + target.endpointId).distinct().filter { it in 1..240 }.sorted().forEach { endpoint ->
                  OutlinedButton(colors = panelFormActionColors(), border = null, onClick = { dest = target.eui64; destEp = endpoint.toString(); chooseBindingTarget = false }) {
                    Text("${target.modelId ?: target.eui64} · EP $endpoint")
                  }
                }
              }
            }
          },
          confirmButton = { OutlinedButton(colors = panelFormActionColors(), border = null, onClick = { chooseBindingTarget = false }) { Text("Anuluj") } })
      }
      OutlinedTextField(dest, { dest = it.take(16) }, label = { Text("EUI64 celu (puste = koordynator)") }, singleLine = true, modifier = fieldModifier)
      OutlinedTextField(destEp, { destEp = it.filter(Char::isDigit).take(3) }, label = { Text("Endpoint celu") }, singleLine = true, modifier = fieldModifier)
      Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(colors = panelFormActionColors(), onClick = { confirm = "bind" }, enabled = enabled) { Text("Bind") }
        OutlinedButton(colors = panelFormActionColors(), border = null, onClick = { confirm = "unbind" }, enabled = enabled) { Text("Unbind") }
      }
    }
  Section("Komendy niestandardowe", rawExpanded) { rawExpanded = !rawExpanded }
  if (rawExpanded) {
    OutlinedTextField(rawPayload, { rawPayload = hexBytes(it) }, label = { Text("Pełna ramka ZCL HEX") }, prefix = { Text("0x") }, modifier = fieldModifier)
    Text("Nagłówek ZCL, numer sekwencji, identyfikator komendy i dane. Tylko dla wybranego urządzenia.")
    Button(colors = panelFormActionColors(), onClick = { confirm = "raw" }, enabled = enabled) { Text("Wyślij") }
  }
  if (confirm != null) {
    PanelFormAlertDialog(onDismissRequest = { confirm = null },
      title = { Text("Potwierdź zmianę Zigbee") },
      text = { Text("Operacja może zmienić działanie wybranego urządzenia.") },
      confirmButton = { Button(colors = panelFormActionColors(), onClick = { val op = confirm; confirm = null; if (op != null) execute(op) }) { Text("Wykonaj") } },
      dismissButton = { OutlinedButton(colors = panelFormActionColors(), border = null, onClick = { confirm = null }) { Text("Anuluj") } })
  }
}
