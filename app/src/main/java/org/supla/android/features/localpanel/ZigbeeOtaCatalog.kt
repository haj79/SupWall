package org.supla.android.features.localpanel

import android.content.Context
import org.json.JSONArray
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit

/**
 * Zigbee OTA catalogue and safe download to the tablet's private storage.
 * NO image is sent to Zigbee; NO OTA server or flashing operation is activated.
 * Device OTA manufacturerCode/imageType must be observed separately before installation.
 */
internal object ZigbeeOtaCatalog {
  private const val INDEX_URL =
    "https://raw.githubusercontent.com/Koenkk/zigbee-OTA/master/index.json"
  private const val MAX_INDEX_BYTES = 8 * 1024 * 1024
  private const val MAX_IMAGE_BYTES = 16 * 1024 * 1024
  private const val OTA_MAGIC = 0x0BEEF11E

  data class Candidate(
    val fileName: String,
    val url: String,
    val fileVersion: Long,
    val manufacturerCode: Int,
    val imageType: Int,
    val fileSize: Long,
    val sha512: String,
    val eui64: String,
    val installedVersion: Long,
    val source: String = "Koenkk",
    val gitSha: String = "",
    val migration: Boolean = false,
    val targetFamily: String? = null,
    val displayVersion: String? = null,
    val identityVerified: Boolean = false
  ) {
    val readableVersion: String get() = displayVersion ?: ("0x" + fileVersion.toString(16).uppercase().padStart(8, '0'))
  }

  data class Lookup(val message: String, val candidate: Candidate? = null, val candidates: List<Candidate> = emptyList())
  data class Download(val message: String, val localPath: String? = null)
  data class Stage(val message: String, val ready: Boolean = false)
  data class Pending(val eui64: String, val source: String, val fileVersion: Long,
    val started: Boolean, val startedAtMs: Long = 0L)
  data class Removal(val message: String, val removed: Boolean = false)

  // Catalogue discovery and transfer eligibility are deliberately separate.
  fun canInstall(device: ZigbeeDevice, candidate: Candidate): Boolean =
    device.eui64.equals(candidate.eui64, true) &&
      device.otaManufacturerCode == candidate.manufacturerCode &&
      device.otaImageType == candidate.imageType &&
      device.otaQueryFileVersion == candidate.installedVersion &&
      (device.firmwareFileVersion == null || device.firmwareFileVersion == candidate.installedVersion) &&
      candidate.installedVersion >= 0L && candidate.fileVersion > candidate.installedVersion

  /** A previously verified candidate survives a missing repeat response.
   * Any positive contradiction in identity or installed version still rejects it.
   */
  fun canStart(device: ZigbeeDevice, candidate: Candidate): Boolean {
    if (canInstall(device, candidate)) return true
    if (!candidate.identityVerified || !device.eui64.equals(candidate.eui64, true) ||
        candidate.installedVersion < 0L || candidate.fileVersion <= candidate.installedVersion) return false
    return (device.otaManufacturerCode == null || device.otaManufacturerCode == candidate.manufacturerCode) &&
      (device.otaImageType == null || device.otaImageType == candidate.imageType) &&
      (device.otaQueryFileVersion == null || device.otaQueryFileVersion == candidate.installedVersion) &&
      (device.firmwareFileVersion == null || device.firmwareFileVersion == candidate.installedVersion)
  }

  // Display only: never use human-readable labels for OTA comparisons.
  private fun readableCatalogVersion(item: org.json.JSONObject, fileName: String,
    device: ZigbeeDevice, version: Long): String? {
    val dotted = Regex("""[0-9]+(?:\.[0-9]+){1,3}""")
    for (key in listOf("softwareVersion", "firmwareVersion", "versionName", "version")) {
      val value = item.optString(key).trim()
      if (dotted.matches(value)) return value
    }
    val named = Regex("""(?i)(?:^|[-_])v([0-9]+(?:\.[0-9]+){1,3})(?=[-_.]|$)""")
      .find(fileName)?.groupValues?.get(1)
    if (named != null) return named
    // Verified SONOFF encoding; apply only if the installed build string
    // independently agrees with the same encoding of the live OTA version.
    if (device.manufacturerName?.equals("SONOFF", true) == true) {
      fun decode(value: Long): String? {
        if (value !in 0x1000L..0x9999L) return null
        val hex = value.toString(16)
        if (!hex.all { it in '0'..'9' }) return null
        return "${hex[0]}.${hex[1]}.${hex.substring(2).toInt()}"
      }
      val installed = device.otaQueryFileVersion ?: device.firmwareFileVersion
      if (installed != null && decode(installed) == device.firmwareBuildId)
        return decode(version)
    }
    return null
  }

  fun check(device: ZigbeeDevice): String = find(device).message

  fun find(device: ZigbeeDevice): Lookup {
    val model = device.modelId?.trim()?.takeIf { it.isNotEmpty() }
      ?: return Lookup("Brak odczytanego modelu urządzenia. Najpierw odczytaj dane Zigbee.")
    val installed = device.otaQueryFileVersion ?: device.firmwareFileVersion
    val manufacturerCode = device.otaManufacturerCode
    val imageTypeId = device.otaImageType
    val confirmed = manufacturerCode != null && imageTypeId != null && device.otaQueryFileVersion != null
    // Discovery by explicit model is allowed before live OTA identity is available.
    // Unknown current version is not evidence that any image is newer.
    val baseline = installed ?: -1L
    return try {
      // A failure in Koenkk must not prevent checking independent sources.
      var catalogFailed = false
      val list = try {
        JSONArray(String(getBytes(INDEX_URL, MAX_INDEX_BYTES), StandardCharsets.UTF_8))
      } catch (_: Exception) {
        catalogFailed = true
        JSONArray()
      }
      val matches = mutableListOf<Candidate>()
      for (i in 0 until list.length()) {
        val item = list.optJSONObject(i) ?: continue
        val catalogModel = item.optString("modelId").trim()
        if (catalogModel.isNotBlank() && !catalogModel.equals(model, ignoreCase = true)) continue
        val catalogManufacturer = item.optString("manufacturerName").trim()
        val deviceManufacturer = device.manufacturerName?.trim().orEmpty()
        if (catalogManufacturer.isNotEmpty() &&
          (deviceManufacturer.isEmpty() ||
            !catalogManufacturer.equals(deviceManufacturer, ignoreCase = true))) continue
        val version = item.optLong("fileVersion", -1L)
        val code = item.optInt("manufacturerCode", -1)
        val imageType = item.optInt("imageType", -1)
        val fileSize = item.optLong("fileSize", -1L)
        val checksum = item.optString("sha512").lowercase()
        val url = item.optString("url")
        val fileName = item.optString("fileName")
        if (version <= baseline || version > 0xFFFFFFFFL || code !in 0..65535 || imageType !in 0..65535 ||
          (manufacturerCode != null && code != manufacturerCode) || (imageTypeId != null && imageType != imageTypeId) ||
          (!confirmed && catalogModel.isBlank()) ||
          fileSize !in 56L..MAX_IMAGE_BYTES.toLong() ||
          !url.startsWith("https://") || fileName.isBlank()) continue
        matches.add(Candidate(fileName, url, version, code, imageType, fileSize,
          checksum, device.eui64, baseline,
          displayVersion = readableCatalogVersion(item, fileName, device, version)))
      }

      // Standard PVVX images for every supported device, matched by live OTA IDs.
      if (confirmed && manufacturerCode == 0x1141) {
        try {
          val entries = JSONArray(String(getBytes(
            "https://api.github.com/repos/pvvx/ZigbeeTLc/contents/bin", MAX_INDEX_BYTES),
            StandardCharsets.UTF_8))
          for (j in 0 until entries.length()) {
            val entry = entries.optJSONObject(j) ?: continue
            val name = entry.optString("name")
            val parts = name.split("-")
            if (parts.size < 4 || !name.endsWith(".zigbee", true)) continue
            val code = parts[0].toIntOrNull(16) ?: continue
            val type = parts[1].toIntOrNull(16) ?: continue
            val version = parts[2].toLongOrNull(16) ?: continue
            val size = entry.optLong("size", -1)
            val url = entry.optString("download_url")
            if (code != manufacturerCode || type != imageTypeId ||
                version <= baseline || version > 0xFFFFFFFFL ||
                size !in 56L..MAX_IMAGE_BYTES.toLong() ||
                !url.startsWith("https://raw.githubusercontent.com/pvvx/ZigbeeTLc/")) continue
            matches.add(Candidate(name, url, version, code, type,
              size, "", device.eui64, baseline, "pvvx", targetFamily = "PVVX"))
          }
        } catch (_: Exception) {
          catalogFailed = true
        }
      }

      // Public pvvx catalogue for migration from devbis Zigbee 1.1.0.
      // Manufacturer/image metadata must match the client's live OTA query.
      if (device.modelId.equals("LYWSD03MMC", true) || device.modelId.equals("LYWSD03MMC-z", true)) {
        try {
          val api = "https://api.github.com/repos/pvvx/ZigbeeTLc/contents/bin/devbis"
          val entries = JSONArray(String(getBytes(api, MAX_INDEX_BYTES), StandardCharsets.UTF_8))
          for (j in 0 until entries.length()) {
            val entry = entries.optJSONObject(j) ?: continue
            val name = entry.optString("name")
            val parts = name.split("-")
            if (parts.size < 4 || !name.endsWith(".zigbee", true)) continue
            val code = parts[0].toIntOrNull(16) ?: continue
            val type = parts[1].toIntOrNull(16) ?: continue
            val version = parts[2].toLongOrNull(16) ?: continue
            val size = entry.optLong("size", -1)
            val sha = entry.optString("sha")
            val url = entry.optString("download_url")
            // Explicit migration images from the documented upstream directory.
            // The wire OTA version must still advance; target family numbering is separate.
            val targetFamily = when {
              code == 0x1141 && type == 0x020a && name.contains("z03mmc_v1100", true) -> "Devbis"
              type == 0x0203 && (code == 0xDB15 || code == 0x1141) -> "PVVX"
              else -> continue
            }
            if (version <= baseline || version > 0xFFFFFFFFL || size !in 56L..MAX_IMAGE_BYTES.toLong() ||
                !url.startsWith("https://raw.githubusercontent.com/pvvx/")) continue
            matches.add(Candidate(name, url, version, code, type,
              size, "", device.eui64, baseline, "pvvx", sha, true, targetFamily))
          }
        } catch (_: Exception) {
          catalogFailed = true
          // A temporarily unavailable secondary catalogue cannot block Koenkk.
        }
      }
      val all = matches.filter { !confirmed || canInstall(device, it) }
        .map { it.copy(identityVerified = canInstall(device, it)) }
        .distinctBy { listOf(it.manufacturerCode, it.imageType, it.fileVersion, it.targetFamily ?: it.source) }
        .sortedWith(compareByDescending<Candidate> { it.fileVersion }
          .thenBy { if (it.source == "Koenkk") 0 else 1 })
      val candidate = all.firstOrNull()
      if (candidate == null) Lookup(
        if (catalogFailed) "Nie udało się sprawdzić wszystkich katalogów OTA."
        else if (!confirmed || installed == null) "Oczekiwanie na potwierdzenie zgodności urządzenia."
        else "Nie znaleziono dostępnych aktualizacji"
      ) else Lookup(
        if (all.any { canInstall(device, it) }) "Znaleziono dostępne aktualizacje"
        else "Znaleziono firmware. Oczekiwanie na potwierdzenie zgodności i wersji urządzenia.",
        candidate, all
      )
    } catch (e: Exception) {
      Lookup("Nie udało się sprawdzić aktualizacji: ${e.message ?: e.javaClass.simpleName}")
    }
  }

  /**
   * Only downloads the metadata-matched candidate to the private app files.
   * Check the standard Zigbee OTA header and size before retaining it.
   * Even a fully checked file is NOT authorized for install on this device.
   */
  data class LocalImport(val message: String, val candidate: Candidate? = null)

  fun importLocal(context: Context, uri: android.net.Uri, device: ZigbeeDevice,
    expectedSha256: String? = null): LocalImport {
    val eui = device.eui64.uppercase()
    if (!eui.matches(Regex("[0-9A-F]{16}"))) return LocalImport("Nieprawidłowy identyfikator urządzenia.")
    if (pending(context, eui) != null) return LocalImport("Najpierw zakończ poprzednią aktualizację.")
    val dir = File(context.filesDir, "zigbee_ota")
    if (!dir.exists() && !dir.mkdirs()) return LocalImport("Nie można utworzyć folderu OTA.")
    val temp = try { File.createTempFile("local_", ".part", dir) }
      catch (e: Exception) { return LocalImport("Nie można przygotować pliku OTA.") }
    try {
      val input = context.contentResolver.openInputStream(uri)
        ?: return LocalImport("Nie można otworzyć pliku.")
      val digest = expectedSha256?.let { java.security.MessageDigest.getInstance("SHA-256") }
      input.use { stream ->
        temp.outputStream().use { output ->
          val buffer = ByteArray(16384)
          var total = 0L
          while (true) {
            val n = stream.read(buffer)
            if (n < 0) break
            total += n
            if (total > MAX_IMAGE_BYTES) return LocalImport("Plik OTA jest za duży.")
            digest?.update(buffer, 0, n)
            output.write(buffer, 0, n)
          }
        }
      }
      if (digest != null && digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) } != expectedSha256)
        return LocalImport("Niezgodna suma SHA-256 pobranego pliku.")
      // A SONOFF BLE container is accepted only if the existing protocol
      // validates the complete wrapper, CRCs, live identity and newer version.
      // Keep the canonical Zigbee image in the existing OTA cache.
      if (temp.length() >= 164) {
        val prefix = ByteArray(4)
        java.io.DataInputStream(temp.inputStream()).use { it.readFully(prefix) }
        if (prefix[0] == 3.toByte() && prefix[1] == 1.toByte()) {
          val manufacturer = device.otaManufacturerCode
          val type = device.otaImageType
          val installed = device.otaQueryFileVersion
          if (manufacturer != 0x1286 || type == null || installed == null ||
              !(device.manufacturerName?.contains("SONOFF", true) == true ||
                device.manufacturerName?.contains("eWeLink", true) == true))
            return LocalImport("Plik niezgodny z urządzeniem.")
          val raw = temp.readBytes()
          try {
            org.supla.android.features.localpanel.bleota.OtaProtocol.targetName(raw, manufacturer, type, installed)
          } catch (_: IllegalArgumentException) {
            return LocalImport("Plik niezgodny z urządzeniem lub wersja nie jest nowsza.")
          }
          temp.writeBytes(raw.copyOfRange(100, raw.size))
        }
      }
      if (temp.length() < 56) return LocalImport("Nieprawidłowy plik Zigbee OTA.")
      val head = ByteArray(56)
      java.io.DataInputStream(temp.inputStream()).use { it.readFully(head) }
      fun u16(at: Int) = (head[at].toInt() and 255) or ((head[at + 1].toInt() and 255) shl 8)
      fun u32(at: Int): Long = u16(at).toLong() or (u16(at + 2).toLong() shl 16)
      val headerLength = u16(6)
      val flags = u16(8)
      if (u32(0) != OTA_MAGIC.toLong() || u16(4) != 0x0100 ||
          headerLength < 56 || headerLength > temp.length() ||
          u32(52) != temp.length() || flags != 0)
        return LocalImport("Nieprawidłowy lub nieobsługiwany nagłówek Zigbee OTA.")
      val version = u32(14)
      val installed = device.otaQueryFileVersion
        ?: return LocalImport("Najpierw potwierdź zgodność OTA urządzenia.")
      val name = runCatching {
        context.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME),
          null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
      }.getOrNull() ?: "Własny plik OTA"
      val candidate = Candidate(if (name.endsWith(".bin", true)) name.dropLast(4).removeSuffix("_ble") + ".ota" else name, uri.toString(), version, u16(10), u16(12),
        temp.length(), "", eui, installed, "local", targetFamily = "Własny plik",
        displayVersion = runCatching { if (u16(10) == 0x1286) org.supla.android.features.localpanel.bleota.OtaProtocol.installedName(version) else null }.getOrNull(),
        identityVerified = true)
      if (!canInstall(device, candidate))
        return LocalImport("Plik niezgodny z urządzeniem lub wersja nie jest nowsza.")
      val target = File(dir, eui + "_local_" + version + ".ota")
      if (target.exists() && !target.delete()) return LocalImport("Nie można zastąpić pliku OTA.")
      if (!temp.renameTo(target)) return LocalImport("Nie można zapisać pliku OTA.")
      return LocalImport("Własny plik OTA gotowy do aktualizacji.", candidate)
    } catch (e: Exception) {
      return LocalImport("Nie udało się odczytać pliku OTA.")
    } finally {
      temp.delete()
    }
  }

  /** Prepare BLE from the same verified cache used for Zigbee and export. */
  fun prepareBle(context: Context, device: ZigbeeDevice, candidate: Candidate): BlePrepared? {
    if (!canInstall(device, candidate) || candidate.manufacturerCode != 0x1286 ||
        !(device.manufacturerName?.contains("SONOFF", true) == true ||
          device.manufacturerName?.contains("eWeLink", true) == true)) return null
    if (candidate.source !in setOf("Koenkk", "local") ||
        !candidate.eui64.matches(Regex("[0-9A-Fa-f]{16}"))) return null
    return runCatching {
      val file = File(File(context.filesDir, "zigbee_ota"),
        candidate.eui64.uppercase() + "_" + candidate.source + "_" + candidate.fileVersion + ".ota")
      require(file.isFile && file.length() == candidate.fileSize && file.length() in 64L..MAX_IMAGE_BYTES.toLong())
      val raw = file.readBytes()
      val target = org.supla.android.features.localpanel.bleota.OtaProtocol.targetName(
        raw, candidate.manufacturerCode, candidate.imageType, candidate.installedVersion)
      BlePrepared(raw, candidate.manufacturerCode, candidate.imageType, candidate.installedVersion,
        target, listOfNotNull(device.manufacturerName, device.modelId).joinToString(" "))
    }.getOrNull()
  }

  fun download(context: Context, candidate: Candidate): Download {
    val dir = File(context.filesDir, "zigbee_ota").apply {
      if (!exists() && !mkdirs()) return Download("Nie można utworzyć folderu OTA.")
    }
    val safeEui = candidate.eui64.filter { it.isLetterOrDigit() }
    if (safeEui.length != 16) return Download("Nieprawidłowy identyfikator urządzenia.")
    val target = File(dir, "${safeEui}_${candidate.source}_${candidate.fileVersion}.ota")
    val pending = File(dir, "${safeEui}_${candidate.source}_${candidate.fileVersion}.part")
    pending.delete()
    try {
      val connection = connect(candidate.url)
      try {
        if (connection.responseCode != HttpURLConnection.HTTP_OK)
          return Download("Pobieranie nie powiodło się: HTTP ${connection.responseCode}")
        var count = 0L
        connection.inputStream.use { input ->
          pending.outputStream().use { output ->
            val buffer = ByteArray(16 * 1024)
            while (true) {
              val n = input.read(buffer)
              if (n < 0) break
              count += n
              if (count > MAX_IMAGE_BYTES || count > candidate.fileSize)
                return Download("Plik przekracza rozmiar zadeklarowany w katalogu.")
              output.write(buffer, 0, n)
            }
          }
        }
        if (count != candidate.fileSize)
          return Download("Rozmiar pliku nie zgadza się z katalogiem OTA.")
        val head = ByteArray(56)
        pending.inputStream().use { input ->
          var offset = 0
          while (offset < head.size) {
            val n = input.read(head, offset, head.size - offset)
            if (n <= 0) return Download("Niepełny nagłówek Zigbee OTA.")
            offset += n
          }
        }
        fun u16(at: Int) = (head[at].toInt() and 255) or
          ((head[at + 1].toInt() and 255) shl 8)
        fun u32(at: Int): Long = u16(at).toLong() or (u16(at + 2).toLong() shl 16)
        if (u32(0) != OTA_MAGIC.toLong() ||
          u16(10) != candidate.manufacturerCode ||
          u16(12) != candidate.imageType ||
          u32(14) != candidate.fileVersion ||
          u32(52) != candidate.fileSize)
          return Download("Nagłówek Zigbee OTA nie zgadza się z katalogiem. Plik odrzucony.")
        if (u16(6) < 56 || u16(6) > candidate.fileSize)
          return Download("Nieprawidłowa długość nagłówka OTA.")
        if (target.exists() && !target.delete())
          return Download("Nie można zastąpić poprzedniego pliku OTA.")
        if (!pending.renameTo(target))
          return Download("Nie można zapisać zweryfikowanego pliku OTA.")
        return Download("Plik firmware pobrany i zweryfikowany.",
          target.absolutePath)
      } finally {
        connection.disconnect()
      }
    } catch (e: Exception) {
      return Download("Nie udało się pobrać firmware: ${e.message ?: e.javaClass.simpleName}")
    } finally {
      pending.delete()
    }
  }

  /**
   * Only stage a previously downloaded image with a matching OTA header.
   * Do not change the EFR32 executable, network settings or existing image files.
   */
  fun stageForGateway(context: Context, candidate: Candidate): Stage {
    if (candidate.source !in setOf("Koenkk", "pvvx", "local") ||
        !candidate.eui64.matches(Regex("[0-9A-Fa-f]{16}")) ||
        candidate.fileVersion <= candidate.installedVersion)
      return Stage("Nieprawidłowy obraz lub żądanie OTA.")
    val safeName = candidate.eui64.uppercase() + "_" + candidate.source +
      "_" + candidate.fileVersion + ".ota"
    val src = File(File(context.filesDir, "zigbee_ota"), safeName)
    if (!src.isFile || src.length() != candidate.fileSize)
      return Stage("Brak wcześniej pobranego i sprawdzonego pliku OTA.")
    val head = ByteArray(56)
    try {
      java.io.DataInputStream(src.inputStream()).use { it.readFully(head) }
    } catch (e: Exception) {
      return Stage("Nie można odczytać nagłówka OTA.")
    }
    fun u16(at: Int) = (head[at].toInt() and 255) or
      ((head[at + 1].toInt() and 255) shl 8)
    fun u32(at: Int): Long = u16(at).toLong() or (u16(at + 2).toLong() shl 16)
    if (u32(0) != OTA_MAGIC.toLong() || u16(10) != candidate.manufacturerCode ||
        u16(12) != candidate.imageType || u32(14) != candidate.fileVersion ||
        u32(52) != candidate.fileSize || u16(6) < 56 || u16(6) > candidate.fileSize)
      return Stage("Nagłówek OTA niezgodny z katalogiem.")
    val target = "/data/vensi/ota-files/" + candidate.eui64.uppercase() +
      "_" + candidate.fileVersion + ".zigbee"
    return try {
      val proc = ProcessBuilder("su").redirectErrorStream(true).start()
      proc.outputStream.bufferedWriter().use { writer ->
        writer.write("mkdir -p /data/vensi/ota-files\n")
        writer.write("cp '" + src.absolutePath + "' '" + target + "' && chmod 644 '" + target + "' && cmp -s '" + src.absolutePath + "' '" + target + "' && echo OTA_COPY_OK\n")
        writer.write("exit\n")
      }
      if (!proc.waitFor(20, TimeUnit.SECONDS)) {
        proc.destroyForcibly()
        return Stage("Kopiowanie OTA przekroczyło limit czasu.")
      }
      val output = proc.inputStream.bufferedReader().readText()
      if (proc.exitValue() != 0 ||
          output.lineSequence().none { it.trim() == "OTA_COPY_OK" })
        Stage("Nie udało się potwierdzić pliku OTA na tablecie.")
      else Stage("Plik w magazynie OTA, kopia potwierdzona.", true)
    } catch (e: Exception) {
      Stage("Przygotowanie OTA nie powiodło się: " +
        (e.message ?: e.javaClass.simpleName))
    }
  }

  // A single, persisted staged OTA image per Zigbee device. This is separate
  // from the firmware cache, which is not evidence that an OTA just succeeded.
  private const val PENDING_PREFS = "zigbee_ota_staged_v1"

  /** Size of this device's verified, staged OTA file (no network access). */
  fun stagedImageSize(context: Context, eui64: String): Long? {
    val p = pending(context, eui64) ?: return null
    val local = File(File(context.filesDir, "zigbee_ota"),
      p.eui64 + "_" + p.source + "_" + p.fileVersion + ".ota")
    return local.takeIf { it.isFile && it.length() > 0L }?.length()
  }

  fun pending(context: Context, eui64: String): Pending? {
    val key = eui64.uppercase()
    if (!key.matches(Regex("[0-9A-F]{16}"))) return null
    val parts = context.getSharedPreferences(PENDING_PREFS, Context.MODE_PRIVATE)
      .getString(key, null)?.split("|") ?: return null
    if (parts.size !in 3..4 || parts[0] !in setOf("Koenkk", "pvvx", "local")) return null
    val version = parts[1].toLongOrNull()?.takeIf { it in 0..0xFFFFFFFFL } ?: return null
    if (parts[2] !in setOf("0", "1")) return null
    return Pending(key, parts[0], version, parts[2] == "1",
      parts.getOrNull(3)?.toLongOrNull() ?: 0L)
  }

  fun recordStaged(context: Context, candidate: Candidate) {
    require(candidate.source in setOf("Koenkk", "pvvx", "local") &&
      candidate.eui64.matches(Regex("[0-9A-Fa-f]{16}")))
    check(context.getSharedPreferences(PENDING_PREFS, Context.MODE_PRIVATE).edit()
      .putString(candidate.eui64.uppercase(),
        candidate.source + "|" + candidate.fileVersion + "|0|0").commit())
  }

  fun recordStarted(context: Context, candidate: Candidate) {
    val old = pending(context, candidate.eui64) ?: return
    if (old.source != candidate.source || old.fileVersion != candidate.fileVersion) return
    check(context.getSharedPreferences(PENDING_PREFS, Context.MODE_PRIVATE).edit()
      .putString(old.eui64, old.source + "|" + old.fileVersion +
        "|1|" + System.currentTimeMillis()).commit())
  }

  /** Reset the retry cooldown without replacing or downloading the OTA file. */
  fun recordRetry(context: Context, pending: Pending) {
    val latest = pending(context, pending.eui64)
    check(latest != null && latest.started &&
      latest.source == pending.source && latest.fileVersion == pending.fileVersion)
    check(context.getSharedPreferences(PENDING_PREFS, Context.MODE_PRIVATE).edit()
      .putString(latest.eui64, latest.source + "|" + latest.fileVersion +
        "|1|" + System.currentTimeMillis()).commit())
  }

  /**
   * Remove ONLY the exact OTA file registered for this device, never the
   * directory, active EFR32 executable or any other device's images.
   * Do not interpret a successful rm as cancellation of an OTA transfer.
   * The reload command must be issued by the Zigbee controller afterwards.
   */
  fun removeStaged(context: Context, eui64: String,
    verifiedFirmwareVersion: Long? = null, explicitCancel: Boolean = false): Removal {
    val p = pending(context, eui64) ?: return Removal("Brak zapisanego pliku OTA.")
    // OEM EFR32 does not expose a verified transfer-active flag. Avoid manual
    // deletion during the initial OTA window; this is NOT an OTA cancellation.
    if (p.started && !explicitCancel && verifiedFirmwareVersion != p.fileVersion &&
        (p.startedAtMs <= 0L ||
          System.currentTimeMillis() - p.startedAtMs < 10 * 60_000L))
      return Removal("Nie można usuwać pliku przez pierwsze 10 minut od uruchomienia OTA.")
    val target = "/data/vensi/ota-files/" + p.eui64 + "_" +
      p.fileVersion + ".zigbee"
    val local = File(File(context.filesDir, "zigbee_ota"),
      p.eui64 + "_" + p.source + "_" + p.fileVersion + ".ota")
    return try {
      val proc = ProcessBuilder("su").redirectErrorStream(true).start()
      proc.outputStream.bufferedWriter().use { writer ->
        writer.write("rm -f '" + target + "'\n")
        writer.write("if test ! -e '" + target +
          "'; then echo OTA_FILE_REMOVED; else echo OTA_FILE_REMAINS; fi\n")
        writer.write("exit\n")
      }
      if (!proc.waitFor(20, TimeUnit.SECONDS)) {
        proc.destroyForcibly()
        return Removal("Przekroczono czas usuwania pliku OTA.")
      }
      val output = proc.inputStream.bufferedReader().readText()
      if (proc.exitValue() != 0 ||
          output.lineSequence().none { it.trim() == "OTA_FILE_REMOVED" })
        return Removal("Nie potwierdzono usunięcia pliku z magazynu EFR32.")
      if (local.exists() && !local.delete())
        return Removal("Usunięto obraz z EFR32, ale lokalna kopia pozostała.")
      val prefs = context.getSharedPreferences(PENDING_PREFS, Context.MODE_PRIVATE)
      if (!prefs.edit().remove(p.eui64).commit())
        return Removal("Plik usunięto, ale nie udało się wyczyścić zapisu OTA.")
      Removal("Usunięto plik OTA i jego kopię z aplikacji.", true)
    } catch (e: Exception) {
      Removal("Usuwanie pliku OTA nie powiodło się: " +
        (e.message ?: e.javaClass.simpleName))
    }
  }

  private fun getBytes(url: String, maxBytes: Int): ByteArray {
    val connection = connect(url)
    try {
      if (connection.responseCode != HttpURLConnection.HTTP_OK)
        error("HTTP ${connection.responseCode}")
      return connection.inputStream.use { input ->
        val output = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        while (true) {
          val n = input.read(buffer)
          if (n < 0) break
          if (output.size() + n > maxBytes) error("Przekroczony limit rozmiaru")
          output.write(buffer, 0, n)
        }
        output.toByteArray()
      }
    } finally {
      connection.disconnect()
    }
  }

  private fun connect(url: String): HttpURLConnection {
    require(url.startsWith("https://")) { "Wymagany adres HTTPS" }
    return (URL(url).openConnection() as HttpURLConnection).apply {
      connectTimeout = 12_000
      readTimeout = 20_000
      instanceFollowRedirects = false
      setRequestProperty("Accept", "application/octet-stream,application/json")
    }
  }

  private fun format(version: Long): String =
    "0x" + version.toString(16).uppercase().padStart(8, '0')
}
