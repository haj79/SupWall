package org.supla.android.features.supwall
// GPL-2.0-or-later. Original OTA form extracted from SUPLA(t)/LocalPanelScreen.kt.
import android.content.Context
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.supla.android.features.localpanel.*

private object OtaCopyExport {
  private const val folder = "Download/OTA/"
  private fun collection() = android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI
  private fun nameColumn() = android.provider.MediaStore.MediaColumns.DISPLAY_NAME

  fun name(model: String?, candidate: ZigbeeOtaCatalog.Candidate): String {
    fun clean(value: String) = value.trim().lowercase(java.util.Locale.ROOT)
      .replace(Regex("[^a-z0-9._-]+"), "-").trim('-', '.')
    val device = clean(model.orEmpty()).ifBlank { "firmware" }
    val version = clean(candidate.readableVersion).ifBlank { candidate.fileVersion.toString() }
    return "${device}_v${version}.ota"
  }

  private fun existing(context: Context, name: String): Uri? {
    val resolver = context.contentResolver
    return resolver.query(collection(), arrayOf(android.provider.MediaStore.MediaColumns._ID),
      "${nameColumn()} = ? AND ${android.provider.MediaStore.MediaColumns.RELATIVE_PATH} = ?",
      arrayOf(name, folder), null)?.use {
      if (it.moveToFirst()) android.content.ContentUris.withAppendedId(collection(), it.getLong(0)) else null
    }
  }

  // Return true for a collision, without touching either file.
  fun save(context: Context, candidate: ZigbeeOtaCatalog.Candidate, name: String, replace: Boolean): Boolean {
    check(android.os.Build.VERSION.SDK_INT >= 29) { "Eksport wymaga Androida 10 lub nowszego." }
    require(candidate.source in setOf("Koenkk", "pvvx", "local"))
    require(candidate.eui64.matches(Regex("[0-9A-Fa-f]{16}")))
    val source = java.io.File(java.io.File(context.filesDir, "zigbee_ota"),
      "${candidate.eui64.uppercase(java.util.Locale.ROOT)}_${candidate.source}_${candidate.fileVersion}.ota")
    check(source.isFile && source.length() == candidate.fileSize) { "Brak zweryfikowanego pliku OTA." }
    val resolver = context.contentResolver
    val previous = existing(context, name)
    val publicFile = java.io.File(android.os.Environment.getExternalStoragePublicDirectory(
      android.os.Environment.DIRECTORY_DOWNLOADS), "OTA/$name")
    if (!replace && (previous != null || publicFile.exists())) return true
    if (replace && previous == null && publicFile.exists())
      error("Brak dostępu do istniejącej kopii. Usuń ją w menedżerze plików i spróbuj ponownie.")
    // Stage a complete new copy before removing an older one.
    val values = android.content.ContentValues().apply {
      put(nameColumn(), if (previous == null) name else "ota-export-${java.util.UUID.randomUUID()}.ota")
      put(android.provider.MediaStore.MediaColumns.MIME_TYPE, "application/octet-stream")
      put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH, folder)
      put(android.provider.MediaStore.MediaColumns.IS_PENDING, 1)
    }
    val uri = resolver.insert(collection(), values) ?: error("Nie można utworzyć kopii OTA.")
    try {
      source.inputStream().use { input ->
        (resolver.openOutputStream(uri, "w") ?: error("Nie można zapisać kopii OTA.")).use { output ->
          check(input.copyTo(output) == candidate.fileSize) { "Niepełna kopia OTA." }
        }
      }
      if (previous != null) {
        check(replace && resolver.delete(previous, null, null) == 1) { "Nie można zastąpić istniejącej kopii." }
      }
      val publish = android.content.ContentValues().apply {
        put(nameColumn(), name)
        put(android.provider.MediaStore.MediaColumns.IS_PENDING, 0)
      }
      check(resolver.update(uri, publish, null, null) == 1) { "Nie można udostępnić kopii." }
      val actual = resolver.query(uri, arrayOf(nameColumn()), null, null, null)?.use {
        if (it.moveToFirst()) it.getString(0) else null
      }
      check(actual == name) { "Nazwa jest już zajęta. Sprawdź folder Download/OTA." }
      return false
    } catch (e: Exception) {
      runCatching { resolver.delete(uri, null, null) }
      throw e
    }
  }
}

@Composable
internal fun ZigbeeOtaForm(details: ZigbeeDevice, zigbeeDefaultName: String, controller: ZigbeeController, onBack: () -> Unit) {
  val state by controller.state.collectAsState()
  val catalogContext = LocalContext.current
  var localPickerOpen by rememberSaveable(details.eui64) { mutableStateOf(false) }
  var selectedUri by rememberSaveable(details.eui64) { mutableStateOf<String?>(null) }
  var showBle by remember(details.eui64) { mutableStateOf(false) }
  var activeBle by remember(details.eui64) { mutableStateOf<BlePrepared?>(null) }
  var showSonoffSource by remember(details.eui64) { mutableStateOf(false) }
  val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
    localPickerOpen = false
    if (uri != null) selectedUri = uri.toString()
  }
  fun pickOtaFile(): Boolean = runCatching { localPickerOpen = true; picker.launch(arrayOf("*/*")); true }.getOrElse { localPickerOpen = false; false }
  val otaScope = rememberCoroutineScope()
  var otaSource by rememberSaveable(details.eui64) { mutableStateOf(if (localPickerOpen) "Plik lokalny" else "Koenkk") }
  var otaChecking by remember(details.eui64) { mutableStateOf(false) }
  var otaDownloading by remember(details.eui64) { mutableStateOf(false) }
  var otaResult by remember(details.eui64) {
    mutableStateOf("Nie sprawdzono dostępnych aktualizacji")
  }
  var otaCandidate by remember(details.eui64) {
    mutableStateOf<ZigbeeOtaCatalog.Candidate?>(null)
  }
  var otaCandidates by remember(details.eui64) {
    mutableStateOf(emptyList<ZigbeeOtaCatalog.Candidate>())
  }
  var otaDownloaded by remember(details.eui64) { mutableStateOf(false) }
  var sonoffArchive by remember(details.eui64) { mutableStateOf<SonoffOtaSource.Archive?>(null) }
  var otaConfirm by remember(details.eui64) { mutableStateOf(false) }
  var otaExporting by remember(details.eui64) { mutableStateOf(false) }
  var otaExportMessage by remember(details.eui64) { mutableStateOf("") }
  var otaExportConfirm by remember(details.eui64) {
    mutableStateOf<Pair<ZigbeeOtaCatalog.Candidate, String>?>(null)
  }
  fun exportOtaCopy(candidate: ZigbeeOtaCatalog.Candidate, name: String, replace: Boolean) {
    otaExporting = true
    otaExportMessage = ""
    otaScope.launch {
      try {
        val collision = withContext(Dispatchers.IO) {
          OtaCopyExport.save(catalogContext, candidate, name, replace)
        }
        if (collision) otaExportConfirm = candidate to name
        else otaExportMessage = "Zapisano kopię: Download/OTA/$name"
      } catch (e: Exception) {
        otaExportMessage = "Nie udało się zapisać kopii OTA: ${e.message ?: "błąd zapisu"}"
      } finally {
        otaExporting = false
      }
    }
  }
  var otaRemoveConfirm by remember(details.eui64) { mutableStateOf(false) }
  var otaCancelConfirm by remember(details.eui64) { mutableStateOf(false) }
  var otaTransferring by remember(details.eui64) { mutableStateOf(false) }
  LaunchedEffect(details.firmwareFileVersion, details.otaQueryFileVersion,
    details.otaPendingVersion) {
    val target = otaCandidate?.fileVersion
    if (target != null && details.otaPendingVersion == null &&
        (details.firmwareFileVersion == target ||
          details.otaQueryFileVersion == target)) {
      otaDownloaded = false
    }
  }
  var bleImage by remember(details.eui64) { mutableStateOf<BlePrepared?>(null) }
  var useBle by remember(details.eui64) { mutableStateOf(false) }
  fun verifySonoffArchive(archive: SonoffOtaSource.Archive) {
    otaCandidate = null
    otaCandidates = emptyList()
    otaDownloaded = false
    bleImage = null
    useBle = false
    otaChecking = true
    otaResult = "Odczyt aktualnych danych OTA urządzenia…"
    PanelIdleClock.touch()
    otaScope.launch {
      try {
        if (!controller.requestFreshOtaIdentity(details.eui64)) {
          otaResult = "Nie można teraz odczytać danych OTA. Sprawdź połączenie lub obudź urządzenie i spróbuj ponownie (limit 1 zapytania OTA na minutę)."
          return@launch
        }
        controller.checkDeviceFirmware(details.eui64)
        val response = withTimeoutOrNull(30_000L) {
          controller.state.first { snapshot ->
            val target = snapshot.devices.firstOrNull { it.eui64.equals(details.eui64, true) }
            !snapshot.gatewayConnected || !snapshot.networkUp || target == null ||
              target.otaPendingVersion != null ||
              (target.otaQueryFileVersion != null && target.otaManufacturerCode != null && target.otaImageType != null)
          }
        }
        val current = response?.devices?.firstOrNull { it.eui64.equals(details.eui64, true) }
        if (response == null || !response.gatewayConnected || !response.networkUp ||
            current == null || current.otaPendingVersion != null ||
            current.otaQueryFileVersion == null || current.otaManufacturerCode == null || current.otaImageType == null) {
          otaResult = "Brak aktualnego potwierdzenia OTA. Plik zapisany; obudź urządzenie i spróbuj ponownie po minucie."
          return@launch
        }
        otaResult = "Sprawdzanie sumy SHA-256, obrazu i wersji firmware…"
        val imported = withContext(Dispatchers.IO) {
          ZigbeeOtaCatalog.importLocal(catalogContext, archive.uri, current, archive.sha256)
        }
        otaResult = imported.message
        val candidate = imported.candidate ?: return@launch
        val prepared = withContext(Dispatchers.IO) {
          ZigbeeOtaCatalog.prepareBle(catalogContext, current, candidate)
        }
        val latestState = controller.state.value
        val latest = latestState.devices.firstOrNull { it.eui64.equals(candidate.eui64, true) }
        if (!latestState.gatewayConnected || !latestState.networkUp || latest == null ||
            latest.otaPendingVersion != null || !ZigbeeOtaCatalog.canInstall(latest, candidate)) {
          otaResult = "Dane urządzenia zmieniły się. Sprawdź zgodność ponownie."
          return@launch
        }
        otaCandidates = listOf(candidate)
        otaCandidate = candidate
        otaDownloaded = true
        bleImage = prepared
        if (prepared != null) {
          otaResult = "Plik zgodny z urządzeniem. Wybierz metodę aktualizacji."
        } else {
          otaResult = "Plik zgodny z urządzeniem. Potwierdź aktualizację Zigbee."
          otaConfirm = true
        }
      } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
      } catch (_: Exception) {
        otaResult = "Nie udało się sprawdzić zgodności firmware. Pobrany plik pozostaje zapisany."
      } finally {
        otaChecking = false
        PanelIdleClock.touch()
      }
    }
  }
  // Handle the document picker result in the device-specific form.
  LaunchedEffect(selectedUri, details.eui64) {
    val uri = selectedUri?.let(Uri::parse) ?: return@LaunchedEffect
    otaSource = "Plik lokalny"
    PanelIdleClock.touch()
    if (uri != null) {
      val current = controller.state.value.devices.firstOrNull { it.eui64.equals(details.eui64, true) }
      if (current != null && current.otaPendingVersion == null && !otaChecking && !otaDownloading && !otaTransferring) {
        bleImage = null
        useBle = false
        otaCandidate = null
        otaCandidates = emptyList()
        otaDownloaded = false
        otaDownloading = true
        try {
          val imported = withContext(Dispatchers.IO) {
            ZigbeeOtaCatalog.importLocal(catalogContext, uri, current)
          }
          otaResult = imported.message
          imported.candidate?.let { candidate ->
            val latest = controller.state.value.devices.firstOrNull { it.eui64.equals(candidate.eui64, true) }
            if (latest != null && ZigbeeOtaCatalog.canStart(latest, candidate)) {
              otaCandidates = otaCandidates.filterNot { it.source == "local" } + candidate
              otaCandidate = candidate
              otaDownloaded = true
            } else {
              otaResult = "Dane urządzenia zmieniły się. Wybierz plik ponownie."
            }
          }
        } finally {
          otaDownloading = false
          PanelIdleClock.touch()
        }
      } else {
        otaResult = "Nie można teraz wczytać pliku. Wybierz go ponownie po zakończeniu bieżącej operacji."
      }
    }
    selectedUri = null
  }
  var lastAutoOtaIdentity by remember(details.eui64) { mutableStateOf<String?>(null) }
  var lastVerifiedOta by remember(details.eui64) { mutableStateOf<String?>(null) }
  // Invalidate pre-upgrade search results only after confirmed installation.
  LaunchedEffect(details.eui64, details.otaPendingVersion, details.otaCleanupStatus,
    details.firmwareFileVersion, details.otaQueryFileVersion, details.otaSuccessVersion) {
    val verified = details.otaCleanupStatus
    if (details.otaPendingVersion == null && (verified?.startsWith("OTA potwierdzone") == true || details.otaSuccessVersion != null)) {
      val key = "${details.firmwareFileVersion}:${details.otaQueryFileVersion}:$verified"
      if (lastVerifiedOta != key) {
        lastVerifiedOta = key
        otaCandidates = emptyList()
        otaCandidate = null
        otaDownloaded = false
        sonoffArchive = null
        lastAutoOtaIdentity = null
        otaResult = "Ponowne sprawdzanie aktualizacji po OTA…"
      }
    }
  }
  // Automatically check when the device has returned its real OTA identity.
  // This does not download an image or start an OTA transfer.
  LaunchedEffect(details.eui64, details.otaQueryFileVersion,
    details.otaManufacturerCode, details.otaImageType, otaChecking, details.firmwareFileVersion,
    details.otaPendingVersion, lastVerifiedOta, otaDownloaded, otaDownloading, otaTransferring, localPickerOpen, otaSource, showSonoffSource) {
    val identity = "${details.otaManufacturerCode}:${details.otaImageType}:${details.otaQueryFileVersion}:${details.firmwareFileVersion}"
    if (details.otaQueryFileVersion != null &&
        details.otaManufacturerCode != null && details.otaImageType != null &&
        otaSource == "Koenkk" && !showSonoffSource && identity != lastAutoOtaIdentity && !otaDownloaded && !localPickerOpen && otaCandidate?.source != "local" && !otaChecking && !otaDownloading && !otaTransferring && details.otaPendingVersion == null) {
      lastAutoOtaIdentity = identity
      otaChecking = true
      otaResult = "Sprawdzanie aktualizacji…"
      otaScope.launch {
      try {
        val lookup = withContext(Dispatchers.IO) {
          ZigbeeOtaCatalog.find(details)
        }
        val latest = controller.state.value.devices.firstOrNull { it.eui64.equals(details.eui64, true) }
        val latestIdentity = latest?.let { "${it.otaManufacturerCode}:${it.otaImageType}:${it.otaQueryFileVersion}:${it.firmwareFileVersion}" }
        if (latest == null || latestIdentity != identity || latest.otaPendingVersion != null) {
          lastAutoOtaIdentity = null
          return@launch
        }
        val selectedUrl = otaCandidate?.url
        val merged = lookup.candidates.filter { ZigbeeOtaCatalog.canStart(latest, it) }
        otaResult = if (merged.isEmpty() && !lookup.message.startsWith("Nie udało"))
          "Nie znaleziono dostępnych aktualizacji" else lookup.message
        otaCandidates = merged
        otaCandidate = merged.firstOrNull { it.url == selectedUrl } ?: merged.firstOrNull()

      } finally {
        otaChecking = false
      }
      }
    }
  }
  ZigbeeSettingsFullPage(
    title = when {
      showBle -> "Aktualizacja Bluetooth OTA"
      otaTransferring || details.otaPendingVersion != null || details.otaSuccessVersion != null -> "Aktualizacja Zigbee OTA"
      else -> "Aktualizacja OTA"
    },
    deviceName = zigbeeDefaultName,
    canGoBack = !localPickerOpen && !showBle && !showSonoffSource &&
      !otaChecking && !otaDownloading && !otaTransferring && !otaExporting,
    // Automatic idle dismissal must not navigate away from an active transfer
    // or an unacknowledged verified completion. Manual Back remains available.
    autoDismiss = details.otaPendingVersion == null && details.otaSuccessVersion == null &&
      !localPickerOpen && !showBle && !showSonoffSource && !otaChecking &&
      !otaDownloading && !otaTransferring && !otaExporting,
    onBack = onBack
  ) {
    Text(
      "Aktualna wersja: " + (details.firmwareBuildId
        ?: details.firmwareFileVersion?.let { "0x" + it.toString(16).uppercase().padStart(8, '0') }
        ?: "Do odczytania"),
      style = MaterialTheme.typography.bodyLarge
    )
    OutlinedButton(
      colors = panelFormActionColors(), border = null,
      enabled = !otaChecking && !otaDownloading && !otaTransferring && details.otaPendingVersion == null &&
        state.gatewayConnected && state.networkUp && details.reachable != false,
      onClick = { controller.checkDeviceFirmware(details.eui64) }
    ) { Text("Odczytaj wersję") }
    if (details.firmwareCheckStatus.startsWith("Oczekiwanie") ||
        details.firmwareCheckStatus.startsWith("Brak odpowiedzi")) {
      Text(details.firmwareCheckStatus, style = MaterialTheme.typography.bodySmall)
    }
    HorizontalDivider()
    val sonoffNeedsVerification = otaSource == "Liberator – SONOFF" && sonoffArchive != null &&
      (!otaDownloaded || otaCandidate?.let { ZigbeeOtaCatalog.canInstall(details, it) } != true)
    Text("Źródło firmware", fontWeight = FontWeight.Bold)
    val sourceChoices = if (details.otaManufacturerCode == 0x1286 || details.manufacturerName?.contains("SONOFF", true) == true || details.manufacturerName?.contains("eWeLink", true) == true)
      listOf("Koenkk", "Liberator – SONOFF", "Plik lokalny") else listOf("Koenkk", "Plik lokalny")
    sourceChoices.forEach { source ->
      Row(verticalAlignment = Alignment.CenterVertically) {
        RadioButton(selected = otaSource == source, enabled = !otaChecking && !otaDownloading && !otaTransferring && !localPickerOpen && !showSonoffSource && details.otaPendingVersion == null, onClick = {
          if (otaSource != source) {
            otaSource = source; otaCandidates = emptyList(); otaCandidate = null; otaDownloaded = false
            bleImage = null; useBle = false; lastAutoOtaIdentity = null
            otaResult = "Wybierz lub sprawdź firmware."
          }
        })
        Text(when (source) {
          "Koenkk" -> "Koenkk (Zigbee2MQTT)"
          "Liberator – SONOFF" -> "eWeLink (SONOFF)"
          else -> source
        })
      }
    }
    if (otaSource == "Liberator – SONOFF") {
      Button(colors = panelFormActionColors(), enabled = !otaChecking && !otaDownloading && !otaTransferring && details.otaPendingVersion == null,
        onClick = { showSonoffSource = true; PanelIdleClock.touch() }) { Text("Pobierz firmware") }
      if (showSonoffSource) SonoffOtaSourceForm(onDownloaded = { archive ->
        sonoffArchive = archive
        otaCandidate = null; otaCandidates = emptyList(); otaDownloaded = false
        bleImage = null; useBle = false
        otaResult = "Zapisano firmware. Naciśnij Sprawdź zgodność, aby zweryfikować plik."
        PanelIdleClock.touch()
      }, onClose = { showSonoffSource = false; PanelIdleClock.touch() })
      sonoffArchive?.let { archive ->
        Text("Pobrany plik: ${archive.path}", style = MaterialTheme.typography.bodySmall)
        if (sonoffNeedsVerification) Button(
          colors = panelFormActionColors(),
          enabled = !showSonoffSource && !otaChecking && !otaDownloading && !otaTransferring &&
            details.otaPendingVersion == null && state.gatewayConnected && state.networkUp && details.reachable != false,
          onClick = { verifySonoffArchive(archive) }
        ) { Text(if (otaChecking) "Sprawdzanie zgodności…" else "Sprawdź zgodność") }
      }
    }
    if (otaSource == "Koenkk") Button(
      colors = panelFormActionColors(),
      enabled = !otaChecking && !otaDownloading && !otaTransferring && details.otaPendingVersion == null,
      onClick = {
        if (!otaChecking) {
          otaChecking = true
          otaCandidate = null
          otaCandidates = emptyList()
          otaDownloaded = false
          otaResult = "Sprawdzanie aktualizacji…"
          controller.checkDeviceFirmware(details.eui64)
          if (details.otaQueryFileVersion == null) controller.testOtaImageNotify(details.eui64)
          otaScope.launch {
            try {
              val lookup = withContext(Dispatchers.IO) {
                val latest = controller.state.value.devices.firstOrNull { it.eui64.equals(details.eui64, true) } ?: details
                ZigbeeOtaCatalog.find(latest)
              }
              otaResult = lookup.message
              val current = controller.state.value.devices.firstOrNull { it.eui64.equals(details.eui64, true) } ?: details
              otaCandidates = lookup.candidates.filter { ZigbeeOtaCatalog.canStart(current, it) }
              otaCandidate = otaCandidates.firstOrNull()
              if (current.otaQueryFileVersion == null || current.otaManufacturerCode == null || current.otaImageType == null) {
                otaResult = "Oczekiwanie na potwierdzenie zgodności urządzenia."
              } else if (otaCandidates.isEmpty() && !lookup.message.startsWith("Nie udało")) {
                otaResult = "Nie znaleziono dostępnych aktualizacji"
              }
            } finally {
              otaChecking = false
            }
          }
        }
      }
    ) { Text(if (otaChecking) "Sprawdzanie…" else "Sprawdź aktualizacje") }
    if (otaSource == "Plik lokalny") OutlinedButton(
      colors = panelFormActionColors(), border = null,
      enabled = !localPickerOpen && !otaChecking && !otaDownloading && !otaTransferring &&
        details.otaPendingVersion == null && state.gatewayConnected && state.networkUp,
      onClick = {
        if (details.otaQueryFileVersion == null || details.otaManufacturerCode == null || details.otaImageType == null) {
          controller.checkDeviceFirmware(details.eui64)
          controller.testOtaImageNotify(details.eui64)
          otaResult = "Oczekiwanie na potwierdzenie zgodności urządzenia. Wybierz plik ponownie po odpowiedzi."
        } else {
          PanelIdleClock.touch()
          if (!pickOtaFile()) {
            PanelIdleClock.touch()
            otaResult = "Nie udało się otworzyć wyboru pliku OTA."
          }
        }
      }
    ) { Text("Wybierz plik firmware") }
    if (details.otaPendingVersion == null) Text(otaResult, style = MaterialTheme.typography.bodyLarge,
      color = MaterialTheme.colorScheme.onSurfaceVariant)
    val compatibleOtaCandidates = otaCandidates.filter { ZigbeeOtaCatalog.canStart(details, it) }
    LaunchedEffect(compatibleOtaCandidates, otaChecking, details.otaPendingVersion) {
      if (!otaChecking && !otaDownloaded && details.otaPendingVersion == null && !otaDownloading && !otaTransferring && otaCandidate !in compatibleOtaCandidates) {
        otaCandidate = compatibleOtaCandidates.firstOrNull()
        otaDownloaded = false
      }
    }
    if (details.otaPendingVersion == null && compatibleOtaCandidates.isNotEmpty()) {
      Text("Dostępne firmware:",
        style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
      compatibleOtaCandidates.forEach { option ->
        Row(
          modifier = Modifier.fillMaxWidth().clickable {
            if (otaCandidate != option) otaDownloaded = option.source == "local"
            otaCandidate = option
          },
          verticalAlignment = Alignment.CenterVertically
        ) {
          RadioButton(
            selected = otaCandidate == option,
            onClick = {
              if (otaCandidate != option) otaDownloaded = option.source == "local"
              otaCandidate = option
            }
          )
          Column(modifier = Modifier.weight(1f)) {
            Text((if (option.source == "local") option.fileName else option.targetFamily ?: option.source) + " • " +
              option.readableVersion,
              fontWeight = FontWeight.SemiBold)
            if (option.migration) {
              Text("Migracja na inną rodzinę firmware — może wymagać ponownego parowania",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error)
            }
          }
        }
      }
    }
    if (details.otaPendingVersion == null && otaCandidate != null && otaCandidate in compatibleOtaCandidates) {
      val candidateMatchesCurrentDevice = otaCandidate?.let { candidate ->
        ZigbeeOtaCatalog.canInstall(details, candidate)
      } == true
      if (!candidateMatchesCurrentDevice) {
        Text("Brak ponownego potwierdzenia OTA. Użyto wcześniej zweryfikowanych danych.", style = MaterialTheme.typography.bodySmall)
      }
      if (otaCandidate?.let { ZigbeeOtaCatalog.canStart(details, it) } == true && otaCandidate?.source != "local" && !otaDownloaded && details.otaPendingVersion == null) OutlinedButton(
        colors = panelFormActionColors(), border = null,
        enabled = !otaDownloading && !otaChecking,
        onClick = {
          val candidate = otaCandidate ?: return@OutlinedButton
          val latest = controller.state.value.devices.firstOrNull {
            it.eui64.equals(candidate.eui64, true)
          }
          if (latest == null || !ZigbeeOtaCatalog.canStart(latest, candidate)) {
            otaResult = "Dane urządzenia zmieniły się. Sprawdź aktualizacje ponownie."
            return@OutlinedButton
          }
          otaDownloading = true
          otaResult = "Pobieranie i sprawdzanie obrazu OTA…"
          otaScope.launch {
            try {
              val result = withContext(Dispatchers.IO) {
                ZigbeeOtaCatalog.download(catalogContext, candidate)
              }
              otaDownloaded = result.localPath != null
              otaResult = result.message
            } finally {
              otaDownloading = false
            }
          }
        }
      ) { Text(if (otaDownloading) "Pobieranie…" else "Pobierz firmware") }
      if (otaDownloaded) {
        Text("Plik zgodny z urządzeniem.",
          style = MaterialTheme.typography.bodyLarge,
          color = MaterialTheme.colorScheme.onSurfaceVariant)
      }
    }
    if (otaDownloaded && details.otaPendingVersion == null && otaCandidate != null &&
        otaCandidate in compatibleOtaCandidates && !sonoffNeedsVerification) {
      OutlinedButton(
        colors = panelFormActionColors(), border = null,
        enabled = !otaExporting && !otaChecking && !otaDownloading && !otaTransferring,
        onClick = {
          val candidate = otaCandidate ?: return@OutlinedButton
          exportOtaCopy(candidate, OtaCopyExport.name(details.modelId, candidate), false)
        }
      ) { Text(if (otaExporting) "Zapisywanie…" else "Zapisz plik OTA") }
    }
    if (otaExportMessage.isNotBlank()) Text(otaExportMessage, style = MaterialTheme.typography.bodySmall)
    otaExportConfirm?.let { (candidate, name) ->
      PanelFormAlertDialog(
        onDismissRequest = { otaExportConfirm = null },
        title = { Text("Zastąpić kopię OTA?") },
        text = { Text("Plik $name już istnieje w Download/OTA. Czy go nadpisać?") },
        confirmButton = {
          Button(colors = panelFormActionColors(), onClick = {
            otaExportConfirm = null
            exportOtaCopy(candidate, name, true)
          }) { Text("Nadpisz") }
        },
        dismissButton = {
          OutlinedButton(colors = panelFormActionColors(), border = null, onClick = { otaExportConfirm = null }) { Text("Anuluj") }
        }
      )
    }
    LaunchedEffect(otaCandidate, otaDownloaded, otaDownloading, details.otaManufacturerCode,
      details.otaImageType, details.otaQueryFileVersion, details.firmwareFileVersion,
      details.otaPendingVersion) {
      bleImage = null
      useBle = false
      val candidate = otaCandidate
      if (otaDownloaded && !otaDownloading && candidate != null && details.otaPendingVersion == null) {
        bleImage = withContext(Dispatchers.IO) {
          ZigbeeOtaCatalog.prepareBle(catalogContext, details, candidate)
        }
      }
    }
    val eligibleBle = bleImage?.takeIf {
      details.otaPendingVersion == null && details.otaManufacturerCode == it.manufacturer &&
        details.otaImageType == it.imageType && details.otaQueryFileVersion == it.installed &&
        (details.firmwareFileVersion == null || details.firmwareFileVersion == it.installed) &&
        otaDownloaded && otaCandidate != null
    }
    if (eligibleBle != null) {
      Text("Wybierz metodę aktualizacji", fontWeight = FontWeight.Bold)
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.Top
      ) {
        Row(modifier = Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
          RadioButton(selected = !useBle, enabled = otaDownloaded, onClick = { useBle = false })
          Text("Zigbee OTA")
        }
        Row(modifier = Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
          RadioButton(selected = useBle, onClick = { useBle = true })
          Text("Bluetooth OTA")
        }
      }
      Text("Bluetooth OTA – tylko wybrane modele SONOFF", style = MaterialTheme.typography.bodySmall)
      if (useBle) Button(colors = panelFormActionColors(), enabled = !otaChecking && !otaDownloading && !otaTransferring,
        onClick = { activeBle = eligibleBle; showBle = true }) { Text("Aktualizuj przez Bluetooth") }
    }
    if (otaDownloaded && details.otaPendingVersion == null && !sonoffNeedsVerification && !(eligibleBle != null && useBle)) Button(
      colors = panelFormActionColors(),
      enabled = otaDownloaded && !otaChecking && !otaDownloading &&
        !otaTransferring && otaCandidate != null,
      onClick = { otaConfirm = true }
    ) { Text(if (otaTransferring) "Przygotowywanie Zigbee OTA…" else "Aktualizuj przez Zigbee") }
    // Display real device activity only. Requested offsets are an
    // estimate, not confirmed blocks and never imply successful flash.
    val pendingOta = remember(details.eui64, details.otaPendingVersion,
      details.otaCleanupStatus) {
      ZigbeeOtaCatalog.pending(catalogContext, details.eui64)
    }
    var otaClock by remember(details.eui64) {
      mutableStateOf(System.currentTimeMillis())
    }
    LaunchedEffect(details.eui64, details.otaPendingVersion,
      pendingOta?.startedAtMs) {
      if (details.otaPendingVersion != null && pendingOta?.started == true) {
        while (true) {
          otaClock = System.currentTimeMillis()
          delay(10_000L)
        }
      }
    }
    val confirmationTimedOut = pendingOta?.started == true && controller.otaConfirmationTimedOut(details, otaClock)
    val otaUnconfirmed = details.otaPendingVersion == null && details.otaCleanupStatus?.startsWith("OTA zakończone bez potwierdzenia") == true
    val otaVerified = details.otaPendingVersion == null && details.otaSuccessVersion != null
    if (otaVerified) {
      PanelFormAlertDialog(
        onDismissRequest = {},
        icon = {
          Icon(Icons.Default.Check, contentDescription = null,
            tint = Color(0xFF12A71E), modifier = Modifier.size(40.dp))
        },
        title = { Text("Aktualizacja Zigbee OTA udana") },
        text = {
          Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(zigbeeDefaultName, fontWeight = FontWeight.Bold)
            HorizontalDivider()
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
              Text("Poprzednia wersja")
              Text(details.otaPreviousVersion ?: "Nie zapisano")
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
              Text("Nowa wersja")
              Text(details.otaSuccessVersion ?: "", color = Color(0xFF12A71E),
                fontWeight = FontWeight.Bold)
            }
            Text("Wersja firmware potwierdzona odczytem")
          }
        },
        confirmButton = {
          Button(colors = panelFormActionColors(), onClick = { controller.acknowledgeOtaSuccess(details.eui64) },
            modifier = Modifier.fillMaxWidth()) { Text("OK") }
        }
      )
    }
    if (otaUnconfirmed) Text("OTA zakończone bez potwierdzenia wersji", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
    if (otaTransferring || details.otaPendingVersion != null || otaVerified) {
      val requested = details.otaRequestedOffset
      val endReported = details.otaUpgradeEndAtMs != null
      val active = pendingOta?.started == true && (requested != null || details.otaBytesSent != null)
      val imageSize = details.otaImageSize
      val hasRequest = pendingOta?.started == true &&
        requested != null && imageSize != null && imageSize > 0
      val noResponseFor10Minutes = pendingOta?.started == true &&
        !active && !endReported && pendingOta.startedAtMs > 0L &&
        otaClock - pendingOta.startedAtMs >= 10 * 60_000L
      val approxPercent = if (hasRequest)
        ((requested!! * 100L) / imageSize!!).toInt().coerceIn(0, 99)
        else null
      Text(
        when {
          otaVerified -> "Zigbee OTA zakończone — wersja potwierdzona"
          otaTransferring && details.otaPendingVersion == null ->
            "Przygotowywanie Zigbee OTA"
          confirmationTimedOut -> "Nie potwierdzono wersji firmware"
          endReported -> details.otaCleanupStatus ?: "Oczekiwanie na potwierdzenie wersji"
          details.otaCleanupStatus?.startsWith("Czujnik zgłosił błąd OTA") == true -> details.otaCleanupStatus!!
          hasRequest -> "Zigbee OTA w toku — $approxPercent%"
          active -> "Zigbee OTA w toku"
          noResponseFor10Minutes -> "Brak odpowiedzi czujnika przez 10 minut"
          pendingOta?.started == true -> "Oczekiwanie na czujnik"
          else -> "Plik OTA przygotowany"
        },
        style = MaterialTheme.typography.bodyMedium,
        fontWeight = FontWeight.SemiBold
      )
      if (otaVerified) {
        LinearProgressIndicator(
          progress = { 1f },
          modifier = Modifier.fillMaxWidth().height(8.dp)
        )
      } else if (confirmationTimedOut) {
        Text("Brak potwierdzenia. Możesz ponowić odczyt wersji lub ręcznie zakończyć OTA.", style = MaterialTheme.typography.bodySmall)
      } else if (endReported) {
        LinearProgressIndicator(modifier = Modifier.fillMaxWidth().height(8.dp))
      } else if (approxPercent != null) {
        LinearProgressIndicator(
          progress = { approxPercent / 100f },
          modifier = Modifier.fillMaxWidth().height(8.dp)
        )
        Text(
          String.format(java.util.Locale.forLanguageTag("pl-PL"), "%.1f / %.1f kB", requested!! / 1000.0, imageSize!! / 1000.0),
          style = MaterialTheme.typography.bodySmall)
        val rate = details.otaRateBytesPerSecond
        val lastBlock = details.otaLastOffsetAtMs
        if (rate != null && rate > 0.0 && lastBlock != null &&
            otaClock - lastBlock < 60_000L && approxPercent < 100) {
          val minutes = kotlin.math.ceil((imageSize!! - requested!!).coerceAtLeast(0L) / rate / 60.0).toLong()
          Text("Prędkość: ${rate.toInt()} B/s", style = MaterialTheme.typography.bodySmall)
          Text("Pozostały czas: ok. $minutes min", style = MaterialTheme.typography.bodySmall)
        } else if (approxPercent < 100) {
          Text("Prędkość: obliczanie…", style = MaterialTheme.typography.bodySmall)
          Text("Pozostały czas: obliczanie…", style = MaterialTheme.typography.bodySmall)
        }
      } else {
        LinearProgressIndicator(modifier = Modifier.fillMaxWidth().height(8.dp))
        if (active) Text("Pozostały czas: brak danych o pozycji w pliku", style = MaterialTheme.typography.bodySmall)
      }
      if (pendingOta?.started == true && !otaVerified && !active && !endReported && !noResponseFor10Minutes) {
        Text("Oczekiwanie może potrwać do 10 minut.", style = MaterialTheme.typography.bodySmall)
      }
    }
    // Inactive/grey until ten minutes pass with no OTA block requests.
    // One tap sends a single Image Notify for the already staged image.
    val canRetryOta = details.otaPendingVersion != null &&
      pendingOta?.started == true && pendingOta.startedAtMs > 0L &&
      otaClock - pendingOta.startedAtMs >= 10 * 60_000L &&
      details.otaRequestedOffset == null && details.otaBytesSent == null && details.otaUpgradeEndAtMs == null &&
      details.firmwareFileVersion != pendingOta.fileVersion &&
      details.otaQueryFileVersion != pendingOta.fileVersion &&
      details.otaManufacturerCode != null && details.otaImageType != null &&
      state.gatewayConnected && state.networkUp &&
      details.reachable != false &&
      !otaTransferring && !otaDownloading &&
      ZigbeeOtaCatalog.stagedImageSize(catalogContext, details.eui64) != null
    if (pendingOta?.started == true && !otaVerified) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically
      ) {
        OutlinedButton(
          colors = panelFormActionColors(), border = null,
          enabled = !otaTransferring && !otaDownloading && (confirmationTimedOut || details.otaUpgradeEndAtMs == null) && state.gatewayConnected && state.networkUp,
          onClick = { otaCancelConfirm = true }
        ) { Text(if (confirmationTimedOut) "Zakończ OTA bez potwierdzenia" else "Anuluj OTA") }
        Button(
          colors = panelFormActionColors(),
          enabled = canRetryOta,
          onClick = {
            if (controller.retryOtaNotify(details.eui64)) {
              otaClock = System.currentTimeMillis()
              otaResult = "Ponowiono powiadomienie OTA. Oczekiwanie na czujnik."
            } else {
              otaResult = "Ponowienie OTA niedostępne — sprawdź stan Zigbee i pliku."
            }
          }
        ) { Text("Ponów OTA") }
      }
      if (confirmationTimedOut) OutlinedButton(
        colors = panelFormActionColors(), border = null,
        enabled = !otaTransferring && !otaDownloading && state.gatewayConnected && state.networkUp,
        onClick = {
          otaResult = if (controller.retryOtaVersionRead(details.eui64)) "Wysłano odczyt wersji firmware." else "Odczyt chwilowo niedostępny."
        }
      ) { Text("Ponów odczyt wersji") }
    }
    if (otaCancelConfirm) {
      PanelFormAlertDialog(
        onDismissRequest = { otaCancelConfirm = false },
        title = { Text(if (confirmationTimedOut) "Zakończyć OTA bez potwierdzenia?" else "Anulować OTA?") },
        text = { Text(if (confirmationTimedOut) "Plik zostanie usunięty. Aktualizacja nie zostanie uznana za udaną bez potwierdzenia wersji. Nie odłączaj zasilania ani baterii." else "Plik zostanie wycofany z magazynu koordynatora. Nie gwarantuje to przerwania instalacji w urządzeniu. Nie odłączaj zasilania ani baterii.") },
        confirmButton = {
          Button(colors = panelFormActionColors(), onClick = {
            otaCancelConfirm = false
            otaTransferring = true
            controller.cancelOta(details.eui64, finishUnconfirmed = confirmationTimedOut) { message, removed ->
              otaResult = message
              if (removed) otaDownloaded = false
              otaTransferring = false
            }
          }) { Text(if (confirmationTimedOut) "Zakończ bez potwierdzenia" else "Wycofaj plik OTA") }
        },
        dismissButton = { OutlinedButton(colors = panelFormActionColors(), border = null, onClick = { otaCancelConfirm = false }) { Text("Wróć") } }
      )
    }
    if (details.otaPendingVersion != null && pendingOta?.started != true) {
      OutlinedButton(
        colors = panelFormActionColors(), border = null,
        enabled = !otaTransferring && !otaDownloading &&
          (pendingOta?.started != true || (pendingOta.startedAtMs > 0L &&
            otaClock - pendingOta.startedAtMs >= 10 * 60_000L && details.otaRequestedOffset == null && details.otaBytesSent == null)),
        onClick = { otaRemoveConfirm = true }
      ) { Text("Usuń plik OTA") }
    }
    if (otaRemoveConfirm) {
      PanelFormAlertDialog(
        onDismissRequest = { otaRemoveConfirm = false },
        title = { Text("Usuń plik OTA z tabletu?") },
        text = {
          Text("Usunięty zostanie wyłącznie plik przypisany do tego urządzenia " +
            "i jego kopia w SUPLA(t). Nie jest to anulowanie trwającej aktualizacji! " +
            "Jeżeli przesyłanie firmware nadal trwa, nie usuwaj pliku.")
        },
        confirmButton = {
          Button(colors = panelFormActionColors(), onClick = {
            otaRemoveConfirm = false
            val latest = controller.state.value.devices.firstOrNull { it.eui64.equals(details.eui64, true) }
            if (latest == null || latest.otaBytesSent != null || latest.otaRequestedOffset != null || ZigbeeOtaCatalog.pending(catalogContext, details.eui64)?.started == true) return@Button
            otaTransferring = true
            otaResult = "Usuwanie pliku OTA…"
            otaScope.launch {
              try {
                val result = withContext(Dispatchers.IO) {
                  ZigbeeOtaCatalog.removeStaged(catalogContext, details.eui64)
                }
                otaResult = result.message
                if (result.removed) {
                  controller.otaFileRemoved(details.eui64, result.message)
                  otaDownloaded = false
                }
              } catch (e: Exception) {
                otaResult = "Nie udało się usunąć OTA: " +
                  (e.message ?: e.javaClass.simpleName)
              } finally {
                otaTransferring = false
              }
            }
          }) { Text("Usuń plik") }
        },
        dismissButton = {
          OutlinedButton(colors = panelFormActionColors(), border = null, onClick = { otaRemoveConfirm = false }) {
            Text("Wróć")
          }
        }
      )
    }
    if (otaConfirm) {
      PanelFormAlertDialog(
        onDismissRequest = { otaConfirm = false },
        title = { Text("Potwierdź aktualizację Zigbee OTA") },
        text = {
          Text("Wybrany firmware: " +
            (otaCandidate?.source ?: "") + " / " +
            (otaCandidate?.readableVersion ?: "") +
            (if (otaCandidate?.let { !ZigbeeOtaCatalog.canInstall(details, it) && ZigbeeOtaCatalog.canStart(details, it) } == true) "\nBrak ponownego potwierdzenia OTA; użyto wcześniej zweryfikowanych danych. " else ". ") +
            "Aktualizacja może wymagać ponownego sparowania urządzenia. " +
            "Nie odłączaj baterii ani zasilania tabletu podczas przesyłania.")
        },
        confirmButton = {
          Button(colors = panelFormActionColors(), onClick = {
            otaConfirm = false
            val candidate = otaCandidate
            val latest = controller.state.value.devices.firstOrNull { it.eui64.equals(details.eui64, true) }
            if (candidate == null || !otaDownloaded || latest == null || !ZigbeeOtaCatalog.canStart(latest, candidate) ||
                (otaSource == "Liberator – SONOFF" && !ZigbeeOtaCatalog.canInstall(latest, candidate))) {
              otaResult = "Firmware niezgodny z aktualnymi danymi urządzenia lub brak wcześniejszej weryfikacji."
              return@Button
            }
            otaTransferring = true
            otaResult = "Przygotowywanie magazynu OTA na tablecie…"
            otaScope.launch {
              try {
                val stage = withContext(Dispatchers.IO) {
                  ZigbeeOtaCatalog.stageForGateway(catalogContext, candidate)
                }
                otaResult = stage.message
                if (stage.ready) {
                  controller.noteOtaStaged(candidate)
                  val sent = controller.requestOtaTransfer(candidate)
                  otaResult = if (sent)
                    "Oczekiwanie na rozpoczęcie aktualizacji."
                  else "Wstrzymano OTA: stan Zigbee lub urządzenia uległ zmianie."
                }
              } catch (e: Exception) {
                otaResult = "Nie udało się uruchomić OTA: " +
                  (e.message ?: e.javaClass.simpleName)
              } finally {
                otaTransferring = false
              }
            }
          }) { Text("Aktualizuj przez Zigbee") }
        },
        dismissButton = {
          OutlinedButton(colors = panelFormActionColors(), border = null, onClick = { otaConfirm = false }) {
            Text("Anuluj")
          }
        }
      )
    }
  }
  if (showBle) activeBle?.let { image ->
    BleOtaForm(image, details.eui64) { verified ->
      PanelIdleClock.touch()
      showBle = false
      activeBle = null
      if (verified) {
        bleImage = null; otaDownloaded = false; useBle = false
        if (otaSource == "Liberator – SONOFF") sonoffArchive = null
        controller.checkDeviceFirmware(details.eui64)
        otaResult = "BLE OTA potwierdzona. Odczyt wersji Zigbee."
      }
    }
  }
}
