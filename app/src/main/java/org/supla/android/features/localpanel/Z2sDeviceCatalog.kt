package org.supla.android.features.localpanel

import android.content.Context
import android.content.SharedPreferences
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Read-only device identification catalog generated from the latest stable Z2S release.
 * It never modifies the Zigbee network, pairing, firmware, or SUPLA channels.
 */
internal object Z2sDeviceCatalog {
  private const val PREFS = "suplat_z2s_device_catalog_v1"
  private const val LEGACY_SOURCE =
    "https://raw.githubusercontent.com/lsroka76/Z2S_Library/main/supported-devices.md"
  private const val RELEASE_API = "https://api.github.com/repos/lsroka76/Z2S_Library/releases/latest"
  private const val RAW_BASE = "https://raw.githubusercontent.com/lsroka76/Z2S_Library/"
  private const val SOURCE_PATH = "src/z2s_devices_database.h"
  private const val VERSION_PATH = "examples/Z2S_Gateway/z2s_version_info.h"
  private const val ENTRIES_KEY = "release_entries_json"
  private const val PROFILES_KEY = "release_profile_source_v1"
  private var lastProfileSource: String? = null
  private var profiles: Map<Pair<String, String>, Z2sProfileParser.Profile> = emptyMap()
  private const val NOTICE_ID = "automatic_notice_id"
  private const val NOTICE_TEXT = "automatic_notice_text"
  private val refreshMutex = Mutex()
  private const val WORK = "suplat_z2s_catalog_weekly"
  private const val MAX_BYTES = 1_500_000
  private const val WEEK_MS = 7L * 24L * 60L * 60L * 1000L

  data class Entry(val model: String, val manufacturer: String, val driver: String)
  data class Info(
    val version: String,
    val count: Int,
    val updatedAt: Long,
    val source: String = LEGACY_SOURCE,
    val checkedAt: Long = updatedAt,
    val changed: Boolean = false
  )

  private fun prefs(context: Context) =
    context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

  data class AutomaticNotice(val id: Long, val message: String)

  private fun pendingNotice(p: SharedPreferences): AutomaticNotice? =
    p.getString(NOTICE_TEXT, null)?.let { text ->
      // A pending notice from the previous APK may still contain the old version.
      val message = if (" → " in text) "Baza Z2S zaktualizowana automatycznie: " + text.substringAfterLast(" → ") else text
      AutomaticNotice(p.getLong(NOTICE_ID, 0L), message)
    }

  fun automaticNotices(context: Context) = callbackFlow<AutomaticNotice?> {
    val p = prefs(context)
    val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
      if (key == NOTICE_TEXT || key == NOTICE_ID) trySend(pendingNotice(p))
    }
    p.registerOnSharedPreferenceChangeListener(listener)
    trySend(pendingNotice(p))
    awaitClose { p.unregisterOnSharedPreferenceChangeListener(listener) }
  }.distinctUntilChanged()

  suspend fun acknowledgeNotice(context: Context, notice: AutomaticNotice) = withContext(Dispatchers.IO) {
    refreshMutex.withLock {
      val p = prefs(context)
      if (pendingNotice(p) == notice) p.edit().remove(NOTICE_ID).remove(NOTICE_TEXT).commit()
      Unit
    }
  }

  fun info(context: Context): Info? {
    val p = prefs(context)
    val version = p.getString("version", null) ?: return null
    val updatedAt = p.getLong("updated_at", 0L)
    return Info(
      version = version,
      count = p.getInt("count", 0),
      updatedAt = updatedAt,
      source = p.getString("source", LEGACY_SOURCE) ?: LEGACY_SOURCE,
      checkedAt = p.getLong("checked_at", updatedAt)
    )
  }

  fun entries(context: Context): List<Entry> {
    val p = prefs(context)
    val raw = p.getString(ENTRIES_KEY, null)
    if (raw != null) {
      val decoded = runCatching {
        val array = JSONArray(raw)
        List(array.length()) { i ->
          val row = array.getJSONArray(i)
          Entry(row.getString(0), row.getString(1), row.getString(2))
        }.also { require(it.size >= 100 && it.size == p.getInt("count", 0)) }
      }.getOrNull()
      if (decoded != null) return decoded
    }
    // Existing installations keep their last-good Markdown catalog until migration succeeds.
    return parse(p.getString("markdown", "").orEmpty()).second
  }

  fun find(context: Context, model: String, manufacturer: String): Entry? {
    val devices = entries(context)
    return devices.firstOrNull { it.model == model && it.manufacturer == manufacturer }
      ?: devices.firstOrNull { it.model.trim() == model.trim() && it.manufacturer.trim() == manufacturer.trim() }
  }

  fun scheduleWeekly(context: Context) {
    val request = PeriodicWorkRequestBuilder<Z2sCatalogUpdateWorker>(7, TimeUnit.DAYS).build()
    WorkManager.getInstance(context.applicationContext)
      .enqueueUniquePeriodicWork(WORK, ExistingPeriodicWorkPolicy.KEEP, request)
  }

  /** Profile lookup is local: no network or executable code during pairing. */
  @Synchronized fun profile(context: Context, model: String, manufacturer: String): Z2sProfileParser.Profile? {
    val source = prefs(context).getString(PROFILES_KEY, null) ?: return null
    if (lastProfileSource != source) {
      profiles = runCatching { Z2sProfileParser.parse(source) }.getOrDefault(emptyMap())
      lastProfileSource = source
    }
    return profiles[model to manufacturer] ?: profiles[model.trim() to manufacturer.trim()]
  }

  fun requestRefreshIfDue(context: Context) {
    if (!due(context)) return
    WorkManager.getInstance(context.applicationContext)
      .enqueueUniqueWork("suplat_zigbee_profile_refresh", ExistingWorkPolicy.KEEP,
        OneTimeWorkRequestBuilder<Z2sCatalogUpdateWorker>().build())
  }

  fun due(context: Context): Boolean {
    if (!prefs(context).contains(PROFILES_KEY)) return true
    val info = info(context) ?: return true
    if (!info.source.endsWith("/" + SOURCE_PATH)) return true
    return System.currentTimeMillis() - info.checkedAt >= WEEK_MS
  }

  private fun getText(url: String, accept: String = "text/plain", maxBytes: Int = MAX_BYTES): String {
    val connection = (URL(url).openConnection() as HttpURLConnection).apply {
      connectTimeout = 12_000
      readTimeout = 15_000
      instanceFollowRedirects = true
      setRequestProperty("Accept", accept)
      setRequestProperty("User-Agent", "SuplaT-Z2S-catalog")
    }
    try {
      check(connection.responseCode == HttpURLConnection.HTTP_OK) { "HTTP " + connection.responseCode }
      return connection.inputStream.use { stream ->
        val output = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        while (true) {
          val n = stream.read(buffer)
          if (n < 0) break
          require(output.size() + n <= maxBytes) { "Baza Z2S jest zbyt duża" }
          output.write(buffer, 0, n)
        }
        output.toString(Charsets.UTF_8.name())
      }
    } finally { connection.disconnect() }
  }

  /** Resolve the stable release, read its two source files, and atomically cache only validated data. */
  suspend fun refresh(context: Context, automatic: Boolean = false): Result<Info> = withContext(Dispatchers.IO) {
    refreshMutex.withLock {
      runCatching {
        val release = JSONObject(getText(RELEASE_API, "application/vnd.github+json"))
        require(!release.optBoolean("draft") && !release.optBoolean("prerelease")) { "Wydanie Z2S nie jest stabilne." }
        val tag = release.optString("tag_name")
        require(tag.matches(Regex("""v[0-9]+\.[0-9]+\.[0-9]+"""))) { "Nieznany format wydania Z2S." }
        val base = RAW_BASE + tag + "/"
        val source = base + SOURCE_PATH
        val version = Z2sCatalogParser.version(getText(base + VERSION_PATH), tag)
        val header = getText(source)
        val parsedProfiles = Z2sProfileParser.parse(header)
        require(parsedProfiles.size >= 100) { "Niepełna baza profili Z2S" }
        val devices = Z2sCatalogParser.parse(header)
          .sortedWith(compareBy({ it.model.lowercase(java.util.Locale.ROOT) },
            { it.manufacturer.lowercase(java.util.Locale.ROOT) }, { it.driver }))
        require(devices.size >= 100) { "Nieprawidłowy format bazy Z2S" }
        val encoded = JSONArray().apply {
          devices.forEach { row ->
            put(JSONArray().put(row.model).put(row.manufacturer).put(row.driver))
          }
        }.toString()
        // The supplementary index may be temporarily unavailable; keep the
        // previous copy without discarding a good Z2S refresh.
        val features = runCatching { Z2mDeviceCatalog.parse(getText(Z2mDeviceCatalog.SOURCE, maxBytes = 8_000_000)) }.getOrNull()
        val now = System.currentTimeMillis()
        val old = prefs(context)
        val changed = (features != null && features != old.getString(Z2mDeviceCatalog.KEY, null)) ||
          old.getString(PROFILES_KEY, null) != header || old.getString(ENTRIES_KEY, null) != encoded ||
          old.getString("version", null) != version || old.getString("source", null) != source
        val updatedAt = if (changed) now else old.getLong("updated_at", now)
        val editor = old.edit().putLong("checked_at", now)
        if (features != null) editor.putString(Z2mDeviceCatalog.KEY, features)
        if (changed) {
          editor.putString(ENTRIES_KEY, encoded).putString(PROFILES_KEY, header)
            .putString("version", version)
            .putString("source", source)
            .putInt("count", devices.size)
            .putLong("updated_at", updatedAt)
          if (automatic) {
            editor.putLong(NOTICE_ID, now)
              .putString(NOTICE_TEXT, "Baza Z2S zaktualizowana automatycznie: $version")
          }
        }
        check(editor.commit()) { "Nie udało się zapisać bazy Z2S" }
        Info(version, devices.size, updatedAt, source, checkedAt = now, changed = changed)
      }
    }
  }

  private fun parse(markdown: String): Pair<String, List<Entry>> {
    val version = Regex("Z2S-[^*\\n:]+").find(markdown)?.value?.trim().orEmpty()
    val result = mutableListOf<Entry>()
    markdown.lineSequence().forEach { line ->
      if (!line.startsWith("|")) return@forEach
      val cells = line.trim().trim('|').split('|').map {
        it.trim().trim('`').replace("*(empty)*", "").trim()
      }
      if (cells.size < 3 || cells[0] == "Model ID" ||
          cells[1] == "Manufacturer name" || cells[2] == "---") return@forEach
      if (cells[2].isBlank() || cells[2].contains("---")) return@forEach
      result += Entry(cells[0], cells[1], cells[2])
    }
    return version to result
  }
}

/** Weekly best-effort refresh. Failure retains the last valid cached database. */
internal class Z2sCatalogUpdateWorker(
  context: Context,
  params: WorkerParameters
) : CoroutineWorker(context, params) {
  override suspend fun doWork(): Result =
    if (Z2sDeviceCatalog.refresh(applicationContext, automatic = true).isSuccess) Result.success()
    else Result.retry()
}
