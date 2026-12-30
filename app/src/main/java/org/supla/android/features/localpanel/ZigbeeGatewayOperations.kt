package org.supla.android.features.localpanel

import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

/** Stage 11 alpha returns CLI results in the native log, not over MQTT. */
internal class ZigbeeGatewayOperations(private val controller: ZigbeeController) {
  data class Status(val channel: Int, val rawPower: Int, val updateId: Int, val mask: String)
  private data class Cursor(val inode: Long, val size: Long)

  companion object {
    private const val LOG = "/data/vensi/zigbee.log"
  }

  private suspend fun root(command: String): String = withContext(Dispatchers.IO) {
    val p = ProcessBuilder("su").redirectErrorStream(true).start()
    val reader = FutureTask { p.inputStream.bufferedReader().use { it.readText() } }
    Thread(reader, "zigbee-gateway-root").apply { isDaemon = true; start() }
    try {
      p.outputStream.bufferedWriter().use { it.write(command + "\nexit \$?\n") }
      check(p.waitFor(12, TimeUnit.SECONDS)) { "Przekroczono czas dostępu root" }
      val out = reader.get(2, TimeUnit.SECONDS)
      check(p.exitValue() == 0) { "Polecenie root nie powiodło się" }
      out
    } finally {
      p.destroy()
      reader.cancel(true)
    }
  }

  private fun parseCursor(text: String): Cursor {
    val match = Regex("""(?m)^(\d+)\s+(\d+)\s*$""").find(text)
      ?: error("Nie można odczytać pozycji logu Zigbee")
    return Cursor(match.groupValues[1].toLong(), match.groupValues[2].toLong())
  }

  private suspend fun cursor() = parseCursor(root("stat -c '%i %s' $LOG"))

  private suspend fun freshLog(from: Cursor): String {
    // One root session per poll, exactly the tail/grep path verified on the tablet.
    // Read cursor metadata before and after the slice to reject a rotated log.
    val output = root("stat -c 'S11_CURSOR %i %s' $LOG; " +
      "tail -c +${from.size + 1} $LOG | grep -ai stage11 || true; " +
      "stat -c 'S11_CURSOR %i %s' $LOG")
    val positions = Regex("""(?m)^S11_CURSOR (\d+)\s+(\d+)\s*$""").findAll(output)
      .map { Cursor(it.groupValues[1].toLong(), it.groupValues[2].toLong()) }.toList()
    check(positions.size == 2 && positions.all { it.inode == from.inode && it.size >= from.size }) {
      "Log Zigbee został obrócony lub jest niedostępny; wynik niepotwierdzony"
    }
    check(positions.last().size - from.size <= 262144) {
      "Zbyt dużo nowych danych logu; wynik niepotwierdzony"
    }
    return output
  }

  private suspend fun <T> readCommand(command: String, timeoutMs: Long, parse: (String) -> T?): T {
    val start = cursor()
    check(controller.sendStage11Command(command)) { "Brak połączenia MQTT z bramką" }
    val deadline = SystemClock.elapsedRealtime() + timeoutMs
    val marker = Regex("\"command\"\\s*:\\s*\"" + Regex.escape(command) + "\"")
    var sawCommand = false
    var stageLines = 0
    do {
      delay(700)
      val lines = freshLog(start)
      stageLines = lines.lineSequence().count { it.startsWith("Stage11", ignoreCase = true) }
      val pos = marker.findAll(lines).lastOrNull()?.range?.first
      if (pos != null) {
        sawCommand = true
        parse(lines.substring(pos))?.let {
          Log.i("ZigbeeStage11", "Confirmed $command: $stageLines new Stage11 lines")
          return it
        }
      }
    } while (SystemClock.elapsedRealtime() < deadline)
    Log.w("ZigbeeStage11", "Timeout $command: marker=$sawCommand, stageLines=$stageLines")
    error(if (sawCommand) "Bramka przyjęła polecenie; brak pełnej odpowiedzi Stage 11"
      else "Nie znaleziono nowego wpisu polecenia Stage 11 w logu")
  }

  private suspend fun readStatus(timeoutMs: Long = 30000): Status = readCommand("stage11 status", timeoutMs) { log ->
    val radio = Regex("""Stage11 channel (\d+) txPower (-?\d+)""").find(log)
    val update = Regex("""Stage11 updateId (\d+) mask (0x[0-9a-fA-F]+)""").find(log)
    if (radio == null || update == null) null else Status(
      radio.groupValues[1].toInt(), radio.groupValues[2].toInt(),
      update.groupValues[1].toInt(), update.groupValues[2]
    )
  }

  private suspend fun <T> exclusive(block: suspend () -> T): T {
    check(controller.beginGatewayMaintenance()) { "Bramka zajęta: zakończ parowanie, konfigurację lub OTA" }
    try { return block() } finally { controller.endGatewayMaintenance() }
  }

  suspend fun status(): Status = exclusive {
    readStatus()
  }

  suspend fun scan(): Map<Int, Int> = exclusive {
    val state = controller.state.value
    check(state.mode == ZigbeeMode.COORDINATOR && state.networkUp) { "Skan wymaga aktywnego koordynatora" }
    readCommand("stage11 scan", 45000) { log ->
      val completed = Regex("""Stage11 scan complete status (0x[0-9A-Fa-f]+)""").find(log)
      val rejected = Regex("""Stage11 scan schedule status (0x[0-9A-Fa-f]+)""").find(log)
      check(rejected == null || rejected.groupValues[1].equals("0x00", true)) { "Moduł odrzucił skan" }
      if (completed == null) null else {
        check(completed.groupValues[1].equals("0x00", true)) { "Skan zakończony błędem" }
        val values = Regex("""Stage11 scan channel (\d+) rssi (-?\d+)""")
          .findAll(log.substring(0, completed.range.first)).associate {
            it.groupValues[1].toInt() to it.groupValues[2].toInt()
          }
        check(values.keys == (11..26).toSet()) { "Niepełny wynik skanowania" }
        values.toSortedMap()
      }
    }
  }

  suspend fun changeChannel(old: Int, target: Int): Status = exclusive {
    check(old in 11..26 && target in 11..26 && old != target) { "Nieprawidłowy kanał" }
    val before = readStatus()
    check(before.channel == old) { "Kanał zmienił się od ostatniego odczytu; odśwież ustawienia" }
    val s = controller.state.value
    check(s.mode == ZigbeeMode.COORDINATOR && s.networkUp && s.gatewayConnected) { "Koordynator nie jest gotowy" }
    val mask = before.mask.removePrefix("0x").toLong(16)
    check((mask and (1L shl target)) != 0L) { "Kanał jest poza maską sieci" }
    check(controller.sendStage11Command("stage11 channel $old $target")) { "Nie wysłano polecenia" }
    // Never automatically resend or roll back a network migration.
    // The tested hub reported the old channel with an incremented update ID
    // before actually switching; an early read is not a rejection.
    val deadline = SystemClock.elapsedRealtime() + 90_000L
    var last: Status? = null
    try {
      delay(12_000)
      while (SystemClock.elapsedRealtime() < deadline) {
        val remaining = deadline - SystemClock.elapsedRealtime()
        if (remaining <= 0L) break
        val observed = try {
          readStatus(minOf(20_000L, remaining))
        } catch (e: kotlinx.coroutines.CancellationException) {
          throw e
        } catch (e: Exception) {
          Log.w("ZigbeeStage11", "Migration status read not confirmed; will poll again", e)
          null
        }
        if (observed != null) {
          last = observed
          if (observed.channel == target) return@exclusive observed
          Log.i("ZigbeeStage11", "Migration pending: channel ${observed.channel}, expected $target")
        }
        val pause = deadline - SystemClock.elapsedRealtime()
        if (pause > 0) delay(minOf(5_000L, pause))
      }
      error("Polecenie wysłane; zmiana kanału niepotwierdzona. Ostatni odczyt: ${last?.channel ?: "—"}. Odśwież stan przed kolejną próbą.")
    } finally {
      controller.requestChipStatusRefresh()
    }
  }

  suspend fun restart(): Unit = exclusive {
    root("stop zigbee && sleep 3 && start zigbee")
    val deadline = SystemClock.elapsedRealtime() + 30000
    val afterStart = SystemClock.elapsedRealtime()
    val afterStartWall = System.currentTimeMillis()
    while (SystemClock.elapsedRealtime() < deadline) {
      delay(2000)
      if (controller.state.value.gatewayConnected) {
        controller.requestChipStatusRefresh()
        delay(700)
        if ((controller.state.value.radioChannelUpdatedAt >= afterStart ||
            (controller.state.value.ncpStackVersionUpdatedAt ?: 0L) >= afterStartWall) &&
          root("getprop init.svc.zigbee").lineSequence().any { it.trim() == "running" }) return@exclusive
      }
    }
    error("Restart zlecony; brak świeżego potwierdzenia bramki")
  }
}
