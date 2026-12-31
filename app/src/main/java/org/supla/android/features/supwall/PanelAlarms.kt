package org.supla.android.features.supwall

// Port of SUPLA(t)/LocalPanelScreen.kt alarm sections; no hardware LED control in Lite.
import android.Manifest
import android.content.Context
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationManagerCompat
import org.supla.android.features.localpanel.AlarmController
import org.supla.android.features.localpanel.AlarmSource
import org.supla.android.features.localpanel.SuplaMqttController
import org.supla.android.features.localpanel.SuplaWatch
import org.supla.android.features.localpanel.WatchOperator

internal object PanelAlarms {
  val controller = AlarmController()
  fun initialize(context: Context) = controller.start(context.applicationContext)
}

private data class AlarmNavTile(val key: String, val title: String, val subtitle: String, val highlight: Color)

@Composable
internal fun PanelAlarmContent(alarms: AlarmController, mqtt: SuplaMqttController) {
  val state by alarms.state.collectAsState()
  val mqttState by mqtt.state.collectAsState()
  val local = state.activeAlarms.filter { it.source == AlarmSource.OFFLINE }
  val cloud = state.activeAlarms.filter { it.source == AlarmSource.ONLINE }
  fun subtitle(active: List<org.supla.android.features.localpanel.ActiveAlarm>, status: String): String {
    val unconfirmed = active.count { !it.acknowledged }
    return when {
      unconfirmed > 0 -> "ALARM • $unconfirmed niepotwierdzone"
      active.isNotEmpty() -> "Alarm potwierdzony • ${active.size} aktywne"
      else -> status
    }
  }
  fun color(active: List<org.supla.android.features.localpanel.ActiveAlarm>, ready: Boolean): Color =
    when {
      active.any { !it.acknowledged } -> Color(0xFFD32F2F)
      active.isNotEmpty() -> Color(0xFFFF9800)
      ready -> PanelFormActionGreen
      else -> Color.Gray
    }
  val tiles = listOf(
    AlarmNavTile("offline", "Alarmy Lokalne", subtitle(local, when {
      state.localBridgeListening -> "Nasłuchuję (bez internetu)"
      state.localBridgeEnabled -> "Nie nasłuchuję"
      else -> "Wyłączone"
    }), color(local, state.localBridgeListening)),
    AlarmNavTile("cloud", "Alarmy z Cloud / MQTT",
      subtitle(cloud, if (mqttState.connected) "Połączono" else "Rozłączono"),
      color(cloud, mqttState.connected)),
    AlarmNavTile("history", "Historia Alarmów",
      if (state.historyRetentionDays == 0) "Historia wyłączona" else "${state.history.size} wpisów",
      PanelFormActionGreen),
    AlarmNavTile("settings", "Ustawienia alarmów", "Dźwięk i głos", PanelFormActionGreen)
  )
  var opened by rememberSaveable { mutableStateOf<String?>(null) }
  if (opened == null) {
    AlarmTilesGrid(tiles, "", onSelect = { opened = it })
  } else {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(10.dp)) {
      OutlinedButton(colors = panelFormActionColors(), border = null, onClick = { opened = null }) { Text("Cofnij") }
      Text(tiles.firstOrNull { it.key == opened }?.title ?: "Alarmy",
        style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
    }
    Card(Modifier.fillMaxWidth(), colors = panelTileColors(MaterialTheme.colorScheme.surface),
      elevation = CardDefaults.cardElevation(defaultElevation = 4.dp)) {
      Column(Modifier.fillMaxWidth().padding(14.dp)) {
        when (opened) {
          "offline" -> {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
              Text("Odbiornik MQTT (1884)", modifier = Modifier.weight(1f))
              Switch(checked = state.localBridgeEnabled, onCheckedChange = alarms::setLocalBridgeEnabled)
            }
            Text("Tylko w zaufanej sieci lokalnej. Odbiornik nie wymaga hasła.",
              style = MaterialTheme.typography.bodySmall)
            if (state.localBridgeEnabled && !state.localBridgeListening) {
              Text("Odbiornik nie nasłuchuje. Sprawdź, czy inna aplikacja nie używa portu 1884.")
              OutlinedButton(onClick = { alarms.setLocalBridgeEnabled(true) }) { Text("Ponów") }
            }
            ActiveAlarmContent(alarms, AlarmSource.OFFLINE, "Brak aktywnych alarmów lokalnych", true)
          }
          "cloud" -> {
            ActiveAlarmContent(alarms, AlarmSource.ONLINE, "Brak aktywnych alarmów MQTT", false)
            HorizontalDivider(Modifier.padding(vertical = 12.dp))
            CloudAlarmRulesContent(mqtt)
          }
          "history" -> AlarmHistoryContent(alarms)
          "settings" -> AlarmSettingsContent(alarms, mqtt)
        }
      }
    }
  }
}

@Composable
private fun AlarmToggle(label: String, checked: Boolean, change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
      Text(label, Modifier.weight(1f))
      Switch(checked = checked, onCheckedChange = change)
    }
  }

@Composable
private fun AlarmSettingsContent(controller: AlarmController, mqtt: SuplaMqttController) {
  val state by controller.state.collectAsState()
  val mqttState by mqtt.state.collectAsState()
  val context = LocalContext.current
  var notificationsEnabled by remember { mutableStateOf(NotificationManagerCompat.from(context).areNotificationsEnabled()) }
  val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
    notificationsEnabled = NotificationManagerCompat.from(context).areNotificationsEnabled()
  }
  if (Build.VERSION.SDK_INT >= 33 && !notificationsEnabled) {
    OutlinedButton(onClick = { permission.launch(Manifest.permission.POST_NOTIFICATIONS) }) {
      Text("Włącz powiadomienia")
    }
  }
  AlarmToggle("Dźwięk alarmu", state.alarmSoundEnabled, controller::setAlarmSoundEnabled)
  AlarmToggle("Komunikaty głosowe", state.voiceEnabled, controller::setVoiceEnabled)
  if (state.voiceEnabled) {
    if (state.voiceNames.isEmpty()) Text("Brak dostępnych polskich głosów offline.")
    state.voiceNames.forEach { name ->
      Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        RadioButton(state.selectedVoiceName == name, onClick = { controller.setSelectedVoice(name) })
        Text(name, Modifier.weight(1f))
        TextButton(onClick = { controller.previewVoice(name) }) { Text("Odsłuchaj") }
      }
    }
  }
  AlarmToggle("Godziny ciszy", state.quietHoursEnabled, controller::setQuietHoursEnabled)
  if (state.quietHoursEnabled) {
    var from by remember(state.quietHoursFrom) { mutableStateOf(state.quietHoursFrom) }
    var to by remember(state.quietHoursTo) { mutableStateOf(state.quietHoursTo) }
    val valid = Regex("^(?:[01][0-9]|2[0-3]):[0-5][0-9]$")
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
      OutlinedTextField(from, { from = it }, label = { Text("Od HH:mm") }, modifier = Modifier.weight(1f), singleLine = true)
      OutlinedTextField(to, { to = it }, label = { Text("Do HH:mm") }, modifier = Modifier.weight(1f), singleLine = true)
    }
    Button(colors = panelFormActionColors(), enabled = valid.matches(from) && valid.matches(to),
      onClick = { controller.setQuietHoursRange(from, to) }) { Text("Zapisz") }
  }
  val names = (mqttState.watches.map { it.name } + state.history.map { it.name } + state.ignoredAlarms).distinct()
  names.forEach { name ->
    key(name) {
      HorizontalDivider(Modifier.padding(vertical = 8.dp))
      Text(name, fontWeight = FontWeight.Bold)
      AlarmToggle("Ignoruj powiadomienia", name in state.ignoredAlarms) { controller.setAlarmIgnored(name, it) }
      if (state.voiceEnabled) {
        var message by remember(name, state.voiceMessages[name]) { mutableStateOf(state.voiceMessages[name].orEmpty()) }
        OutlinedTextField(message, { message = it }, label = { Text("Komunikat głosowy") }, modifier = Modifier.fillMaxWidth())
        Button(colors = panelFormActionColors(), onClick = { controller.setAlarmVoiceMessage(name, message) }) { Text("Zapisz") }
      }
    }
  }
}

@Composable
private fun AlarmTilesGrid(
  tiles: List<AlarmNavTile>,
  selectedKey: String,
  onSelect: (String) -> Unit
) {
  if (tiles.isEmpty()) return
  Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
    tiles.chunked(2).forEach { pair ->
      Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        pair.forEach { tile ->
          val selected = tile.key == selectedKey
          Card(
            modifier = Modifier
              .weight(1f)
              .clickable { onSelect(tile.key) },
            colors = panelTileColors(MaterialTheme.colorScheme.surface),
            elevation = CardDefaults.cardElevation(defaultElevation = if (selected) 6.dp else 3.dp),
            border = if (selected) BorderStroke(2.dp, tile.highlight) else BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.25f))
          ) {
            Column(modifier = Modifier.padding(18.dp)) {
              Text(
                text = tile.title,
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.primary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
              )
              Text(
                text = tile.subtitle,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Medium,
                color = tile.highlight,
                modifier = Modifier.padding(top = 6.dp)
              )
              Text(
                text = if (selected) "Otwarta sekcja" else "Dotknij, aby otworzyć",
                style = MaterialTheme.typography.bodySmall,
                color = Color.Gray,
                modifier = Modifier.padding(top = 6.dp)
              )
            }
          }
        }
        if (pair.size == 1) {
          androidx.compose.foundation.layout.Spacer(modifier = Modifier.weight(1f))
        }
      }
    }
  }
}

@Composable
private fun CloudAlarmRulesContent(controller: SuplaMqttController) {
  val context = androidx.compose.ui.platform.LocalContext.current
  val state by controller.state.collectAsState()

  var showAlarmForm by rememberSaveable { mutableStateOf(false) }
  var alarmWatchName by remember { mutableStateOf("") }
  var alarmWatchTopic by remember { mutableStateOf("") }
  var alarmWatchOperator by remember { mutableStateOf(WatchOperator.GREATER) }
  var alarmWatchThreshold by remember { mutableStateOf("") }
  var editingAlarmName by remember { mutableStateOf<String?>(null) }

  Button(
    colors = panelFormActionColors(),
    onClick = {
      if (editingAlarmName == null) {
        alarmWatchName = ""
        alarmWatchTopic = ""
        alarmWatchOperator = WatchOperator.GREATER
        alarmWatchThreshold = ""
      }
      showAlarmForm = !showAlarmForm
    },
    modifier = Modifier.fillMaxWidth()
  ) { Text(if (showAlarmForm && editingAlarmName == null) "SCHOWAJ FORMULARZ" else "DODAJ ALARM") }

  if (showAlarmForm) {
    Card(
      modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
      colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
    ) {
      Column(modifier = Modifier.fillMaxWidth().padding(14.dp)) {
        Text(
          text = if (editingAlarmName == null) "Nowy alarm" else "Edycja alarmu: ${editingAlarmName}",
          style = MaterialTheme.typography.titleMedium,
          fontWeight = FontWeight.Bold
        )
        OutlinedTextField(
          value = alarmWatchName, onValueChange = { alarmWatchName = it },
          label = { Text("Własna nazwa alarmu") }, singleLine = true,
          modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
        )
        OutlinedTextField(
          value = alarmWatchTopic, onValueChange = { alarmWatchTopic = it },
          label = { Text("Pełny temat MQTT") }, singleLine = true,
          modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
        )
        Text(text = "Warunek alarmu", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 10.dp, bottom = 4.dp))
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
          listOf(
            WatchOperator.GREATER to ">",
            WatchOperator.LESS to "<",
            WatchOperator.EQUALS to "="
          ).forEach { (operator, label) ->
            if (alarmWatchOperator == operator) {
              Button(colors = panelFormActionColors(), onClick = { alarmWatchOperator = operator }, modifier = Modifier.weight(1f)) { Text(label) }
            } else {
              OutlinedButton(onClick = { alarmWatchOperator = operator }, modifier = Modifier.weight(1f)) { Text(label) }
            }
          }
        }
        OutlinedTextField(
          value = alarmWatchThreshold, onValueChange = { alarmWatchThreshold = it },
          label = { Text("Próg / wartość") }, singleLine = true,
          modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
        )
        Button(
          colors = panelFormActionColors(),
          onClick = {
            if (alarmWatchName.isNotBlank() && alarmWatchTopic.isNotBlank() && alarmWatchThreshold.isNotBlank()) {
              val watch = SuplaWatch(
                name = alarmWatchName.trim(),
                topic = alarmWatchTopic.trim(),
                operator = alarmWatchOperator,
                threshold = alarmWatchThreshold.trim()
              )
              editingAlarmName?.let { oldName ->
                controller.updateWatch(context, oldName, watch)
              } ?: run {
                if (state.watches.any { it.name == watch.name }) controller.removeWatch(context, watch.name)
                controller.addWatch(context, watch)
              }
              editingAlarmName = null
              alarmWatchName = ""
              alarmWatchTopic = ""
              alarmWatchOperator = WatchOperator.GREATER
              alarmWatchThreshold = ""
              showAlarmForm = false
            }
          },
          modifier = Modifier.fillMaxWidth().padding(top = 10.dp)
        ) { Text(if (editingAlarmName == null) "ZAPISZ ALARM" else "ZAPISZ ZMIANY") }
        if (editingAlarmName != null) {
          OutlinedButton(
            colors = panelFormActionColors(), border = null,
            onClick = {
              editingAlarmName = null
              alarmWatchName = ""
              alarmWatchTopic = ""
              alarmWatchOperator = WatchOperator.GREATER
              alarmWatchThreshold = ""
              showAlarmForm = false
            },
            modifier = Modifier.fillMaxWidth().padding(top = 4.dp)
          ) { Text("Anuluj edycję") }
        }
      }
    }
  }

  HorizontalDivider(modifier = Modifier.padding(vertical = 14.dp))
  Text(
    text = "ZAPISANE ALARMY (${state.watches.size})",
    style = MaterialTheme.typography.titleMedium,
    fontWeight = FontWeight.Bold
  )

  if (state.watches.isEmpty()) {
    Text(text = "Brak zapisanych alarmów", style = MaterialTheme.typography.bodySmall, color = Color.Gray, modifier = Modifier.padding(top = 6.dp))
  } else {
    state.watches.forEachIndexed { index, watch ->
      var showDetails by rememberSaveable(watch.name) { mutableStateOf(false) }
      Card(
        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
      ) {
        Column(modifier = Modifier.fillMaxWidth().padding(12.dp)) {
          Text(
            text = "${index + 1}. ${watch.name}",
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.Bold
          )
          Text(
            text = "Warunek: ${watch.operator.symbol} ${watch.threshold}",
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.padding(top = 4.dp)
          )
          if (showDetails) {
            Text(
              text = "Temat MQTT: ${watch.topic}",
              style = MaterialTheme.typography.bodySmall,
              color = Color.Gray,
              modifier = Modifier.padding(top = 6.dp)
            )
          }
          Row(modifier = Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(colors = panelFormActionColors(), border = null, onClick = { showDetails = !showDetails }, modifier = Modifier.weight(1f)) {
              Text(if (showDetails) "Ukryj szczegóły" else "Szczegóły")
            }
            OutlinedButton(
              colors = panelFormActionColors(), border = null,
              onClick = {
                editingAlarmName = watch.name
                alarmWatchName = watch.name
                alarmWatchTopic = watch.topic
                alarmWatchOperator = watch.operator
                alarmWatchThreshold = watch.threshold
                showAlarmForm = true
              },
              modifier = Modifier.weight(1f)
            ) { Text("Edytuj") }
            Button(
              onClick = { controller.removeWatch(context, watch.name) },
              modifier = Modifier.weight(1f),
              colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFD32F2F))
            ) { Text("Usuń") }
          }
        }
      }
    }
  }
}

@Composable
private fun ActiveAlarmContent(
  controller: AlarmController,
  source: AlarmSource,
  emptyText: String,
  showOfflineHint: Boolean
) {
  val state by controller.state.collectAsState()

  fun formatAlarmDate(time: Long): String =
    java.text.SimpleDateFormat("dd.MM.yyyy HH:mm:ss", java.util.Locale.getDefault())
      .format(java.util.Date(time))

  if (showOfflineHint) {
    Text(
      text = "Skonfiguruj w połączonym urządzeniu adres IP tabletu i port 1884. Nazwę alarmu ustaw np. jako \"Alarm/Drzwi\". Wysyłaj \"ON\" gdy alarm jest aktywny i \"OFF\" gdy ustąpi.",
      style = MaterialTheme.typography.bodySmall,
      color = MaterialTheme.colorScheme.onSurface,
      modifier = Modifier.padding(top = 4.dp)
    )
  }

  val active = state.activeAlarms
    .filter { it.source == source }
    .sortedBy { it.since }

  if (active.isEmpty()) {
    Text(
      text = emptyText,
      style = MaterialTheme.typography.bodySmall,
      color = Color.Gray,
      modifier = Modifier.padding(top = 8.dp)
    )
  } else {
    Text(
      text = "Aktywne alarmy:",
      style = MaterialTheme.typography.bodySmall,
      color = MaterialTheme.colorScheme.onSurface,
      modifier = Modifier.padding(top = 8.dp)
    )

    active.forEach { alarm ->
      Card(
        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
        colors = CardDefaults.cardColors(
          containerColor = if (alarm.acknowledged) Color(0xFFFFF3E0) else Color(0xFFFFEBEE)
        )
      ) {
        Column(modifier = Modifier.fillMaxWidth().padding(12.dp)) {
          Text(
            text = if (alarm.acknowledged) "🟠 ${alarm.name}" else "🔴 ${alarm.name}",
            style = MaterialTheme.typography.bodyLarge,
            fontWeight = FontWeight.Bold,
            color = if (alarm.acknowledged) Color(0xFFE65100) else Color(0xFFD32F2F)
          )
          Text(
            text = if (alarm.acknowledged) {
              "Alarm od ${formatAlarmDate(alarm.since)} • potwierdzony"
            } else {
              "Alarm od ${formatAlarmDate(alarm.since)}"
            },
            style = MaterialTheme.typography.bodySmall,
            color = Color(0xFF552C27),
            modifier = Modifier.padding(top = 2.dp)
          )

          Row(
            modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
          ) {
            Button(
              colors = panelFormActionColors(),
              onClick = { controller.acknowledgeAlarm(alarm.name, alarm.source) },
              enabled = !alarm.acknowledged,
              modifier = Modifier.weight(1f)
            ) {
              Text(if (alarm.acknowledged) "Potwierdzono" else "Potwierdź")
            }

          }
        }
      }
    }

    Text(
      text = "Alarm znika automatycznie po ustąpieniu warunku.",
      style = MaterialTheme.typography.bodySmall,
      color = Color.Gray,
      modifier = Modifier.padding(top = 8.dp)
    )
  }
}

@Composable
private fun AlarmHistoryContent(controller: AlarmController) {
  val state by controller.state.collectAsState()
  var showClearHistoryConfirm by remember { mutableStateOf(false) }

  fun formatAlarmDate(time: Long): String =
    java.text.SimpleDateFormat("dd.MM.yyyy HH:mm:ss", java.util.Locale.getDefault())
      .format(java.util.Date(time))

  val retentionOptions = listOf(
    1 to "24 h",
    7 to "7 dni",
    30 to "30 dni",
    90 to "90 dni",
    180 to "180 dni",
    365 to "365 dni"
  )
  val selectedRetentionLabel = retentionOptions
    .firstOrNull { it.first == state.historyRetentionDays }
    ?.second ?: "${state.historyRetentionDays} dni"
  var showRetentionOptions by rememberSaveable { mutableStateOf(false) }

  Row(
    modifier = Modifier.fillMaxWidth(),
    verticalAlignment = Alignment.CenterVertically
  ) {
    Checkbox(
      checked = state.historyRetentionDays == 0,
      onCheckedChange = { checked ->
        if (checked) {
          controller.setHistoryRetentionDays(0)
          showRetentionOptions = false
        } else {
          controller.setHistoryRetentionDays(30)
        }
      }
    )
    Text(
      text = "Nie Przechowuj Historii",
      style = MaterialTheme.typography.bodyMedium,
      color = MaterialTheme.colorScheme.onSurface
    )
  }

  if (state.historyRetentionDays != 0) {
  Row(
    modifier = Modifier
      .fillMaxWidth()
      .clickable { showRetentionOptions = !showRetentionOptions },
    verticalAlignment = Alignment.CenterVertically
  ) {
    Icon(Icons.Filled.PlayArrow, contentDescription = if (showRetentionOptions) "Zwiń" else "Rozwiń", modifier = Modifier.size(32.dp).rotate(if (showRetentionOptions) 90f else 0f).clickable { showRetentionOptions = !showRetentionOptions })
    Text(
      text = "Przechowuj Historię Alarmów przez: $selectedRetentionLabel",
      style = MaterialTheme.typography.bodyMedium,
      color = MaterialTheme.colorScheme.onSurface
    )
  }

  if (showRetentionOptions) {
    retentionOptions.chunked(3).forEach { optionRow ->
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(4.dp)
      ) {
        optionRow.forEach { option ->
          val selected = state.historyRetentionDays == option.first
          Row(
            modifier = Modifier
              .weight(1f)
              .clickable {
                controller.setHistoryRetentionDays(option.first)
                showRetentionOptions = false
              },
            verticalAlignment = Alignment.CenterVertically
          ) {
            Checkbox(
              checked = selected,
              onCheckedChange = { checked ->
                if (checked) {
                  controller.setHistoryRetentionDays(option.first)
                  showRetentionOptions = false
                }
              }
            )
            Text(
              text = option.second,
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.onSurface,
              maxLines = 1
            )
          }
        }
      }
    }
  }

  } else {
    Text(
      text = "Historia zakończonych alarmów nie będzie zapisywana.",
      style = MaterialTheme.typography.bodySmall,
      color = Color.Gray,
      modifier = Modifier.padding(start = 12.dp, top = 4.dp, bottom = 4.dp)
    )
  }

  if (state.historyRetentionDays == 0) {
    Text(
      text = "Przechowywanie historii jest wyłączone.",
      style = MaterialTheme.typography.bodySmall,
      color = Color.Gray,
      modifier = Modifier.padding(top = 8.dp)
    )
  } else if (state.history.isEmpty()) {
    Text(
      text = "Brak zapisanych alarmów",
      style = MaterialTheme.typography.bodySmall,
      color = Color.Gray,
      modifier = Modifier.padding(top = 8.dp)
    )
  } else {
    Row(
      modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
      horizontalArrangement = Arrangement.End
    ) {
      OutlinedButton(
        onClick = { showClearHistoryConfirm = true },
        colors = ButtonDefaults.outlinedButtonColors(contentColor = Color(0xFFD32F2F)),
        border = BorderStroke(1.dp, Color(0xFFD32F2F))
      ) {
        Text("Usuń wszystko")
      }
    }

    state.history.sortedByDescending { it.startedAt }.forEachIndexed { index, entry ->
      val alarmName = entry.name.ifBlank { "Alarm" }
      val statusName = if (entry.endedAt == null) "TRWA" else "ZAKOŃCZONY"
      val sourceName = if (entry.source == AlarmSource.OFFLINE) "Lokalny" else "Cloud"

      Column(
        modifier = Modifier
          .fillMaxWidth()
          .padding(horizontal = 8.dp, vertical = 6.dp)
      ) {
        Row(
          modifier = Modifier.fillMaxWidth(),
          verticalAlignment = Alignment.CenterVertically
        ) {
          Text(
            text = "${index + 1}. [$sourceName] $alarmName — $statusName",
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Bold,
            color = if (entry.endedAt == null) Color(0xFFD32F2F) else MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f)
          )
          OutlinedButton(
            onClick = { controller.deleteHistoryEntry(entry.id) },
            enabled = entry.endedAt != null,
            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
            colors = ButtonDefaults.outlinedButtonColors(contentColor = Color(0xFFD32F2F)),
            border = BorderStroke(1.dp, Color(0xFFD32F2F))
          ) {
            Text("Usuń")
          }
        }

        Text(
          text = "Start: ${formatAlarmDate(entry.startedAt)}",
          style = MaterialTheme.typography.bodySmall,
          modifier = Modifier.padding(top = 2.dp)
        )
        entry.endedAt?.let { endedAt ->
          Text(
            text = "Koniec: ${formatAlarmDate(endedAt)}",
            style = MaterialTheme.typography.bodySmall
          )
        }
        HorizontalDivider(modifier = Modifier.padding(top = 6.dp))
      }
    }
  }

  if (showClearHistoryConfirm) {
    PanelFormAlertDialog(
      onDismissRequest = { showClearHistoryConfirm = false },
      title = { Text("Usunąć historię alarmów?") },
      text = { Text("Aktywne alarmy pozostaną aktywne. Usunięte zostaną tylko wpisy historii.") },
      confirmButton = {
        Button(
          onClick = {
            controller.clearHistory()
            showClearHistoryConfirm = false
          },
          colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFD32F2F))
        ) {
          Text("Usuń wszystko")
        }
      },
      dismissButton = {
        OutlinedButton(colors = panelFormActionColors(), border = null, onClick = { showClearHistoryConfirm = false }) {
          Text("Anuluj")
        }
      }
    )
  }
}
