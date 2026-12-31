package org.supla.android.features.supwall

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.supla.android.BuildConfig
import java.io.File
import java.util.Locale

@Composable
internal fun PanelApkUpdateContent() {
  val context = LocalContext.current
  val scope = rememberCoroutineScope()
  var release by remember { mutableStateOf<PanelApkRelease?>(null) }
  var downloaded by remember { mutableStateOf<File?>(null) }
  var busy by remember { mutableStateOf(false) }
  var downloading by remember { mutableStateOf(false) }
  var progress by remember { mutableIntStateOf(0) }
  var error by remember { mutableStateOf(false) }
  var message by remember { mutableStateOf("") }
  var job by remember { mutableStateOf<Job?>(null) }

  fun start(action: suspend () -> Unit) {
    if (busy) return
    busy = true
    error = false
    job = scope.launch {
      try {
        action()
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        error = true
        message = e.message ?: "Nie udało się wykonać operacji."
      } finally {
        busy = false
        downloading = false
      }
    }
  }

  Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
    Text(
      "Zainstalowana wersja: ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})",
      fontWeight = FontWeight.Bold
    )
    Text(
      "Kanał: Lite – wydania testowe GitHub. Instalacja wymaga Twojego potwierdzenia.",
      style = MaterialTheme.typography.bodySmall
    )
    Button(colors = panelFormActionColors(), enabled = !busy, modifier = Modifier.fillMaxWidth(),
      onClick = {
        release = null
        downloaded = null
        message = "Sprawdzam dostępność aktualizacji…"
        start {
          val found = PanelApkUpdate.check(context.applicationContext)
          release = found
          message = if (found == null) "Brak udostępnionej nowszej aktualizacji testowej."
            else "Dostępna aktualizacja."
        }
      }) { Text("Sprawdź aktualizację") }

    release?.let { available ->
      val size = String.format(Locale("pl", "PL"), "%.1f MB", available.sizeBytes / 1024.0 / 1024.0)
      Text("Nowa wersja: ${available.versionName} (${available.versionCode})", fontWeight = FontWeight.Bold)
      Text("Rozmiar: $size", style = MaterialTheme.typography.bodySmall)
      if (downloaded == null) {
        Button(colors = panelFormActionColors(), enabled = !busy, modifier = Modifier.fillMaxWidth(),
          onClick = {
            progress = 0
            downloading = true
            message = "Pobieram APK…"
            start {
              downloaded = PanelApkUpdate.download(context.applicationContext, available) {
                progress = it
                if (it == 100) message = "Sprawdzam plik i podpis APK…"
              }
              message = "APK pobrane i sprawdzone. Możesz zainstalować aktualizację."
            }
          }) { Text("Pobierz APK") }
      } else {
        Button(colors = panelFormActionColors(), enabled = !busy, modifier = Modifier.fillMaxWidth(),
          onClick = {
            val file = downloaded ?: return@Button
            message = "Sprawdzam podpis APK…"
            start {
              PanelApkUpdate.verify(context.applicationContext, file, available)
              message = if (PanelApkUpdate.openInstaller(context, file)) {
                "Potwierdź aktualizację w instalatorze Androida."
              } else {
                "Zezwól tej aplikacji na instalowanie aplikacji, wróć i ponownie wybierz Instaluj."
              }
            }
          }) { Text("Instaluj aktualizację") }
      }
    }

    if (downloading) {
      LinearProgressIndicator(progress = { progress / 100f }, modifier = Modifier.fillMaxWidth())
      Text("$progress%", style = MaterialTheme.typography.bodySmall)
      OutlinedButton(onClick = {
        job?.cancel()
        message = "Pobieranie anulowane."
      }) { Text("Anuluj pobieranie") }
    } else if (busy) {
      LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
    }
    if (message.isNotBlank()) {
      Text(message, color = if (error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
        style = MaterialTheme.typography.bodyMedium)
    }
  }
}
