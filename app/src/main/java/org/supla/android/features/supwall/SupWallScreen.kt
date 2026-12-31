package org.supla.android.features.supwall

// SPDX-License-Identifier: GPL-2.0-or-later
// Local panel shell adapted from SUPLA(t)/LocalPanelScreen.kt.

import android.content.SharedPreferences
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import org.supla.android.R
import org.supla.android.main.LocalNavigator
import org.supla.android.main.MainRoute
import org.supla.android.main.scaffold.LocalScaffoldPadding
import org.supla.android.main.scaffold.screenPaddings
import org.supla.android.main.topbar.ManageTopBar
import org.supla.android.main.topbar.TopBarState
import org.supla.android.main.view.StandardTopBar
import org.supla.core.shared.infrastructure.localizedString

/** Re-read persisted panel options when another route edits them. */
@Composable
internal fun rememberPanelPreferenceRevision(vararg names: String): Int {
  val context = LocalContext.current
  val keys = names.toList()
  var revision by remember(context, keys) { mutableIntStateOf(0) }
  DisposableEffect(context, keys) {
    val preferences = keys.map { context.getSharedPreferences(it, android.content.Context.MODE_PRIVATE) }
    val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> revision++ }
    preferences.forEach { it.registerOnSharedPreferenceChangeListener(listener) }
    onDispose { preferences.forEach { it.unregisterOnSharedPreferenceChangeListener(listener) } }
  }
  return revision
}

@Composable
fun SupWallScreen(connected: Boolean = true) {
  val channels = rememberSupWallChannels(connected)
  SupWallSaver(channels) { idleTracker ->
    LocalHomePanel(Modifier.fillMaxSize().screenPaddings().then(idleTracker), connected)
  }
}

@Composable
private fun LocalHomePanel(modifier: Modifier, connected: Boolean) {
  val context = LocalContext.current
  val navigator = LocalNavigator.current
  val mqtt = rememberPanelMqtt()
  val mqttState by mqtt.state.collectAsState()
  val alarms = PanelAlarms.controller
  val alarmsState by alarms.state.collectAsState()
  val visibleActive = alarmsState.activeAlarms.filterNot { it.name in alarmsState.ignoredAlarms }
  val unacknowledged = alarmsState.history.filter { !it.acknowledged && it.name !in alarmsState.ignoredAlarms }
    .maxByOrNull { it.startedAt }
  val alarmReady = (alarmsState.localBridgeListening || (mqttState.connected && mqttState.watches.isNotEmpty())) &&
    (!alarmsState.localBridgeEnabled || alarmsState.localBridgeListening) &&
    (mqttState.watches.isEmpty() || mqttState.connected)
  val externalTemp = mqttState.displayValues[EXTERNAL_THERMOMETER_WATCH_NAME]?.takeIf { mqttState.connected }
  val externalHumidity = mqttState.displayValues[EXTERNAL_HUMIDITY_WATCH_NAME]?.takeIf { mqttState.connected }
  val revision = rememberPanelPreferenceRevision("local_panel_nav_layout_v1", "local_panel_weather_v1", "supwall_weather_v1")
  val verticalTabs = remember(revision) { PanelNavigationPrefs.isVertical(context) }
  val sidebarWidth = remember(revision) { PanelNavigationPrefs.sidebarWidth(context) }
  val tileHeight = remember(revision) { PanelNavigationPrefs.tileHeight(context) }
  val dashboardRevision = rememberPanelPreferenceRevision(DASHBOARD_TILE_PREFS)
  val showWeather = remember(revision, dashboardRevision) { WeatherService.visible(context) }
  val showAlarms = remember(dashboardRevision) { DashboardTilePrefs.alarmsVisible(context) }
  var editing by rememberSaveable { mutableStateOf(false) }
  var showSystemInfo by rememberSaveable { mutableStateOf(false) }
  var tabOrder by remember(context) { mutableStateOf(loadTabOrder(context)) }
  // Zigbee and later tabs become visible with the real local modules, not placeholders.
  val visibleIds = tabOrder.filter { it == 0 || it == 1 || it == 4 }
  var selectedPage by rememberSaveable { mutableIntStateOf(0) }
  val reorder: (List<Int>) -> Unit = {
    tabOrder = it
    saveTabOrder(context, it)
  }
  val navigation: @Composable () -> Unit = {
    PanelNavigationTabs(
      vertical = verticalTabs, editing = editing,
      sidebarWidth = sidebarWidth, tileHeight = tileHeight,
      onSidebarWidthChanged = { PanelNavigationPrefs.setSidebarWidth(context, it) },
      onTileHeightChanged = { PanelNavigationPrefs.setTileHeight(context, it) },
      order = tabOrder, visibleIds = visibleIds, selectedPage = selectedPage,
      onSelected = { selectedPage = it }, onReorder = reorder
    )
  }
  Column(modifier.background(MaterialTheme.colorScheme.background)) {
    Row(
      modifier = Modifier.fillMaxWidth().height(40.dp).background(PanelFormActionGreen),
      horizontalArrangement = Arrangement.End,
      verticalAlignment = Alignment.CenterVertically
    ) {
      PanelBluetoothSwitch()
      Spacer(Modifier.weight(1f))
      IconButton(onClick = { editing = !editing }) {
        Icon(if (editing) Icons.Default.Check else Icons.Default.Edit,
          contentDescription = stringResource(if (editing) R.string.supwall_done else R.string.supwall_edit),
          tint = Color.White)
      }
      // Offline has no original SUPLA drawer. Open exactly the same settings route.
      if (!connected) {
        IconButton(onClick = { navigator?.navigateTo(MainRoute.SupWallSettings(false)) }) {
          Icon(Icons.Default.Settings, contentDescription = stringResource(R.string.suwall_settings), tint = Color.White)
        }
      }
      IconButton(onClick = { showSystemInfo = true }) {
        Icon(Icons.Default.Info, contentDescription = "System Info", tint = Color.White)
      }
    }
    if (showSystemInfo) PanelSystemInfoDialog(onDismiss = { showSystemInfo = false })

    Row(Modifier.weight(1f)) {
      if (verticalTabs) navigation()
      Column(Modifier.weight(1f)) {
        if (!verticalTabs) navigation()
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
          val pageViewportHeight = maxHeight
          key(selectedPage) {
            Column(
              modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState())
                .background(if (MaterialTheme.colorScheme.background.red < .35f)
                  Color(0xFF1D2621) else Color(0xFFE7EEE9))
                .padding(horizontal = 16.dp, vertical = 14.dp),
              verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
              when (selectedPage) {
                1 -> ZigbeeContent()
                4 -> PanelAlarmContent(alarms, mqtt)
                else -> {
                  if (unacknowledged != null) {
                    Card(Modifier.fillMaxWidth(),
                      colors = CardDefaults.cardColors(containerColor = if (unacknowledged.endedAt == null)
                        Color(0xFFFFEBEE) else Color(0xFFFFF3E0))) {
                      Column(Modifier.fillMaxWidth().padding(14.dp)) {
                        Text(if (unacknowledged.endedAt == null) "ALARM AKTYWNY" else "NIEPOTWIERDZONY ALARM",
                          color = Color(0xFFB5262D), style = MaterialTheme.typography.titleMedium)
                        Text(unacknowledged.name, color = Color(0xFF552C27), style = MaterialTheme.typography.titleLarge)
                        Button(colors = panelFormActionColors(),
                          onClick = { alarms.acknowledgeHistoryEntry(unacknowledged.id) },
                          modifier = Modifier.fillMaxWidth()) { Text("Potwierdź") }
                      }
                    }
                  }
                  TouchDashboard(
                    showWeather = showWeather,
                    showAlarms = showAlarms,
                    availableHeight = (pageViewportHeight - 52.dp).coerceAtLeast(200.dp),
                    weatherRefreshToken = revision,
                    editMode = editing,
                    indoorTemperature = null, indoorHumidity = null,
                    outdoorTemperature = externalTemp?.let { "${formatMqttNumber(it)}°C" },
                    outdoorHumidity = externalHumidity?.let { "${formatMqttNumber(it)}%" },
                    alarmLabel = visibleActive.firstOrNull()?.name ?: unacknowledged?.name,
                    hasActiveAlarm = visibleActive.isNotEmpty(),
                    hasUnacknowledgedAlarm = unacknowledged != null,
                    alarmOnline = alarmReady,
                    onOpenAlarms = { selectedPage = 4 }
                  )
                }
              }
            }
          }
        }
      }
    }
  }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SupWallOfflineScreen() {
  ManageTopBar(state = TopBarState(title = localizedString(R.string.navbar_supwall)))
  Scaffold(topBar = { StandardTopBar(supWallBrand = true) }) { paddings ->
    CompositionLocalProvider(LocalScaffoldPadding provides paddings) {
      SupWallScreen(connected = false)
    }
  }
}
