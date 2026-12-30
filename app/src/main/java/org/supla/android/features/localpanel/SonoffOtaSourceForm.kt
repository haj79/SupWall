package org.supla.android.features.localpanel

import android.os.SystemClock
import org.supla.android.features.supwall.PanelFormAlertDialog
import org.supla.android.features.supwall.panelFormActionColors
import android.util.Patterns
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun SonoffOtaSourceForm(
  onDownloaded: (SonoffOtaSource.Archive) -> Unit, onClose: () -> Unit) {
  val context = LocalContext.current
  val scope = rememberCoroutineScope()
  val config = remember { SecureCredentialStore.read(context, SonoffOtaSource.CREDENTIALS) }
  var appId by remember { mutableStateOf(config?.username.orEmpty()) }
  var secret by remember { mutableStateOf(config?.password.orEmpty()) }
  var showSecret by remember { mutableStateOf(false) }
  var editing by remember { mutableStateOf(config == null) }
  var email by remember { mutableStateOf("") }
  val validEmail = Patterns.EMAIL_ADDRESS.matcher(email.trim()).matches()
  var password by remember { mutableStateOf("") }
  var showPassword by remember { mutableStateOf(false) }
  var lease by remember { mutableStateOf(SonoffOtaSource.cachedSession(config?.username.orEmpty().trim())) }
  val session = lease?.session
  var devices by remember { mutableStateOf(emptyList<SonoffOtaSource.Device>()) }
  var selected by remember { mutableStateOf<SonoffOtaSource.Device?>(null) }
  var offers by remember { mutableStateOf(emptyList<SonoffOtaSource.Offer>()) }
  var selectedOffer by remember { mutableStateOf<SonoffOtaSource.Offer?>(null) }
  var busy by remember { mutableStateOf(lease != null) }
  var listFailed by remember { mutableStateOf(false) }
  var status by remember { mutableStateOf("") }
  fun safeError(e: Exception): String {
    val msg = e.message.orEmpty()
    if (e is SonoffOtaSource.ApiException || e is SonoffOtaSource.DownloadException) return msg
    return if (msg.matches(Regex("HTTP [0-9]+|Błąd API \\(-?[0-9]+\\)|Brak uprawnień API \\(407\\)")) ||
      msg.startsWith("Serwer udostępnia nieobsługiwany adres") ||
      msg.startsWith("Zapis do Download/OTA") ||
      msg in setOf("Niezgodna suma SHA-256", "Plik za duży", "Pusty plik firmware",
        "Nie można utworzyć pliku w Download/OTA.", "Nie można zapisać pliku w Download/OTA.",
        "Niepełny zapis pliku OTA.", "Nie można odczytać nazwy zapisanego pliku OTA.", "Nie można udostępnić pliku OTA.")) msg
      else "Nie udało się połączyć lub zweryfikować firmware."
  }
  fun resetSession(message: String) {
    SonoffOtaSource.clearSession()
    lease = null
    devices = emptyList(); selected = null; offers = emptyList(); selectedOffer = null
    listFailed = false; password = ""; showPassword = false
    status = message
  }
  fun currentSession(): SonoffOtaSource.Session? {
    val current = lease
    if (current == null || SonoffOtaSource.cachedSession(appId.trim()) !== current) {
      resetSession("Sesja eWeLink wygasła. Zaloguj się ponownie.")
      return null
    }
    return current.session
  }
  fun handleError(e: Exception) {
    if (e is CancellationException) throw e
    if (e is SonoffOtaSource.ApiException && e.sessionRejected && lease != null) {
      resetSession("Sesja została odrzucona przez eWeLink. Zaloguj się ponownie.")
    } else status = safeError(e)
  }
  fun refreshDevices() {
    val active = currentSession()
    if (active == null) {
      busy = false
      return
    }
    busy = true; listFailed = false
    devices = emptyList(); selected = null; offers = emptyList(); selectedOffer = null
    status = "Odświeżanie listy urządzeń…"
    scope.launch {
      try {
        devices = withContext(Dispatchers.IO) { SonoffOtaSource.devices(active) }
        status = if (devices.isEmpty()) "Nie znaleziono urządzeń z danymi OTA na koncie eWeLink."
          else "Wybierz urządzenie z konta eWeLink."
      } catch (e: Exception) {
        handleError(e)
        listFailed = lease != null
      } finally { busy = false }
    }
  }
  LaunchedEffect(Unit) {
    if (lease != null) refreshDevices()
  }
  LaunchedEffect(lease, busy) {
    val active = lease ?: return@LaunchedEffect
    if (busy) return@LaunchedEffect
    delay((active.expiresAt - SystemClock.elapsedRealtime()).coerceAtLeast(0L))
    if (lease === active && !busy) resetSession("Sesja eWeLink wygasła. Zaloguj się ponownie.")
  }
  PanelFormAlertDialog(
    onDismissRequest = {},
    autoDismiss = false,
    title = { Text("eWeLink – pobieranie firmware") },
    text = {
      Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (editing) {
          Text("Dane uprawnionego klienta API. Zapisywane lokalnie.")
          OutlinedTextField(appId, { appId = it }, label = { Text("App ID") }, singleLine = true,
            enabled = !busy)
          OutlinedTextField(secret, { secret = it }, label = { Text("App Secret") }, singleLine = true,
            visualTransformation = if (showSecret) VisualTransformation.None else PasswordVisualTransformation(),
            trailingIcon = {
              IconButton(enabled = !busy, onClick = { showSecret = !showSecret }) {
                Icon(if (showSecret) Icons.Filled.VisibilityOff else Icons.Filled.Visibility,
                  contentDescription = if (showSecret) "Ukryj App Secret" else "Pokaż App Secret")
              }
            }, enabled = !busy)
          Button(colors = panelFormActionColors(), enabled = !busy && appId.isNotBlank() && secret.isNotBlank(), onClick = {
            if (SecureCredentialStore.write(context, SonoffOtaSource.CREDENTIALS, appId.trim(), secret.trim())) {
              editing = false
              showSecret = false
              resetSession("Zapisano konfigurację.")
            } else status = "Nie udało się zapisać konfiguracji."
          }) { Text("Zapisz konfigurację") }
        } else {
          OutlinedButton(colors = panelFormActionColors(), border = null, enabled = !busy, onClick = { showSecret = false; showPassword = false; editing = true }) { Text("Konfiguracja klienta API") }
          if (session == null) {
            OutlinedTextField(email, { email = it }, label = { Text("E-mail eWeLink") }, singleLine = true,
              keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
              isError = email.isNotBlank() && !validEmail,
              supportingText = {
                if (email.isNotBlank() && !validEmail) Text("Nieprawidłowy adres e-mail.")
              }, enabled = !busy)
            OutlinedTextField(password, { password = it }, label = { Text("Hasło eWeLink") },
              keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
              visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
              trailingIcon = {
                IconButton(enabled = !busy, onClick = { showPassword = !showPassword }) {
                  Icon(if (showPassword) Icons.Filled.VisibilityOff else Icons.Filled.Visibility,
                    contentDescription = if (showPassword) "Ukryj hasło" else "Pokaż hasło")
                }
              }, singleLine = true, enabled = !busy)
            Button(colors = panelFormActionColors(), enabled = !busy && validEmail && password.isNotBlank(),
              onClick = {
                val account = email.trim(); val pass = password
                val id = appId.trim(); val key = secret.trim()
                password = ""; showPassword = false; busy = true; status = "Logowanie…"
                scope.launch {
                  try {
                    val result = withContext(Dispatchers.IO) {
                      val next = SonoffOtaSource.login(account, pass, id, key)
                      next to SonoffOtaSource.devices(next)
                    }
                    lease = SonoffOtaSource.rememberSession(result.first); devices = result.second
                    status = if (devices.isEmpty()) "Nie znaleziono urządzeń z danymi OTA na koncie eWeLink."
                      else "Wybierz urządzenie z konta eWeLink."
                  } catch (e: Exception) { handleError(e) } finally { busy = false }
                }
              }) { Text("Zaloguj") }
          } else {
            if (listFailed) OutlinedButton(colors = panelFormActionColors(), border = null, enabled = !busy,
              onClick = { refreshDevices() }) { Text("Odśwież listę urządzeń") }
            devices.forEach { option ->
              Row {
                RadioButton(selected == option, enabled = !busy, onClick = {
                  selected = option; offers = emptyList(); selectedOffer = null; status = ""
                })
                Text(listOf(option.name, option.model, option.version).distinct().joinToString(" • "))
              }
            }
            Button(colors = panelFormActionColors(), enabled = !busy && selected != null, onClick = {
              val current = currentSession() ?: return@Button
              val chosen = selected ?: return@Button
              busy = true; offers = emptyList(); selectedOffer = null; status = "Sprawdzanie…"
              scope.launch {
                try {
                  offers = withContext(Dispatchers.IO) { SonoffOtaSource.offers(current, chosen) }
                  selectedOffer = offers.singleOrNull()
                  status = when {
                    offers.isEmpty() -> "Serwer nie udostępnił pliku dla wersji z konta eWeLink."
                    offers.size > 1 -> "Wybierz plik firmware do pobrania."
                    else -> "Dostępne firmware: ${offers.first().version}"
                  }
                } catch (e: Exception) { handleError(e) } finally { busy = false }
              }
            }) { Text("Sprawdź dostępne firmware") }
            if (offers.size > 1) {
              offers.forEach { offer ->
                Row {
                  RadioButton(selectedOffer == offer, enabled = !busy, onClick = { selectedOffer = offer })
                  Text(if (offers.count { it.version == offer.version } > 1)
                    "${offer.version} • SHA-256 ${offer.digest.take(12)}" else offer.version)
                }
              }
            }
            Button(colors = panelFormActionColors(), enabled = !busy && selected != null && selectedOffer != null, onClick = {
              if (currentSession() == null) return@Button
              val chosen = selected ?: return@Button
              val offer = selectedOffer ?: return@Button
              busy = true; status = "Pobieranie i weryfikacja SHA-256…"
              scope.launch {
                try {
                  val archive = withContext(Dispatchers.IO) { SonoffOtaSource.downloadOffer(context, offer, chosen) }
                  status = "Zapisano: ${archive.path}. SHA-256 zgodna."
                  onDownloaded(archive)
                } catch (e: Exception) { handleError(e) } finally { busy = false }
              }
            }) { Text(if (busy && status.startsWith("Pobieranie")) "Pobieranie…" else
              selectedOffer?.let { "Pobierz firmware " + it.version } ?: "Pobierz firmware") }
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (status.isNotBlank()) Text(status, style = MaterialTheme.typography.bodyMedium)
            OutlinedButton(colors = panelFormActionColors(), border = null, enabled = !busy, onClick = {
              resetSession("Wylogowano lokalnie.")
            }) { Text("Wyloguj lokalnie") }
          }
        }
        if (!editing && session != null) Text("Pobrane pliki znajdziesz w Download/OTA. Wróć do aktualizacji OTA, aby sprawdzić zgodność i zainstalować firmware.")
        if (editing || session == null) {
          if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
          if (status.isNotBlank()) Text(status)
        }
      }
    },
    confirmButton = { OutlinedButton(colors = panelFormActionColors(), border = null, enabled = !busy, onClick = onClose) { Text("Powrót") } }
  )
}
