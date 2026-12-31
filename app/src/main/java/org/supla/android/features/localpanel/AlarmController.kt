package org.supla.android.features.localpanel

import android.app.NotificationChannel
import android.app.NotificationManager
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Settings
import android.util.Log
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.os.Handler
import android.os.Looper
import java.util.Locale
import java.util.Calendar
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import io.netty.handler.codec.mqtt.MqttQoS
import io.vertx.mqtt.MqttServer
import io.vertx.mqtt.MqttServerOptions
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

private const val TAG = "AlarmController"
private const val LOCAL_ALARM_MQTT_PORT = 1884
private const val NOTIFICATION_CHANNEL_ID = "local_panel_alarms"
private const val SILENT_NOTIFICATION_CHANNEL_ID = "local_panel_alarms_silent"
private const val HISTORY_PREFS = "alarm_history"
private const val HISTORY_KEY = "entries"
private const val HISTORY_RETENTION_KEY = "retention_days"

enum class AlarmSource(val label: String) {
  OFFLINE("Alarm lokalny"),
  ONLINE("Alarm z Cloud")
}

data class ActiveAlarm(
  val name: String,
  val since: Long,
  val acknowledged: Boolean = false,
  val source: AlarmSource,
  val historyId: Long
)

data class AlarmHistoryEntry(
  val id: Long,
  val name: String,
  val source: AlarmSource,
  val startedAt: Long,
  val endedAt: Long? = null,
  val acknowledged: Boolean = false
)

data class AlarmBridgeState(
  val localBridgeListening: Boolean = false,
  val localBridgeEnabled: Boolean = false,
  val activeAlarms: List<ActiveAlarm> = emptyList(),
  val history: List<AlarmHistoryEntry> = emptyList(),
  val historyRetentionDays: Int = 30,
  val voiceEnabled: Boolean = false,
  val alarmSoundEnabled: Boolean = true,
  val quietHoursEnabled: Boolean = false,
  val quietHoursFrom: String = "22:00",
  val quietHoursTo: String = "07:00",
  val voiceNames: List<String> = emptyList(),
  val selectedVoiceName: String = "",
  val voiceMessages: Map<String, String> = emptyMap(),
  val ignoredAlarms: Set<String> = emptySet()
)

/**
 * Shared active-alarms list, notification system and persistent history,
 * fed by TWO independent sources:
 *
 * 1. MQTT Offline - local MQTT server on port 1884.
 * 2. MQTT Online - SuplaMqttController.
 */
class AlarmController() {

  private val _state = MutableStateFlow(AlarmBridgeState())
  val state: StateFlow<AlarmBridgeState> = _state.asStateFlow()

  private var localMqttServer: MqttServer? = null
  private var appContext: Context? = null
  private var historyLoaded = false
  private var tts: TextToSpeech? = null
  private var ttsReady = false
  @Volatile private var ttsInitInfo = "onInit not called yet"
  private val voicePrefs = "local_alarm_voice"
  private val polishLocale = Locale("pl", "PL")

  // Ignorowanie dotyczy powiadamiania, nie historii ani odbioru MQTT.
  fun setAlarmIgnored(name: String, ignored: Boolean) {
    val key = name.trim()
    if (key.isEmpty()) return
    val updated = _state.value.ignoredAlarms.toMutableSet()
    if (ignored) updated.add(key) else updated.remove(key)
    _state.value = _state.value.copy(ignoredAlarms = updated)
    if (ignored) {
      appContext?.let { context ->
        _state.value.activeAlarms.filter { it.name == key }.forEach { alarm ->
          cancelNotification(context, alarm.name, alarm.source)
        }
      }
    }
    appContext?.getSharedPreferences(voicePrefs, Context.MODE_PRIVATE)
      ?.edit()?.putStringSet("ignored_alarms", updated.toSet())?.apply()
  }

  fun setAlarmSoundEnabled(enabled: Boolean) {
    _state.value = _state.value.copy(alarmSoundEnabled = enabled)
    appContext?.getSharedPreferences(voicePrefs, Context.MODE_PRIVATE)
      ?.edit()?.putBoolean("alarm_sound_enabled", enabled)?.apply()
  }

  fun setQuietHoursEnabled(enabled: Boolean) {
    _state.value = _state.value.copy(quietHoursEnabled = enabled)
    appContext?.getSharedPreferences(voicePrefs, Context.MODE_PRIVATE)
      ?.edit()?.putBoolean("quiet_hours_enabled", enabled)?.apply()
  }

  fun setQuietHoursRange(from: String, to: String): Boolean {
    fun valid(time: String): Boolean = Regex("^(?:[01][0-9]|2[0-3]):[0-5][0-9]$").matches(time)
    if (!valid(from) || !valid(to)) return false
    _state.value = _state.value.copy(quietHoursFrom = from, quietHoursTo = to)
    appContext?.getSharedPreferences(voicePrefs, Context.MODE_PRIVATE)
      ?.edit()?.putString("quiet_hours_from", from)?.putString("quiet_hours_to", to)?.apply()
    return true
  }

  private fun isQuietHoursNow(): Boolean {
    val state = _state.value
    if (!state.quietHoursEnabled) return false
    fun minutes(time: String): Int = time.substring(0, 2).toInt() * 60 + time.substring(3, 5).toInt()
    val from = minutes(state.quietHoursFrom)
    val to = minutes(state.quietHoursTo)
    if (from == to) return false
    val now = Calendar.getInstance().let { it.get(Calendar.HOUR_OF_DAY) * 60 + it.get(Calendar.MINUTE) }
    return if (from < to) now >= from && now < to else now >= from || now < to
  }

  fun setAlarmVoiceMessage(name: String, message: String) {
    val updated = _state.value.voiceMessages.toMutableMap()
    if (message.isBlank()) updated.remove(name) else updated[name] = message
    _state.value = _state.value.copy(voiceMessages = updated)
    val json = JSONObject()
    updated.forEach { (key, value) -> json.put(key, value) }
    appContext?.getSharedPreferences(voicePrefs, Context.MODE_PRIVATE)
      ?.edit()?.putString("alarm_voice_messages", json.toString())?.apply()
  }

  fun alarmVoiceMessage(name: String): String =
    _state.value.voiceMessages[name] ?: when (name.trim().lowercase(Locale.ROOT)) {
      "test" -> "Uwaga, został włączony alarm testowy."
      "poziomwody" -> "Uwaga, alarm poziomu wody."
      else -> "Uwaga, alarm $name."
    }

  fun setVoiceEnabled(enabled: Boolean) {
    _state.value = _state.value.copy(voiceEnabled = enabled)
    appContext?.getSharedPreferences(voicePrefs, Context.MODE_PRIVATE)
      ?.edit()?.putBoolean("enabled", enabled)?.apply()
    if (!enabled) voiceHandler.post {
      pendingVoiceAlarms.clear()
      tts?.stop()
    }
  }

  fun setSelectedVoice(name: String) {
    if (name.isNotEmpty() && name !in _state.value.voiceNames) return
    _state.value = _state.value.copy(selectedVoiceName = name)
    appContext?.getSharedPreferences(voicePrefs, Context.MODE_PRIVATE)
      ?.edit()?.putString("voice", name)?.apply()
  }

  // Odsłuch wybranego głosu bez zapisywania go jako domyślnego.
  fun previewVoice(name: String) {
    voiceHandler.post {
      if (!ttsReady) {
        Log.w(TAG, "TTS preview unavailable: engine not ready")
        return@post
      }
      val engine = tts ?: return@post
      if (name.isBlank()) {
        engine.setLanguage(polishLocale)
        val defaultVoice = engine.voices.orEmpty().firstOrNull {
          it.locale.language == "pl" && !it.isNetworkConnectionRequired && it.name == engine.defaultVoice?.name
        }
        if (defaultVoice != null) engine.voice = defaultVoice
      } else {
        val candidate = engine.voices.orEmpty().firstOrNull {
          it.name == name && it.locale.language == "pl" && !it.isNetworkConnectionRequired
        } ?: return@post
        engine.voice = candidate
      }
      val result = engine.speak(
        "Uwaga, to jest próbka wybranego głosu.",
        TextToSpeech.QUEUE_ADD,
        null,
        "voice-preview-${System.currentTimeMillis()}"
      )
      Log.i(TAG, "TTS preview requested: voice=$name, result=$result")
    }
  }

  private val voiceHandler = Handler(Looper.getMainLooper())
  private val pendingVoiceAlarms = mutableListOf<Pair<String, Long>>()

  private fun initVoice(context: Context) {
    if (tts != null) return
    val prefs = context.getSharedPreferences(voicePrefs, Context.MODE_PRIVATE)
    _state.value = _state.value.copy(
      voiceEnabled = prefs.getBoolean("enabled", false),
      alarmSoundEnabled = prefs.getBoolean("alarm_sound_enabled", true),
      selectedVoiceName = prefs.getString("voice", "").orEmpty()
    )
    val pm = context.packageManager
    val services = pm.queryIntentServices(
      Intent(TextToSpeech.Engine.INTENT_ACTION_TTS_SERVICE), 0
    )
    Log.i(TAG, "TTS probe: services=${services.map { it.serviceInfo.packageName }}")
    val googleVisible = try {
      pm.getPackageInfo("com.google.android.tts", 0)
      true
    } catch (e: PackageManager.NameNotFoundException) {
      false
    }
    Log.i(TAG, "TTS probe: googleVisible=$googleVisible, " +
      "default=${Settings.Secure.getString(context.contentResolver, "tts_default_synth")}")

    // Callback TTS may run before the constructor has assigned the engine to tts.
    // Post initialization to the main looper so the assignment is complete.
    tts = TextToSpeech(context.applicationContext, { status ->
      ttsInitInfo = "onInit status=$status"
      voiceHandler.post {
        if (status != TextToSpeech.SUCCESS) {
          ttsReady = false
          pendingVoiceAlarms.clear()
          Log.w(TAG, "TTS initialization failed: $status")
        } else {
          val engine = tts
          if (engine == null) {
            Log.w(TAG, "TTS engine unavailable after initialization")
          } else {
            val languageStatus = engine.setLanguage(polishLocale)
            ttsInitInfo = "onInit status=$status, lang=$languageStatus"
            Log.i(TAG, "TTS initialized; Polish language status=$languageStatus")
            // Diagnostic only: observe speech lifecycle without changing playback.
            engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
              override fun onStart(utteranceId: String?) {
                Log.i(TAG, "TTS onStart: utterance=$utteranceId")
              }

              override fun onDone(utteranceId: String?) {
                Log.i(TAG, "TTS onDone: utterance=$utteranceId")
              }

              override fun onError(utteranceId: String?) {
                Log.e(TAG, "TTS onError: utterance=$utteranceId")
              }

              override fun onError(utteranceId: String?, errorCode: Int) {
                Log.e(TAG, "TTS onError: utterance=$utteranceId, code=$errorCode")
              }

              override fun onStop(utteranceId: String?, interrupted: Boolean) {
                Log.w(TAG, "TTS onStop: utterance=$utteranceId, interrupted=$interrupted")
              }
            })
            if (languageStatus == TextToSpeech.LANG_MISSING_DATA ||
              languageStatus == TextToSpeech.LANG_NOT_SUPPORTED
            ) {
              ttsReady = false
              pendingVoiceAlarms.clear()
              Log.w(TAG, "Polish TTS language is not installed or supported")
            } else {
              val names = engine.voices.orEmpty()
                .filter { it.locale.language == "pl" && !it.isNetworkConnectionRequired }
                .map { it.name }.sorted()
              _state.value = _state.value.copy(voiceNames = names)
              ttsReady = true
              val pending = pendingVoiceAlarms.toList()
              pendingVoiceAlarms.clear()
              pending.forEach { (alarmName, alarmId) -> speakNewAlarm(alarmName, alarmId) }
            }
          }
        }
      }
    }, "com.google.android.tts")
  }

  // The notification is silent; this player owns the audible alarm and
  // calls TTS only after playback completes (or playback fails).
  private fun playAlarmSoundThenSpeak(context: Context, name: String, historyId: Long) {
    voiceHandler.post {
      if (isQuietHoursNow() || !_state.value.alarmSoundEnabled) {
        Log.i(TAG, "ALARM SOUND SKIPPED: alarm=$historyId")
        speakNewAlarm(name, historyId)
        return@post
      }

      val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
      val soundUri = manager.getNotificationChannel(NOTIFICATION_CHANNEL_ID)?.sound
        ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
      if (soundUri == null) {
        Log.w(TAG, "ALARM SOUND URI MISSING: alarm=$historyId")
        speakNewAlarm(name, historyId)
        return@post
      }

      val player = MediaPlayer()
      var finished = false
      fun finish() {
        if (finished) return
        finished = true
        Log.i(TAG, "ALARM SOUND END: alarm=$historyId")
        runCatching { player.release() }
        Log.i(TAG, "TTS START AFTER SOUND: alarm=$historyId")
        speakNewAlarm(name, historyId)
      }

      try {
        player.setAudioAttributes(
          AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_NOTIFICATION_EVENT)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
        )
        player.setDataSource(context.applicationContext, soundUri)
        player.setOnCompletionListener { finish() }
        player.setOnErrorListener { _, what, extra ->
          Log.w(TAG, "ALARM SOUND ERROR: alarm=$historyId what=$what extra=$extra")
          finish()
          true
        }
        player.setOnPreparedListener {
          try {
            it.start()
            Log.i(TAG, "ALARM SOUND START: alarm=$historyId")
          } catch (e: Exception) {
            Log.w(TAG, "ALARM SOUND START FAILED: alarm=$historyId", e)
            finish()
          }
        }
        player.prepareAsync()
      } catch (e: Exception) {
        Log.w(TAG, "ALARM SOUND PLAYBACK FAILED: alarm=$historyId", e)
        finish()
      }
    }
  }

  private fun speakNewAlarm(name: String, historyId: Long) {
    voiceHandler.post {
      if (isQuietHoursNow()) {
        Log.d(TAG, "TTS skipped: quiet hours active")
        return@post
      }
      if (!_state.value.voiceEnabled) {
        Log.d(TAG, "TTS skipped: voice announcements disabled")
        return@post
      }
      if (!ttsReady) {
        Log.w(TAG, "TTS not ready ($ttsInitInfo, engine=${tts?.defaultEngine}); queueing alarm $historyId")
        if (tts != null && pendingVoiceAlarms.none { it.second == historyId }) {
          pendingVoiceAlarms.add(name to historyId)
        }
        return@post
      }
      val engine = tts ?: return@post
      val selected = _state.value.selectedVoiceName
      val voice = engine.voices.orEmpty().firstOrNull {
        it.name == selected && it.locale.language == "pl" && !it.isNetworkConnectionRequired
      }
      if (voice != null) engine.voice = voice else engine.setLanguage(polishLocale)
      val message = alarmVoiceMessage(name)
      Log.i(TAG, "TTS text for alarm $historyId: '$message'")
      val result = engine.speak(message, TextToSpeech.QUEUE_ADD, null, "alarm-$historyId")
      Log.i(TAG, "TTS speak requested for alarm $historyId; result=$result")
      if (result == TextToSpeech.ERROR) Log.w(TAG, "TTS speak failed for alarm $historyId")
    }
  }

  fun start(context: Context) {
    if (appContext != null) return
    appContext = context.applicationContext
    createNotificationChannel(context)
    val storedMessages = context.getSharedPreferences(voicePrefs, Context.MODE_PRIVATE)
      .getString("alarm_voice_messages", "{}") ?: "{}"
    val messages = mutableMapOf<String, String>()
    try {
      val json = JSONObject(storedMessages)
      val keys = json.keys()
      while (keys.hasNext()) {
        val key = keys.next()
        messages[key] = json.optString(key)
      }
    } catch (e: Exception) {
      Log.w(TAG, "Could not read saved TTS messages", e)
    }
    _state.value = _state.value.copy(voiceMessages = messages)
    val quietPrefs = context.getSharedPreferences(voicePrefs, Context.MODE_PRIVATE)
    _state.value = _state.value.copy(
      quietHoursEnabled = quietPrefs.getBoolean("quiet_hours_enabled", false),
      ignoredAlarms = quietPrefs.getStringSet("ignored_alarms", emptySet())?.toSet() ?: emptySet(),
      quietHoursFrom = quietPrefs.getString("quiet_hours_from", "22:00") ?: "22:00",
      quietHoursTo = quietPrefs.getString("quiet_hours_to", "07:00") ?: "07:00"
    )
    initVoice(context)

    if (!historyLoaded) {
      loadHistory(context)
      historyLoaded = true
    }

    if (quietPrefs.getBoolean("local_bridge_enabled", false)) setLocalBridgeEnabled(true)
  }

  // The original SUPLA(t) LAN MQTT receiver is opt-in in Lite to avoid
  // occupying 1884 while both tablet applications are installed.
  fun setLocalBridgeEnabled(enabled: Boolean) {
    val context = appContext ?: return
    context.getSharedPreferences(voicePrefs, Context.MODE_PRIVATE)
      .edit().putBoolean("local_bridge_enabled", enabled).apply()
    if (!enabled) {
      val server = localMqttServer
      localMqttServer = null
      server?.close()
      _state.value = _state.value.copy(localBridgeEnabled = false, localBridgeListening = false)
      return
    }
    if (localMqttServer != null) return
    _state.value = _state.value.copy(localBridgeEnabled = true, localBridgeListening = false)
    val server = MqttServer.create(
      SharedVertx.instance,
      MqttServerOptions().setPort(LOCAL_ALARM_MQTT_PORT).setAutoClientId(true)
    )
    localMqttServer = server
    server.endpointHandler { ep ->
      ep.accept(false)
      ep.publishHandler { msg ->
        val topic = msg.topicName()
        val payload = msg.payload().toString().trim()
        if (topic.startsWith("alarm/", ignoreCase = true)) {
          val name = topic.substringAfter("/").trim()
          voiceHandler.post {
            if (localMqttServer === server && name.isNotEmpty()) {
              when (payload.lowercase(Locale.ROOT)) {
                "on", "1", "true" -> setAlarmActive(context, name, AlarmSource.OFFLINE)
                "off", "0", "false" -> clearAlarm(context, name, AlarmSource.OFFLINE)
              }
            }
          }
        }
        if (msg.qosLevel() == MqttQoS.AT_LEAST_ONCE) ep.publishAcknowledge(msg.messageId())
      }
    }.listen(LOCAL_ALARM_MQTT_PORT) { result ->
      voiceHandler.post {
        if (localMqttServer !== server) {
          if (result.succeeded()) result.result().close()
        } else if (result.succeeded()) {
          _state.value = _state.value.copy(localBridgeListening = true)
        } else {
          localMqttServer = null
          _state.value = _state.value.copy(localBridgeListening = false)
          Log.e(TAG, "Failed to start local alarm bridge", result.cause())
        }
      }
    }
  }

  private fun setAlarmActive(context: Context, name: String, source: AlarmSource) {
    val current = _state.value.activeAlarms
    if (current.any { it.name == name && it.source == source }) return

    val existingOpenHistory = _state.value.history
      .filter { it.name == name && it.source == source && it.endedAt == null }
      .maxByOrNull { it.startedAt }

    val historyEntry = existingOpenHistory ?: AlarmHistoryEntry(
      id = maxOf(System.currentTimeMillis(), (_state.value.history.maxOfOrNull { it.id } ?: 0L) + 1),
      name = name,
      source = source,
      startedAt = System.currentTimeMillis()
    )

    val history = if (existingOpenHistory == null) {
      _state.value.history + historyEntry
    } else {
      _state.value.history
    }

    _state.value = _state.value.copy(
      activeAlarms = current + ActiveAlarm(
        name = name,
        since = historyEntry.startedAt,
        acknowledged = historyEntry.acknowledged,
        source = source,
        historyId = historyEntry.id
      ),
      history = history
    )
    persistHistory()

    if (name in _state.value.ignoredAlarms) {
      Log.i(TAG, "ALARM IGNORED (history retained): name=$name source=$source")
      return
    }
    showNotification(context, name, source)
    playAlarmSoundThenSpeak(context, name, historyEntry.id)
  }

  fun acknowledgeAlarm(name: String, source: AlarmSource) {
    var historyId: Long? = null

    val updated = _state.value.activeAlarms.map { alarm ->
      if (alarm.name == name && alarm.source == source) {
        historyId = alarm.historyId
        alarm.copy(acknowledged = true)
      } else {
        alarm
      }
    }

    val updatedHistory = _state.value.history.map { entry ->
      if (entry.id == historyId) entry.copy(acknowledged = true) else entry
    }

    _state.value = _state.value.copy(
      activeAlarms = updated,
      history = updatedHistory
    )
    persistHistory()
  }

  /**
   * Acknowledges an alarm directly from persistent history.
   * This is used by the home-page alarm banner after OFF has already
   * removed the alarm from activeAlarms, but the user still needs to
   * confirm that they saw it. If the same history entry is still active,
   * activeAlarms is kept in sync too.
   */
  fun acknowledgeHistoryEntry(id: Long) {
    val updatedHistory = _state.value.history.map { entry ->
      if (entry.id == id) entry.copy(acknowledged = true) else entry
    }
    val updatedActive = _state.value.activeAlarms.map { alarm ->
      if (alarm.historyId == id) alarm.copy(acknowledged = true) else alarm
    }
    _state.value = _state.value.copy(
      activeAlarms = updatedActive,
      history = updatedHistory
    )
    persistHistory()
  }

  private fun clearAlarm(context: Context, name: String, source: AlarmSource) {
    val matchingActive = _state.value.activeAlarms
      .firstOrNull { it.name == name && it.source == source }

    val remaining = _state.value.activeAlarms.filterNot {
      it.name == name && it.source == source
    }

    val now = System.currentTimeMillis()
    var changed = false

    val historyId = matchingActive?.historyId
      ?: _state.value.history
        .filter { it.name == name && it.source == source && it.endedAt == null }
        .maxByOrNull { it.startedAt }
        ?.id

    val updatedHistory = _state.value.history.map { entry ->
      if (historyId != null && entry.id == historyId && entry.endedAt == null) {
        changed = true
        entry.copy(endedAt = now)
      } else {
        entry
      }
    }

    _state.value = _state.value.copy(
      activeAlarms = remaining,
      history = updatedHistory
    )

    if (changed) {
      pruneHistory()
      persistHistory()
    }

    cancelNotification(context, name, source)
  }

  /**
   * Entry point for SuplaMqttController.
   */
  fun reportExternal(context: Context, name: String, active: Boolean) {
    voiceHandler.post {
      if (active) setAlarmActive(context.applicationContext, name, AlarmSource.ONLINE)
      else clearAlarm(context.applicationContext, name, AlarmSource.ONLINE)
    }
  }

  fun deleteHistoryEntry(id: Long) {
    _state.value = _state.value.copy(
      history = _state.value.history.filterNot { it.id == id && it.endedAt != null }
    )
    persistHistory()
  }

  fun clearHistory() {
    _state.value = _state.value.copy(history = _state.value.history.filter { it.endedAt == null })
    persistHistory()
  }

  fun setHistoryRetentionDays(days: Int) {
    if (days !in listOf(0, 1, 7, 30, 90, 180, 365)) return
    _state.value = _state.value.copy(historyRetentionDays = days)
    appContext?.getSharedPreferences(HISTORY_PREFS, Context.MODE_PRIVATE)
      ?.edit()
      ?.putInt(HISTORY_RETENTION_KEY, days)
      ?.apply()
    pruneHistory()
    persistHistory()
  }

  private fun loadHistory(context: Context) {
    val prefs = context.getSharedPreferences(HISTORY_PREFS, Context.MODE_PRIVATE)
    val retention = prefs.getInt(HISTORY_RETENTION_KEY, 30)
      .takeIf { it in listOf(0, 1, 7, 30, 90, 180, 365) } ?: 30

    val entries = mutableListOf<AlarmHistoryEntry>()
    val raw = prefs.getString(HISTORY_KEY, "[]") ?: "[]"

    runCatching {
      val array = JSONArray(raw)
      for (i in 0 until array.length()) {
        val obj = array.getJSONObject(i)
        val source = runCatching {
          AlarmSource.valueOf(obj.optString("source", AlarmSource.OFFLINE.name))
        }.getOrDefault(AlarmSource.OFFLINE)

        val endedRaw = obj.optLong("endedAt", -1L)
        entries += AlarmHistoryEntry(
          id = obj.optLong("id"),
          name = obj.optString("name"),
          source = source,
          startedAt = obj.optLong("startedAt"),
          endedAt = if (endedRaw >= 0L) endedRaw else null,
          acknowledged = obj.optBoolean("acknowledged", false)
        )
      }
    }.onFailure {
      Log.e(TAG, "Failed to load alarm history", it)
    }

    val active = entries
      .filter { it.endedAt == null }
      .map { entry ->
        ActiveAlarm(
          name = entry.name,
          since = entry.startedAt,
          acknowledged = entry.acknowledged,
          source = entry.source,
          historyId = entry.id
        )
      }

    _state.value = _state.value.copy(
      activeAlarms = active,
      history = entries,
      historyRetentionDays = retention
    )

    pruneHistory()
    persistHistory()
  }

  private fun pruneHistory() {
    val retentionDays = _state.value.historyRetentionDays

    // 0 = użytkownik nie chce przechowywać historii zakończonych alarmów.
    // Aktywne wpisy zostawiamy wewnętrznie, żeby po restarcie aplikacja nadal
    // potrafiła odtworzyć trwający alarm, przycisk Potwierdź.
    val pruned = if (retentionDays == 0) {
      _state.value.history.filter { it.endedAt == null }
    } else {
      val cutoff = System.currentTimeMillis() -
        retentionDays.toLong() * 24L * 60L * 60L * 1000L
      _state.value.history.filter { entry ->
        entry.endedAt == null || (entry.endedAt ?: entry.startedAt) >= cutoff
      }
    }

    if (pruned.size != _state.value.history.size) {
      _state.value = _state.value.copy(history = pruned)
    }
  }

  private fun persistHistory() {
    val context = appContext ?: return
    val array = JSONArray()

    _state.value.history.forEach { entry ->
      array.put(
        JSONObject()
          .put("id", entry.id)
          .put("name", entry.name)
          .put("source", entry.source.name)
          .put("startedAt", entry.startedAt)
          .put("endedAt", entry.endedAt ?: -1L)
          .put("acknowledged", entry.acknowledged)
      )
    }

    context.getSharedPreferences(HISTORY_PREFS, Context.MODE_PRIVATE)
      .edit()
      .putString(HISTORY_KEY, array.toString())
      .putInt(HISTORY_RETENTION_KEY, _state.value.historyRetentionDays)
      .apply()
  }

  private fun createNotificationChannel(context: Context) {
    val channel = NotificationChannel(
      NOTIFICATION_CHANNEL_ID,
      "Alarmy Panelu lokalnego",
      NotificationManager.IMPORTANCE_HIGH
    ).apply {
      description = "Powiadomienia o alarmach (lokalnie przez WiFi lub z chmury SUPLA)"
    }
    val manager =
      context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    manager.createNotificationChannel(channel)
    // Separate channel is required: Android does not allow changing sound on
    // an existing notification channel after it has been created.
    val silentChannel = NotificationChannel(
      SILENT_NOTIFICATION_CHANNEL_ID,
      "Alarmy Panelu lokalnego (bez dźwięku)",
      NotificationManager.IMPORTANCE_HIGH
    ).apply {
      description = "Powiadomienia alarmowe bez dźwięku"
      setSound(null, null)
      enableVibration(false)
    }
    manager.createNotificationChannel(silentChannel)
  }

  private fun notificationId(name: String, source: AlarmSource): Int =
    "${source.name}:$name".hashCode()

  private fun showNotification(context: Context, name: String, source: AlarmSource) {
    runCatching {
      val notification = NotificationCompat.Builder(
        context, SILENT_NOTIFICATION_CHANNEL_ID
      )
        .setSmallIcon(android.R.drawable.ic_dialog_alert)
        .setContentTitle("Alarm: $name")
        .setContentText("${source.label}: wykryto alarm $name")
        .setPriority(NotificationCompat.PRIORITY_HIGH)
        .setAutoCancel(false)
        .build()

      NotificationManagerCompat.from(context)
        .notify(notificationId(name, source), notification)
    }.onFailure {
      Log.e(TAG, "Failed to show notification for $name", it)
    }
  }

  private fun cancelNotification(context: Context, name: String, source: AlarmSource) {
    runCatching {
      NotificationManagerCompat.from(context).cancel(notificationId(name, source))
    }
  }
}
