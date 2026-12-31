package org.supla.android.features.supwall

// Adapted from SUPLA(t)/LocalPanelScreen.kt. MQTT display values and alarm rules.
import android.content.Context
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import org.supla.android.features.localpanel.DisplayWatch
import org.supla.android.features.localpanel.SuplaMqttConfig
import org.supla.android.features.localpanel.SuplaMqttController

internal const val EXTERNAL_THERMOMETER_WATCH_NAME = "Termometr zewnętrzny"
internal const val EXTERNAL_HUMIDITY_WATCH_NAME = "Wilgotność zewnętrzna"

internal fun formatMqttNumber(raw: String): String {
  val value = raw.toDoubleOrNull() ?: return raw
  val normalized = if (kotlin.math.abs(value) > 1000) value / 1_000_000 else value
  return "%.1f".format(normalized)
}

// Same lifetime as SUPLA(t)'s LocalPanelControllers; no automatic connection
// until the user has entered their own broker address.
internal object PanelMqtt {
  val controller = SuplaMqttController(PanelAlarms.controller::reportExternal)
  private var initialized = false
  @Synchronized fun initialize(context: Context) {
    if (initialized) return
    initialized = true
    PanelAlarms.initialize(context)
    controller.loadSavedConfig(context.applicationContext)
    if (controller.state.value.config.host.isNotBlank()) {
      controller.connect(context.applicationContext)
    }
  }
}

@Composable
internal fun rememberPanelMqtt(): SuplaMqttController {
  val context = LocalContext.current.applicationContext
  LaunchedEffect(context) { PanelMqtt.initialize(context) }
  return PanelMqtt.controller
}

@Composable
internal fun SuplaMqttConfigContent(controller: SuplaMqttController) {
  val context = androidx.compose.ui.platform.LocalContext.current
  val state by controller.state.collectAsState()

  var host by remember(state.config.host) { mutableStateOf(state.config.host) }
  var port by remember(state.config.port) { mutableStateOf(state.config.port.toString()) }
  var username by remember(state.config.username) { mutableStateOf(state.config.username) }
  var password by remember(state.config.password) { mutableStateOf(state.config.password) }
  var useTls by remember(state.config.useTls) { mutableStateOf(state.config.useTls) }

  Text(
    text = "Broker MQTT",
    style = MaterialTheme.typography.titleMedium,
    fontWeight = FontWeight.Bold
  )
  Text(
    text = "Połącz z własnym brokerem MQTT w sieci lokalnej lub zdalnej. Docelowy broker bramki Zigbee jest osobnym serwerem.",
    style = MaterialTheme.typography.bodySmall,
    color = Color.Gray,
    modifier = Modifier.padding(top = 3.dp, bottom = 6.dp)
  )
  Text(
    text = if (state.connected) "Status: połączono" else "Status: rozłączono" + (state.lastError?.let { " ($it)" } ?: ""),
    style = MaterialTheme.typography.bodyMedium,
    fontWeight = FontWeight.Bold,
    color = if (state.connected) Color(0xFF12A71E) else Color(0xFFD32F2F),
    modifier = Modifier.padding(top = 4.dp)
  )

  OutlinedTextField(
    value = host, onValueChange = { host = it },
    label = { Text("Host brokera") }, singleLine = true,
    modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
  )
  Row(modifier = Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
    OutlinedTextField(
      value = port, onValueChange = { port = it },
      label = { Text("Port") }, singleLine = true, modifier = Modifier.weight(1f)
    )
    Row(modifier = Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
      Text(text = "TLS", modifier = Modifier.padding(end = 8.dp))
      Switch(checked = useTls, onCheckedChange = { useTls = it })
    }
  }
  OutlinedTextField(
    value = username, onValueChange = { username = it },
    label = { Text("Login") }, singleLine = true,
    modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
  )
  OutlinedTextField(
    value = password, onValueChange = { password = it },
    visualTransformation = PasswordVisualTransformation(),
    label = { Text("Hasło") }, singleLine = true,
    modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
  )
  Button(
    colors = panelFormActionColors(),
    enabled = host.isNotBlank() && port.toIntOrNull()?.let { it in 1..65535 } == true,
    onClick = {
      val portInt = port.toIntOrNull() ?: return@Button
      controller.updateConfig(context, SuplaMqttConfig(host.trim(), portInt, username, password, useTls))
      controller.connect(context)
    },
    modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
  ) { Text("Zapisz i połącz") }
  if (state.connected) {
    OutlinedButton(onClick = { controller.disconnect() }, modifier = Modifier.fillMaxWidth()) {
      Text("Rozłącz")
    }
  }
}

@Composable
internal fun SuplaMqttDisplayContent(controller: SuplaMqttController) {
  val context = androidx.compose.ui.platform.LocalContext.current
  val state by controller.state.collectAsState()

  Text(
    text = "Wyświetlane na ekranie głównym",
    style = MaterialTheme.typography.titleMedium,
    fontWeight = FontWeight.Bold
  )
  Text(
    text = "Wartości z MQTT widoczne na stronie głównej. Nie są to alarmy.",
    style = MaterialTheme.typography.bodySmall,
    color = Color.Gray,
    modifier = Modifier.padding(top = 3.dp, bottom = 8.dp)
  )

  Text(text = "Termometr zewnętrzny", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
  val existingThermometerWatch = state.displayWatches.firstOrNull { it.name == EXTERNAL_THERMOMETER_WATCH_NAME }
  var thermometerTopic by remember(existingThermometerWatch?.topic) { mutableStateOf(existingThermometerWatch?.topic ?: "") }
  OutlinedTextField(
    value = thermometerTopic, onValueChange = { thermometerTopic = it },
    label = { Text("Temat MQTT czujnika") }, singleLine = true,
    modifier = Modifier.fillMaxWidth().padding(top = 6.dp)
  )
  Row(modifier = Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
    Button(colors = panelFormActionColors(), onClick = {
      if (thermometerTopic.isNotBlank()) {
        if (existingThermometerWatch != null) controller.removeDisplayWatch(context, EXTERNAL_THERMOMETER_WATCH_NAME)
        controller.addDisplayWatch(context, DisplayWatch(EXTERNAL_THERMOMETER_WATCH_NAME, thermometerTopic.trim()))
        if (thermometerTopic.endsWith("/temperature")) {
          val humidityTopic = thermometerTopic.removeSuffix("/temperature") + "/humidity"
          if (state.displayWatches.any { it.name == EXTERNAL_HUMIDITY_WATCH_NAME }) {
            controller.removeDisplayWatch(context, EXTERNAL_HUMIDITY_WATCH_NAME)
          }
          controller.addDisplayWatch(context, DisplayWatch(EXTERNAL_HUMIDITY_WATCH_NAME, humidityTopic))
        }
      }
    }) { Text("Zapisz") }
    if (existingThermometerWatch != null) {
      OutlinedButton(onClick = {
        controller.removeDisplayWatch(context, EXTERNAL_THERMOMETER_WATCH_NAME)
        controller.removeDisplayWatch(context, EXTERNAL_HUMIDITY_WATCH_NAME)
        thermometerTopic = ""
      },
        colors = ButtonDefaults.outlinedButtonColors(contentColor = Color(0xFFD32F2F)),
        border = BorderStroke(1.dp, Color(0xFFD32F2F))
      ) { Text("Usuń") }
    }
  }
}
