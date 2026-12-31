package org.supla.android.features.localpanel

import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.BufferedReader
import java.io.InputStreamReader

private const val TAG = "SystemController"

/**
 * Root-only system actions. Rebooting the device requires the Android
 * `REBOOT` permission, which ordinary (non-system) apps cannot hold - so
 * this shells out to `su -c reboot` instead. Requires the tablet to be
 * rooted and the root manager (e.g. Magisk) to grant this app su access
 * on first use.
 */
class SystemController {

  private val _lastError = MutableStateFlow<String?>(null)
  val lastError: StateFlow<String?> = _lastError.asStateFlow()

  fun rebootDevice() {
    _lastError.value = "Wysyłam polecenie restartu..."
    runCatching {
      // Writing the command to su's stdin (instead of passing it as a
      // "-c" argument) works across virtually every su implementation,
      // regardless of its exact argument syntax.
      val process = ProcessBuilder("su").redirectErrorStream(true).start()
      process.outputStream.bufferedWriter().use { it.write("reboot\nexit\n") }
      val output = BufferedReader(InputStreamReader(process.inputStream)).readText()
      val exitCode = process.waitFor()
      Log.i(TAG, "su reboot exit=$exitCode output=$output")
      if (exitCode != 0) {
        _lastError.value = "su zwrócił kod $exitCode. Wyjście: ${output.ifBlank { "(puste)" }}"
      }
      // If reboot actually starts, the app process is killed before we get here.
    }.onFailure {
      Log.e(TAG, "Reboot failed", it)
      _lastError.value = "Nie udało się uruchomić 'su': ${it.message} (czy na pewno jest zainstalowany menedżer roota, np. Magisk?)"
    }
  }
}