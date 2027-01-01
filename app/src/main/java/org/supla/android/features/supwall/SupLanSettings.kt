package org.supla.android.features.supwall

// SPDX-License-Identifier: GPL-2.0-or-later

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import org.supla.android.BuildConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlin.math.roundToInt
import kotlinx.coroutines.launch

@Composable
internal fun SupLanSettings() {
  val context = LocalContext.current
  LaunchedEffect(context) { SupLanDiscovery.initialize(context) }
  val state by SupLanDiscovery.state.collectAsState()
  val scope = rememberCoroutineScope()
  var checking by remember { mutableStateOf(false) }
  var serverCheck by remember { mutableStateOf<String?>(null) }
  val registration = remember(context, state.enabled) {
    if (state.enabled) SupLanExistingRegistration.inspect(context) else null
  }
  Card(
    modifier = Modifier.fillMaxWidth(),
    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    elevation = CardDefaults.cardElevation(defaultElevation = 4.dp)
  ) {
    Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
      Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween) {
        Text("SupLAN", style = MaterialTheme.typography.titleLarge,
          fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
        Switch(checked = state.enabled, onCheckedChange = { SupLanDiscovery.setEnabled(context, it) },
          modifier = Modifier.semantics { contentDescription = "SupLAN" })
      }
      if (state.enabled) {
        val status = when (state.phase) {
          SupLanDiscoveryPhase.OFF -> "Wyłączony"
          SupLanDiscoveryPhase.STARTING -> "Uruchamianie nasłuchu…"
          SupLanDiscoveryPhase.WAITING_FOR_NETWORK -> "Oczekiwanie na Wi-Fi lub Ethernet"
          SupLanDiscoveryPhase.LISTENING -> "Nasłuch lokalny • 239.255.201.6:2016"
          SupLanDiscoveryPhase.ERROR -> "Błąd nasłuchu • ponawianie"
        }
        Text(status, style = MaterialTheme.typography.bodyMedium)
        Text("Ramki LOCATE (v1): ${state.locateFrames}", style = MaterialTheme.typography.bodyMedium)
        state.lastSource?.let { Text("Ostatni nadawca: $it", style = MaterialTheme.typography.bodySmall) }
        state.error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
        registration?.let { status ->
          val message = when (status.check) {
            SupLanRegistrationCheck.MISSING_IDENTITY -> "Migracja: brak danych istniejącego tabletu"
            SupLanRegistrationCheck.INVALID_IDENTITY -> "Migracja: nieprawidłowa tożsamość"
            SupLanRegistrationCheck.MISSING_CONFIRMED_SLOTS -> "Migracja: brak potwierdzonej mapy kanałów"
            SupLanRegistrationCheck.MISSING_ZIGBEE_LEDGER -> "Migracja: brak rejestru kanałów Zigbee"
            SupLanRegistrationCheck.INVALID_SLOTS -> "Migracja: nieprawidłowe dane kanałów"
            SupLanRegistrationCheck.SLOT_MISMATCH -> "Migracja: niezgodna numeracja kanałów"
            SupLanRegistrationCheck.MATCHED -> "Migracja: zgodna numeracja (${status.channelCount} kanałów)"
          }
          Text(message, style = MaterialTheme.typography.bodySmall)
        }
        OutlinedButton(enabled = !checking, onClick = {
          checking = true
          scope.launch {
            try {
              val version = SupLanServerCheck.activeProfile(context)
              serverCheck = if (version == null) "Brak aktywnego profilu SUPLA"
              else "Protokół serwera: ${version.maximum} • " +
                if (version.supportsSupLan) "obsługuje 30" else "brak obsługi 30"
            } catch (e: CancellationException) {
              throw e
            } catch (e: Exception) {
              serverCheck = SupLanConnectionDiagnostics.describe(e, SupLanConnectionStage.TCP)
            } finally { checking = false }
          }
        }) { Text(if (checking) "Sprawdzanie…" else "Sprawdź serwer SUPLA") }
        serverCheck?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        if (BuildConfig.BUILD_TYPE == "internaltest") SupLanAccountPreparationContent()
        Text("Diagnostyka SupLAN: lokalny READ i CONTROL po zatwierdzeniu dostępu.",
          color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
      }
    }
  }
}


/** Manual receiver registration for the test account only. */
@Composable
private fun SupLanAccountPreparationContent() {
  val context = LocalContext.current
  val receiver by SupLanReceiverController.state.collectAsState()
  var preparation by remember(context) { mutableStateOf<SupLanAccountPreparation?>(null) }
  var notice by remember(context) { mutableStateOf<String?>(null) }
  var confirming by remember { mutableStateOf(false) }

  LaunchedEffect(context, receiver.phase) {
    try { preparation = SupLanAccountIdentityStore.inspectActive(context) }
    catch (e: CancellationException) { throw e }
    catch (_: Exception) { notice = "Nie udało się odczytać aktywnego konta" }
  }

  val account = preparation
  val target = account?.target
  if (account != null && target != null) {
    Text("Konto: ${account.name} • ${target.host}", style = MaterialTheme.typography.bodyMedium)
    Text(when (account.status) {
      SupLanAccountIdentityStatus.READY -> "Tożsamość odbiornika zapisana"
      SupLanAccountIdentityStatus.MISSING -> "Brak kluczy odbiornika dla tego konta"
      SupLanAccountIdentityStatus.LEGACY_IDENTITY -> "Wykryto starszą tożsamość. Wymaga sprawdzenia; nie tworzymy nowej."
      SupLanAccountIdentityStatus.STORAGE_ERROR -> "Nie można odczytać tożsamości. Nie tworzymy nowych kluczy."
      SupLanAccountIdentityStatus.PROFILE_CHANGED -> "Zmieniono aktywne konto"
      SupLanAccountIdentityStatus.NO_EMAIL_ACCOUNT -> "Brak konta z logowaniem e-mail"
    }, style = MaterialTheme.typography.bodySmall)
    val canConnect = account.status == SupLanAccountIdentityStatus.MISSING ||
      account.status == SupLanAccountIdentityStatus.READY
    if (receiver.running) {
      OutlinedButton(onClick = { SupLanReceiverController.stop() }) { Text("Rozłącz odbiornik testowy") }
    } else if (canConnect) {
      OutlinedButton(onClick = { confirming = true }) { Text("Połącz odbiornik testowy") }
    }

    if (confirming) {
      AlertDialog(
        onDismissRequest = { confirming = false },
        title = { Text("Połączyć odbiornik SupLAN?") },
        text = {
          Text("${account.name}\n${target.email}\n${target.host}:${target.port}\n\n" +
            "Upewnij się, że wybrane jest konto testowe. Przy pierwszym połączeniu " +
            "zarejestrujemy jeden tablet bez własnych kanałów. Kolejne połączenia użyją tej samej tożsamości. " +
            "Nie zmieniamy istniejących sterowników ani ich kanałów.")
        },
        confirmButton = {
          TextButton(onClick = {
            confirming = false
            notice = null
            SupLanReceiverController.connect(context, target, userApproved = true)
          }) { Text("Połącz") }
        },
        dismissButton = { TextButton(onClick = { confirming = false }) { Text("Anuluj") } }
      )
    }
  } else if (account != null) {
    Text("Wybierz aktywne konto SUPLA z logowaniem e-mail.", style = MaterialTheme.typography.bodySmall)
  }

  if (receiver.phase != SupLanReceiverPhase.IDLE) {
    Text(when (receiver.phase) {
      SupLanReceiverPhase.IDLE -> "Rozłączony"
      SupLanReceiverPhase.CONNECTING -> "Łączenie z serwerem…"
      SupLanReceiverPhase.REGISTERING -> "Rejestracja odbiornika (0 kanałów)…"
      SupLanReceiverPhase.SYNCING -> "Synchronizacja z serwerem…"
      SupLanReceiverPhase.ONLINE -> "Odbiornik online • 0 własnych kanałów"
      SupLanReceiverPhase.ERROR -> receiver.error ?: "Błąd połączenia"
    }, style = MaterialTheme.typography.bodyMedium,
      color = if (receiver.phase == SupLanReceiverPhase.ERROR) MaterialTheme.colorScheme.error
      else MaterialTheme.colorScheme.onSurface)
    receiver.deviceId?.let {
      Text("ID urządzenia: $it", style = MaterialTheme.typography.bodySmall)
    }
  }
  if (target != null && account?.status == SupLanAccountIdentityStatus.READY) {
    SupLanReadAccessContent(target, receiver)
  }
  notice?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
}


@Composable
private fun SupLanReadAccessContent(target: SupLanAccountTarget, receiver: SupLanReceiverState) {
  val channels = rememberSupWallChannels(active = true).filter { it.entity.profileId == target.profileId }
  var selectedId by remember(target.accountKey, target.profileId) { mutableStateOf<Int?>(null) }
  var expanded by remember { mutableStateOf(false) }
  val selected = channels.firstOrNull { it.entity.remoteId == selectedId } ?: channels.singleOrNull()
  val context = LocalContext.current
  val scope = rememberCoroutineScope()
  var reading by remember(target.accountKey, target.profileId) { mutableStateOf(false) }
  var operationJob by remember(target.accountKey, target.profileId) { mutableStateOf<Job?>(null) }
  var operationId by remember(target.accountKey, target.profileId) { mutableStateOf(0) }
  val id = selected?.entity?.remoteId
  val sourceId = selected?.entity?.channelEntity?.deviceId
  val shading = selected?.entity?.function?.value?.let { SupLanLocalReader.supportsShading(it) } == true
  var localResult by remember(target.accountKey, target.profileId, id) { mutableStateOf<String?>(null) }
  var permissions by remember(target.accountKey, target.profileId, id, sourceId) { mutableStateOf(0) }
  var position by remember(target.accountKey, target.profileId, id) { mutableStateOf(50f) }
  val serverOnline = target.matchesActive(receiver.target) && receiver.phase == SupLanReceiverPhase.ONLINE

  LaunchedEffect(target.accountKey, target.profileId, id, sourceId, receiver.phase,
    receiver.controlChannels, receiver.provisionedChannels, receiver.accessMessage) {
    permissions = if (id != null && sourceId != null && sourceId > 0) {
      SupLanLocalReader.permissions(context.applicationContext, target, sourceId, id)
    } else 0
  }

  fun startLocal(action: SupLanLocalWire.ShadingAction? = null, closing: Int = -1) {
    val channel = selected ?: return
    val source = channel.entity.channelEntity.deviceId ?: return
    if (reading && action != SupLanLocalWire.ShadingAction.STOP) return
    if (action != null && (!shading || !SupLanAccessWire.permits(permissions, SupLanAccessWire.CONTROL))) return
    // Explicit STOP cancels any in-flight diagnostic/command first. Its own
    // session waits for the previous socket to close, so no old retry follows STOP.
    if (action == SupLanLocalWire.ShadingAction.STOP) operationJob?.cancel()
    operationId++
    val token = operationId
    reading = true
    localResult = null
    operationJob = scope.launch {
      try {
        val result = if (action == null)
          SupLanLocalReader.read(context.applicationContext, target, source, channel.entity.remoteId,
            channel.entity.function.value, channel.entity.channelEntity.type)
        else SupLanLocalReader.control(context.applicationContext, target, source, channel.entity.remoteId,
          channel.entity.function.value, channel.entity.channelEntity.type, action, closing)
        if (token == operationId) localResult = result
      } finally { if (token == operationId) reading = false }
    }
  }

  Text("Kanał do testu SupLAN", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Bold)
  if (channels.isEmpty()) {
    Text("Brak kanałów aktywnego konta. Poczekaj na synchronizację SUPLA.", style = MaterialTheme.typography.bodySmall)
    return
  }
  Column {
    OutlinedButton(enabled = !receiver.accessWaiting && !reading, onClick = { expanded = true }) {
      Text(selected?.let { "${it.name} • ID ${it.entity.remoteId}" } ?: "Wybierz kanał")
    }
    DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
      channels.forEach { channel ->
        DropdownMenuItem(
          text = { Text("${channel.name} • ${channel.location} (ID ${channel.entity.remoteId})") },
          onClick = { selectedId = channel.entity.remoteId; expanded = false }
        )
      }
    }
  }
  val mayRequest = serverOnline && id != null && !receiver.accessWaiting && !reading
  OutlinedButton(enabled = mayRequest, onClick = {
    id?.let { SupLanReceiverController.requestRead(target, it, allowApproval = true) }
  }) { Text("Poproś o dostęp READ") }
  OutlinedButton(enabled = mayRequest, onClick = {
    id?.let { SupLanReceiverController.requestRead(target, it, allowApproval = false) }
  }) { Text("Sprawdź READ po zatwierdzeniu") }

  if (shading) {
    OutlinedButton(enabled = mayRequest, onClick = {
      id?.let { SupLanReceiverController.requestAccess(target, it, SupLanAccessWire.CONTROL, allowApproval = true) }
    }) { Text("Poproś o dostęp CONTROL") }
    OutlinedButton(enabled = mayRequest, onClick = {
      id?.let { SupLanReceiverController.requestAccess(target, it, SupLanAccessWire.CONTROL, allowApproval = false) }
    }) { Text("Sprawdź CONTROL po zatwierdzeniu") }
  }
  if (serverOnline && id != null && receiver.accessChannelId == id) {
    receiver.accessMessage?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
  }

  val canRead = SupLanAccessWire.permits(permissions, SupLanAccessWire.READ)
  val canControl = SupLanAccessWire.permits(permissions, SupLanAccessWire.CONTROL)
  if (canRead) Text(if (canControl) "Klucz i uprawnienia CONTROL + READ zapisane" else
    "Klucz i uprawnienia READ zapisane", color = MaterialTheme.colorScheme.primary,
    style = MaterialTheme.typography.bodyMedium)
  OutlinedButton(enabled = id != null && sourceId != null && sourceId > 0 && !reading, onClick = {
    startLocal()
  }) { Text(if (reading) "Operacja lokalna…" else "Odczytaj lokalnie (READ)") }

  if (shading) {
    Text("Sterowanie lokalne", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Bold)
    if (!canControl) Text("Najpierw zatwierdź dostęp CONTROL w Cloud.", style = MaterialTheme.typography.bodySmall)
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
      OutlinedButton(modifier = Modifier.weight(1f), enabled = canControl && !reading, onClick = {
        startLocal(SupLanLocalWire.ShadingAction.OPEN)
      }) { Text("Otwórz") }
      OutlinedButton(modifier = Modifier.weight(1f), enabled = canControl, onClick = {
        startLocal(SupLanLocalWire.ShadingAction.STOP)
      }) { Text("STOP") }
      OutlinedButton(modifier = Modifier.weight(1f), enabled = canControl && !reading, onClick = {
        startLocal(SupLanLocalWire.ShadingAction.CLOSE)
      }) { Text("Zamknij") }
    }
    Text("Pozycja zadana: ${position.roundToInt()}% zamknięcia", style = MaterialTheme.typography.bodyMedium)
    Slider(value = position, onValueChange = { position = it }, valueRange = 0f..100f,
      steps = 99, enabled = canControl && !reading, modifier = Modifier.fillMaxWidth())
    OutlinedButton(enabled = canControl && !reading, onClick = {
      startLocal(SupLanLocalWire.ShadingAction.POSITION, position.roundToInt())
    }) { Text("Ustaw pozycję") }
  }
  localResult?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
  if (!serverOnline) Text("Operacje korzystają z zapisanych uprawnień, bez Cloud.",
    style = MaterialTheme.typography.bodySmall)
}
