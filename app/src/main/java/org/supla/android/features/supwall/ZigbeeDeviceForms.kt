package org.supla.android.features.supwall

// GPL-2.0-or-later. Original device forms extracted from SUPLA(t)/LocalPanelScreen.kt.
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.delay
import org.supla.android.features.localpanel.*

@Composable
internal fun ZigbeeSettingsFullPage(
  title: String,
  deviceName: String,
  onBack: () -> Unit,
  canGoBack: Boolean = true,
  autoDismiss: Boolean = true,
  content: @Composable () -> Unit
) {
  PanelFormDialog(
    onDismissRequest = { if (canGoBack) onBack() },
    properties = DialogProperties(usePlatformDefaultWidth = false, dismissOnClickOutside = false),
    autoDismiss = autoDismiss
  ) {
    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
      Column(Modifier.fillMaxSize().imePadding().padding(horizontal = 24.dp, vertical = 16.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
          IconButton(onClick = onBack, enabled = canGoBack) {
            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Powrót")
          }
          Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
            Text(deviceName, style = MaterialTheme.typography.bodyMedium,
              color = MaterialTheme.colorScheme.onSurfaceVariant)
          }
        }
        HorizontalDivider()
        Column(
          Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(vertical = 12.dp),
          verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
          // Match the rounded Expert selectors and all default outlined fields on device pages.
          MaterialTheme(shapes = MaterialTheme.shapes.copy(extraSmall = RoundedCornerShape(8.dp))) {
            content()
          }
        }
        HorizontalDivider()
        OutlinedButton(colors = panelFormActionColors(), border = null,
          onClick = onBack, enabled = canGoBack, modifier = Modifier.align(Alignment.End).padding(top = 8.dp)) {
          Text("Powrót")
        }
      }
    }
  }
}

@Composable
internal fun ZigbeeDeviceFunctionsDialog(
  details: ZigbeeDevice,
  name: String,
  gatewayOnline: Boolean,
  controller: ZigbeeController,
  onDismiss: () -> Unit
) {
  ZigbeeSettingsFullPage(
    title = "Dodatkowe funkcje urządzenia",
    deviceName = name,
    onBack = onDismiss
  ) {
    ZigbeeTrvLinkedSensors(details, controller)
    Text("Ustawienia Online/Offline", style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Bold)
    val storedMonitor = remember(details.eui64) { controller.monitorSettings(details) }
    var batteryPowered by remember(details.eui64) {
      mutableStateOf(storedMonitor.batteryPowered)
    }
    var intervalMinutes by remember(details.eui64) {
      mutableStateOf(storedMonitor.intervalMinutes.toString())
    }
    var intervalSeconds by remember(details.eui64) {
      mutableStateOf(storedMonitor.intervalSeconds.toString())
    }
    var failedAttempts by remember(details.eui64) {
      mutableStateOf(storedMonitor.missedAttempts.toString())
    }
    var monitorSaved by remember(details.eui64) { mutableStateOf(false) }
    Text("Rodzaj zasilania", style = MaterialTheme.typography.bodyLarge)
    Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically
      ) {
        OutlinedButton(
          onClick = { batteryPowered = false; monitorSaved = false },
          modifier = Modifier.weight(0.32f).heightIn(min = 56.dp),
          shape = RoundedCornerShape(8.dp),
          contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
          border = BorderStroke(
            if (!batteryPowered) 2.dp else 1.dp,
            if (!batteryPowered) MaterialTheme.colorScheme.primary
            else MaterialTheme.colorScheme.outline
          )
        ) { Text("Sieciowe") }
        OutlinedTextField(
          value = if (batteryPowered) intervalMinutes else intervalSeconds,
          onValueChange = {
            if (batteryPowered) intervalMinutes = it.filter(Char::isDigit)
            else intervalSeconds = it.filter(Char::isDigit)
            monitorSaved = false
          },
          label = { Text(if (batteryPowered) "Brak aktywności (min)"
            else "Odstęp sprawdzania (s)") },
          singleLine = true,
          modifier = Modifier.weight(0.68f)
        )
      }
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically
      ) {
        OutlinedButton(
          onClick = { batteryPowered = true; monitorSaved = false },
          modifier = Modifier.weight(0.32f).heightIn(min = 56.dp),
          shape = RoundedCornerShape(8.dp),
          contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
          border = BorderStroke(
            if (batteryPowered) 2.dp else 1.dp,
            if (batteryPowered) MaterialTheme.colorScheme.primary
            else MaterialTheme.colorScheme.outline
          )
        ) { Text("Bateryjne") }
        if (!batteryPowered) {
          OutlinedTextField(
            value = failedAttempts,
            onValueChange = { failedAttempts = it.filter(Char::isDigit); monitorSaved = false },
            label = { Text("Nieudane próby przed Offline") },
            singleLine = true,
            modifier = Modifier.weight(0.68f)
          )
        } else {
          Text("Offline po czasie od ostatniej wiadomości Zigbee. Urządzenie nie jest wybudzane.",
            modifier = Modifier.weight(0.68f),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
      }
    }
    if (!batteryPowered) Text("Czas oczekiwania na odpowiedź: 10 s",
      style = MaterialTheme.typography.bodySmall)
    val validInterval = if (batteryPowered) intervalMinutes.toIntOrNull()?.takeIf { it in 1..525_600 }
      else intervalSeconds.toIntOrNull()?.takeIf { it in 20..31_536_000 }
    val validAttempts = failedAttempts.toIntOrNull()?.takeIf { it in 1..20 }
    val sonoffRelay = details.manufacturerName.equals("SONOFF", true) && details.modelId.equals("ZBMINIR2", true)
    val sonoffPlug = details.manufacturerName.equals("SONOFF", true) &&
      details.modelId?.uppercase() in setOf("S60ZBTPF", "S60ZBTPG")
    val settingsEnabled = details.canToggle && details.reachable != false &&
      gatewayOnline && details.otaPendingVersion == null
    val relayEnabled = sonoffRelay && settingsEnabled
    val plugEnabled = sonoffPlug && settingsEnabled
    LaunchedEffect(details.eui64, relayEnabled, plugEnabled) {
      if (relayEnabled) controller.readRelaySettings(details.eui64)
      if (plugEnabled) controller.readPlugSettings(details.eui64)
    }
    Row(
      modifier = Modifier.fillMaxWidth(),
      horizontalArrangement = Arrangement.spacedBy(8.dp),
      verticalAlignment = Alignment.CenterVertically
    ) {
      Button(
        colors = panelFormActionColors(),
        modifier = Modifier.weight(1f),
        onClick = {
          if (validInterval != null && (batteryPowered || validAttempts != null)) {
            controller.saveMonitorSettings(details.eui64, batteryPowered,
              validInterval, validAttempts ?: storedMonitor.missedAttempts)
            monitorSaved = true
          }
        },
        enabled = validInterval != null && (batteryPowered || validAttempts != null)
      ) { Text("Zapisz monitorowanie") }
      if (sonoffRelay || sonoffPlug) {
        Button(
          colors = panelFormActionColors(),
          modifier = Modifier.weight(1f),
          enabled = relayEnabled || plugEnabled,
          onClick = {
            if (relayEnabled) controller.readRelaySettings(details.eui64)
            if (plugEnabled) controller.readPlugSettings(details.eui64)
          }
        ) { Text("Odczytaj ustawienia") }
      } else {
        Spacer(Modifier.weight(1f))
      }
    }
    if (monitorSaved) {
      Text("Ustawienia zapisane", color = Color(0xFF42A35F),
        style = MaterialTheme.typography.bodyLarge)
    }
    if (sonoffRelay) {
      HorizontalDivider()
      Text("Zmiany są wysyłane do urządzenia po wybraniu opcji. Stan jest odczytywany ponownie.",
        style = MaterialTheme.typography.bodySmall)
      for (setting in ZigbeeController.ZigbeeRelaySetting.entries) {
        val (label, options) = when (setting) {
          ZigbeeController.ZigbeeRelaySetting.POWER_ON -> "Stan po zaniku zasilania" to
            listOf(0 to "Wyłącz", 1 to "Włącz", 2 to "Odwróć poprzedni stan", 255 to "Przywróć poprzedni stan")
          ZigbeeController.ZigbeeRelaySetting.TRIGGER -> "Typ przycisku zewnętrznego" to
            listOf(0 to "Bistabilny (edge)", 1 to "Monostabilny (pulse)", 2 to "Following OFF", 130 to "Following ON")
          ZigbeeController.ZigbeeRelaySetting.LED -> "Dioda sygnalizacyjna sieci" to listOf(0 to "Wyłączona", 1 to "Włączona")
          ZigbeeController.ZigbeeRelaySetting.TURBO -> "Tryb Turbo Zigbee" to listOf(9 to "Wyłączony", 20 to "Włączony")
          ZigbeeController.ZigbeeRelaySetting.DETACH -> "Odłączenie przekaźnika (Detach Relay)" to listOf(0 to "Wyłączone", 1 to "Włączone")
        }
        val actual = details.relaySettings[setting.name]
        Text(label, fontWeight = FontWeight.Bold)
        if (actual !in setting.values) {
          Text("Brak potwierdzonego odczytu", style = MaterialTheme.typography.bodySmall)
        }
        options.forEach { (value, description) ->
          Row(verticalAlignment = Alignment.CenterVertically) {
            RadioButton(selected = actual == value,
              enabled = relayEnabled && actual in setting.values,
              onClick = { if (actual != value) controller.writeRelaySetting(details.eui64, setting, value) })
            Text(description)
          }
        }
      }
    }
    if (sonoffPlug) {
      HorizontalDivider()
      for (setting in ZigbeeController.PlugSetting.entries) {
        val (label, options) = when (setting) {
          ZigbeeController.PlugSetting.POWER_ON -> "Stan po zaniku zasilania" to
            listOf(0 to "Wyłącz", 1 to "Włącz", 2 to "Odwróć poprzedni stan", 255 to "Przywróć poprzedni stan")
          ZigbeeController.PlugSetting.LED -> "Dioda sygnalizacyjna sieci" to
            listOf(0 to "Wyłączona", 1 to "Włączona")
          ZigbeeController.PlugSetting.OUTLET_PROTECT -> "Ochrona przed przeciążeniem" to
            listOf(0 to "Wyłączona", 1 to "Włączona")
        }
        val actual = details.plugSettings[setting.name]
        Text(label, fontWeight = FontWeight.Bold)
        if (actual !in setting.values) Text("Brak potwierdzonego odczytu", style = MaterialTheme.typography.bodySmall)
        options.forEach { (value, description) ->
          Row(verticalAlignment = Alignment.CenterVertically) {
            RadioButton(selected = actual == value, enabled = plugEnabled && actual in setting.values,
              onClick = { if (actual != value) controller.writePlugSetting(details.eui64, setting, value) })
            Text(description)
          }
        }
      }
      var thresholdsExpanded by rememberSaveable(details.eui64) { mutableStateOf(false) }
      Row(modifier = Modifier.fillMaxWidth().clickable { thresholdsExpanded = !thresholdsExpanded }
        .padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(Icons.Filled.PlayArrow, contentDescription = if (thresholdsExpanded) "Zwiń" else "Rozwiń",
          modifier = Modifier.size(28.dp).rotate(if (thresholdsExpanded) 90f else 0f))
        Text("Konfiguracja progów", fontWeight = FontWeight.Bold,
          style = MaterialTheme.typography.titleMedium)
      }
      if (thresholdsExpanded) {
        S60ThresholdPanel(details, controller, plugEnabled)
      }
    }
    if (details.manufacturerName.equals("SONOFF", true) &&
        details.modelId?.uppercase() in setOf("S60ZBTPF", "S60ZBTPG", "ZBMINIR2")) {
      val inchingEnabled = details.canToggle && details.endpointId in 1..240 && details.reachable != false &&
        gatewayOnline && details.otaPendingVersion == null
      var inchingExpanded by rememberSaveable(details.eui64) { mutableStateOf(false) }
      Row(modifier = Modifier.fillMaxWidth().clickable { inchingExpanded = !inchingExpanded }
        .padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(Icons.Filled.PlayArrow, contentDescription = if (inchingExpanded) "Zwiń" else "Rozwiń",
          modifier = Modifier.size(28.dp).rotate(if (inchingExpanded) 90f else 0f))
        Text("Inching (tryb impulsowy)", fontWeight = FontWeight.Bold,
          style = MaterialTheme.typography.titleMedium)
      }
      if (inchingExpanded) SonoffInchingPanel(details, controller, inchingEnabled)

    }
  }
}

@Composable
private fun SonoffInchingPanel(device: ZigbeeDevice, controller: ZigbeeController, enabled: Boolean) {
  val statuses by controller.plugInchingStatus.collectAsState()
  val status = statuses[device.eui64.uppercase()]
  var last by remember(device.eui64) { mutableStateOf(controller.lastPlugInching(device.eui64)) }
  var active by remember(device.eui64) { mutableStateOf(last?.enabled ?: false) }
  var turnOn by remember(device.eui64) { mutableStateOf(last?.turnOn ?: false) }
  var seconds by remember(device.eui64) {
    mutableStateOf(last?.let { java.math.BigDecimal.valueOf(it.halfSeconds.toLong())
      .divide(java.math.BigDecimal.valueOf(2L)).stripTrailingZeros().toPlainString() } ?: "30")
  }
  var feedback by remember(device.eui64) { mutableStateOf("") }
  var confirm by remember(device.eui64) { mutableStateOf(false) }
  val ticks = runCatching { java.math.BigDecimal(seconds.replace(',', '.'))
    .multiply(java.math.BigDecimal.valueOf(2L)).intValueExact() }.getOrNull()
  val valid = enabled && ticks != null && ticks in 1..7199
  Text(if (last == null) "Brak zapisanej konfiguracji. Urządzenie nie udostępnia odczytu Inching."
    else "Ostatnia wysłana konfiguracja (zapis lokalny, bez potwierdzenia odczytem).",
    style = MaterialTheme.typography.bodySmall)
  for ((value, label) in listOf(false to "Wyłączone", true to "Włączone")) {
    Row(verticalAlignment = Alignment.CenterVertically) {
      RadioButton(selected = active == value, onClick = { active = value; feedback = "" }, enabled = enabled)
      Text(label)
    }
  }
  Text("Tryb działania", fontWeight = FontWeight.Bold)
  for ((value, label) in listOf(false to "Automatyczne wyłączenie", true to "Automatyczne włączenie")) {
    Row(verticalAlignment = Alignment.CenterVertically) {
      RadioButton(selected = turnOn == value, onClick = { turnOn = value; feedback = "" }, enabled = enabled && active)
      Text(label)
    }
  }
  OutlinedTextField(seconds, { seconds = it.take(10); feedback = "" }, enabled = enabled && active,
    label = { Text("Czas impulsu (sekundy)") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
    isError = active && (ticks == null || ticks !in 1..7199),
    supportingText = { Text("0,5–3599,5 s (maks. 59 min 59,5 s), krok 0,5 s") })
  Button(colors = panelFormActionColors(), onClick = { confirm = true }, enabled = valid, modifier = Modifier.fillMaxWidth()) { Text("Zapisz") }
  if (feedback.isNotBlank()) Text(feedback, style = MaterialTheme.typography.bodySmall)
  if (status != null) Text(status, style = MaterialTheme.typography.bodySmall)
  if (confirm) {
    PanelFormAlertDialog(onDismissRequest = { confirm = false },
      title = { Text("Zapisz ustawienia trybu impulsowego?") },
      text = { Text(if (!active) "Wyłącz tryb impulsowy (Inching)." else
        (if (turnOn) "Urządzenie automatycznie włączy się" else "Urządzenie automatycznie wyłączy się") +
          " po $seconds s od zmiany stanu.") },
      confirmButton = {
        Button(colors = panelFormActionColors(), onClick = {
          confirm = false
          if (ticks != null && controller.sendPlugInching(device.eui64,
              ZigbeeController.PlugInching(active, turnOn, ticks))) {
            last = controller.lastPlugInching(device.eui64)
            feedback = ""
          } else feedback = "Nie wysłano konfiguracji."
        }, enabled = valid) { Text("Zapisz") }
      },
      dismissButton = { OutlinedButton(colors = panelFormActionColors(), border = null, onClick = { confirm = false }) { Text("Anuluj") } })
  }
}

@Composable
private fun S60ThresholdPanel(device: ZigbeeDevice, controller: ZigbeeController, enabled: Boolean) {
  val thresholds = device.plugThresholds
  val limits = ZigbeeS60ThresholdLimits.forModel(device.modelId) ?: return
  val maxW = limits.maxPowerW
  val maxA = limits.maxCurrentA
  var power by remember(device.eui64) { mutableStateOf("") }
  var current by remember(device.eui64) { mutableStateOf("") }
  var voltage by remember(device.eui64) { mutableStateOf("") }
  var voltageEnabled by remember(device.eui64) { mutableStateOf(false) }
  var feedback by remember(device.eui64) { mutableStateOf("") }
  var confirm by remember(device.eui64) { mutableStateOf(false) }
  fun format(value: Long?): String = value?.let {
    java.math.BigDecimal.valueOf(it, 3).stripTrailingZeros().toPlainString()
  }.orEmpty()
  fun milli(value: String): Long? = runCatching {
    java.math.BigDecimal(value.replace(',', '.')).movePointRight(3).longValueExact()
  }.getOrNull()
  LaunchedEffect(device.eui64, enabled) {
    if (enabled) controller.readPlugThresholds(device.eui64)
  }
  LaunchedEffect(device.eui64, thresholds) {
    if (thresholds != null) {
      power = format(thresholds[4])
      current = format(thresholds[0])
      voltage = format(thresholds[2])
      voltageEnabled = thresholds.containsKey(2)
      feedback = ""
    }
  }
  val editable = enabled && thresholds != null
  val powerValue = milli(power)
  val currentValue = milli(current)
  val voltageValue = if (voltageEnabled) milli(voltage) else null
  val valid = editable && powerValue != null && currentValue != null &&
    (!voltageEnabled || voltageValue != null) && limits.accepts(currentValue, powerValue, voltageValue)
  Text("Maksymalna moc i prąd są wymagane. Limit napięcia jest opcjonalny.",
    style = MaterialTheme.typography.bodySmall)
  Text("To progi zabezpieczeń, nie dopuszczalne obciążenie ciągłe. Prąd znamionowy: ${limits.ratedCurrentA} A.",
    style = MaterialTheme.typography.bodySmall)
  OutlinedTextField(power, { power = it.take(12); feedback = "" }, enabled = editable,
    label = { Text("Maksymalna moc (W)") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
    supportingText = { Text("0,1 – $maxW W") })
  OutlinedTextField(current, { current = it.take(12); feedback = "" }, enabled = editable,
    label = { Text("Maksymalny prąd (A)") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
    supportingText = { Text("0,1 – $maxA A") })
  Row(verticalAlignment = Alignment.CenterVertically) {
    Checkbox(checked = voltageEnabled, onCheckedChange = { voltageEnabled = it; feedback = "" },
      enabled = editable)
    Text("Zabezpieczenie przed zbyt wysokim napięciem")
  }
  OutlinedTextField(voltage, { voltage = it.take(12); feedback = "" }, enabled = editable && voltageEnabled,
    label = { Text("Maksymalne napięcie (V)") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
    supportingText = { Text("165 – 277 V") })
  Text("Istniejące dolne progi pozostają bez zmian.", style = MaterialTheme.typography.bodySmall)
  Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
    OutlinedButton(colors = panelFormActionColors(), border = null, onClick = { feedback = ""; controller.readPlugThresholds(device.eui64) },
      enabled = enabled, modifier = Modifier.weight(1f)) { Text("Odczytaj") }
    Button(colors = panelFormActionColors(), onClick = { confirm = true }, enabled = valid, modifier = Modifier.weight(1f)) { Text("Zapisz") }
  }
  Text(device.plugThresholdStatus, style = MaterialTheme.typography.bodySmall)
  if (feedback.isNotBlank()) Text(feedback, color = MaterialTheme.colorScheme.error,
    style = MaterialTheme.typography.bodySmall)
  if (confirm) {
    PanelFormAlertDialog(onDismissRequest = { confirm = false },
      title = { Text("Zapisz progi zabezpieczenia?") },
      text = { Text("Moc: $power W\nPrąd: $current A\nNapięcie: " +
        if (voltageEnabled) "$voltage V" else "wyłączony górny próg") },
      confirmButton = {
        Button(colors = panelFormActionColors(), onClick = {
          confirm = false
          if (!valid || powerValue == null || currentValue == null ||
              !controller.writePlugThresholds(device.eui64, currentValue, powerValue, voltageValue)) {
            feedback = "Nie zapisano: sprawdź odczyt, zakresy i istniejące dolne progi."
          }
        }, enabled = valid) { Text("Zapisz") }
      },
      dismissButton = { OutlinedButton(colors = panelFormActionColors(), border = null, onClick = { confirm = false }) { Text("Anuluj") } })
  }
}

@Composable
internal fun ZigbeeEnergyDialog(
  device: ZigbeeDevice,
  name: String,
  gatewayOnline: Boolean,
  controller: ZigbeeController,
  onDismiss: () -> Unit
) {
  val available = gatewayOnline && device.reachable != false &&
    device.otaPendingVersion == null
  LaunchedEffect(device.eui64, available) {
    while (available) {
      if (ZigbeeMetering.privateSonoff(device)) controller.readPlugMeasurements(device.eui64)
      else controller.readCloudPlugMeasurements(device.eui64)
      delay(10_000L)
    }
  }
  PanelFormDialog(onDismissRequest = onDismiss) {
    Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surface,
      modifier = Modifier.fillMaxWidth().widthIn(max = 520.dp)) {
      Column(modifier = Modifier.fillMaxWidth().padding(22.dp),
        verticalArrangement = Arrangement.spacedBy(15.dp)) {
        Text("Pomiary energii", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
        Text(name, style = MaterialTheme.typography.bodyMedium)
        HorizontalDivider()
        val measured = ZigbeeMetering.reading(device, android.os.SystemClock.elapsedRealtime())
        val readings = buildList {
          add(Triple(measured.power, "Moc", "W"))
          add(Triple(measured.voltage, "Napięcie", "V"))
          add(Triple(measured.current, "Prąd", "A"))
          add(Triple(measured.energy, "Energia całkowita", "kWh"))
          if (ZigbeeMetering.privateSonoff(device)) {
            add(Triple(device.plugMeasurements[0x7009]?.div(1000.0), "Energia dzisiaj", "kWh"))
            add(Triple(device.plugMeasurements[0x700B]?.div(1000.0), "Energia wczoraj", "kWh"))
            add(Triple(device.plugMeasurements[0x700A]?.div(1000.0), "Energia w tym miesiącu", "kWh"))
          }
        }
        for ((reading, label, unit) in readings) {
          val value = reading?.let {
            val format = when (unit) { "W" -> "%.2f %s"; "V" -> "%.1f %s"; else -> "%.3f %s" }
            String.format(java.util.Locale.forLanguageTag("pl-PL"), format, it, unit)
          } ?: "—"
          Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically) {
            Text(label, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
            Text(value, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
          }
        }
        HorizontalDivider()
        Text(if (available) "Pomiary na żywo • odświeżanie co 10 s" else "Brak połączenia • ostatnie odczyty",
          style = MaterialTheme.typography.bodySmall)
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
          OutlinedButton(colors = panelFormActionColors(), border = null, onClick = onDismiss) { Text("Zamknij") }
        }
      }
    }
  }
}

// Identical shared socket artwork; no Matter runtime dependency in Lite.
@Composable
internal fun ZigbeeSocketIcon(energized: Boolean, iconSize: androidx.compose.ui.unit.Dp = 56.dp) {
  Canvas(modifier = Modifier.size(iconSize)) {
    val r = size.minDimension * 0.45f
    val c = Offset(size.width / 2f, size.height / 2f)
    if (energized) drawCircle(Color(0x5523D76E), radius = r * 1.1f, center = c)
    drawCircle(Color(0xFFDEE3E1), radius = r, center = c)
    drawCircle(Color(0xFFADB8B5), radius = r * 0.82f, center = c)
    drawCircle(Color(0xFFE9EEEB), radius = r * 0.72f, center = c)
    drawCircle(Color(0xFF82948B), radius = r * 0.68f, center = c, style = Stroke(width = r * 0.035f))
    val holeColor = Color(0xFF26322D)
    drawCircle(holeColor, radius = r * 0.12f, center = Offset(c.x - r * 0.34f, c.y + r * 0.1f))
    drawCircle(holeColor, radius = r * 0.12f, center = Offset(c.x + r * 0.34f, c.y + r * 0.1f))
    drawRoundRect(
      holeColor,
      topLeft = Offset(c.x - r * 0.085f, c.y - r * 0.72f),
      size = Size(r * 0.17f, r * 0.34f),
      cornerRadius = CornerRadius(r * 0.07f)
    )
  }
}
