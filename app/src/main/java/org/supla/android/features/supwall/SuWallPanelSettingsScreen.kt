package org.supla.android.features.supwall

// SPDX-License-Identifier: GPL-2.0-or-later
// Settings sections extracted from SUPLA(t)/LocalPanelScreen.kt.

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import org.supla.android.core.storage.LocalApplicationPreferences
import org.supla.android.data.model.general.ScreenOrientation
import org.supla.android.extensions.findActivity
import org.supla.android.extensions.setupOrientationLock
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import org.supla.android.R
import org.supla.android.BuildConfig
import org.supla.android.main.scaffold.screenPaddings
import org.supla.android.main.topbar.ManageTopBar
import org.supla.android.main.topbar.TopBarState
import org.supla.core.shared.infrastructure.localizedString

@Composable
internal fun SuWallPanelSettingsScreen(connected: Boolean) {
  ManageTopBar(state = TopBarState(title = localizedString(R.string.suwall_settings)))
  val context = LocalContext.current
  val channels = rememberSupWallChannels(connected)
  val mqtt = rememberPanelMqtt()
  val preferences = LocalApplicationPreferences.current
  var orientation by remember { mutableStateOf(preferences.screenOrientation) }
  var verticalTabs by remember { mutableStateOf(PanelNavigationPrefs.isVertical(context)) }
  var sidebarWidth by remember { mutableStateOf(PanelNavigationPrefs.sidebarWidth(context)) }
  Column(
    modifier = Modifier.fillMaxSize().screenPaddings()
      .background(MaterialTheme.colorScheme.background)
      .verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 12.dp),
    verticalArrangement = Arrangement.spacedBy(12.dp)
  ) {
    CollapsibleSection(title = "Wygaszacz ekranu") {
      SupWallSaverSettings(channels)
    }
    CollapsibleSection(title = stringResource(R.string.settings_screen_orientation)) {
      ScreenOrientation.entries.forEach { option ->
        val select = {
          orientation = option
          preferences.screenOrientation = option
          context.findActivity()?.setupOrientationLock(option)
          Unit
        }
        Row(Modifier.fillMaxWidth().clickable(onClick = select),
          verticalAlignment = Alignment.CenterVertically) {
          RadioButton(selected = orientation == option, onClick = select)
          Text(stringResource(option.labelRes))
        }
      }
    }
    CollapsibleSection(title = "Układ zakładek") {
      PanelNavigationSettings(
        vertical = verticalTabs,
        width = sidebarWidth,
        onVerticalChanged = {
          verticalTabs = it
          PanelNavigationPrefs.setVertical(context, it)
        },
        onWidthChanged = {
          sidebarWidth = it
          PanelNavigationPrefs.setSidebarWidth(context, it)
        }
      )
    }
    CollapsibleSection(title = "Pokazuj Na Stronie Głównej") {
      WeatherSettingsContent(onSettingsChanged = {}) {
        var alarmsVisible by remember { mutableStateOf(DashboardTilePrefs.alarmsVisible(context)) }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
          Switch(checked = alarmsVisible, onCheckedChange = {
            alarmsVisible = it
            DashboardTilePrefs.setAlarmsVisible(context, it)
          })
          Text("Pokazuj alarmy")
        }
      }
    }
    CollapsibleSection(title = "MQTT") {
      SuplaMqttConfigContent(mqtt)
      HorizontalDivider(Modifier.padding(vertical = 12.dp))
      SuplaMqttDisplayContent(mqtt)
    }
    SupLanSettings()
    if (BuildConfig.BUILD_TYPE == "internaltest" && context.packageName == "org.supwall.android.t") {
      CollapsibleSection(title = "Aktualizacje aplikacji") {
        PanelApkUpdateContent()
      }
    }
  }
}

@Composable
private fun CollapsibleSection(title: String, content: @Composable () -> Unit) {
  var expanded by rememberSaveable(title) { mutableStateOf(false) }
  Card(
    modifier = Modifier.fillMaxWidth(),
    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    elevation = CardDefaults.cardElevation(defaultElevation = 4.dp)
  ) {
    Column {
      Row(
        modifier = Modifier.fillMaxWidth()
          .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.15f))
          .clickable { expanded = !expanded }.padding(12.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
      ) {
        Text(text = title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold,
          color = MaterialTheme.colorScheme.primary)
        Text(text = if (expanded) "▲" else "▼", style = MaterialTheme.typography.titleLarge,
          fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
      }
      AnimatedVisibility(visible = expanded) {
        Column(modifier = Modifier.padding(12.dp)) { content() }
      }
    }
  }
}
