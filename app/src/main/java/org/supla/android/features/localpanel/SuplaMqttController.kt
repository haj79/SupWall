package org.supla.android.features.localpanel

import android.content.Context
import android.util.Log
import io.vertx.core.json.JsonArray
import io.vertx.core.json.JsonObject
import io.vertx.mqtt.MqttClient
import io.vertx.mqtt.MqttClientOptions
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

private const val TAG = "SuplaMqttController"
private const val PREFS_NAME = "supla_mqtt_watch_config"
private const val KEY_CONFIG = "config"
private const val KEY_WATCHES = "watches"
private const val KEY_DISPLAY_WATCHES = "display_watches"
private const val CREDENTIALS_NAMESPACE = "supla_mqtt_cloud"

enum class WatchOperator(val symbol: String) { GREATER(">"), LESS("<"), EQUALS("=") }

data class SuplaMqttConfig(
  val host: String = "",
  val port: Int = 8883,
  val username: String = "",
  val password: String = "",
  val useTls: Boolean = true
)

data class SuplaWatch(
  val name: String,
  val topic: String,
  val operator: WatchOperator,
  val threshold: String
)

/** A channel value shown as plain text (e.g. a real SUPLA temperature sensor's reading) - no alarm/threshold logic. */
data class DisplayWatch(val name: String, val topic: String)

data class SuplaMqttState(
  val connected: Boolean = false,
  val config: SuplaMqttConfig = SuplaMqttConfig(),
  val watches: List<SuplaWatch> = emptyList(),
  val displayWatches: List<DisplayWatch> = emptyList(),
  val displayValues: Map<String, String> = emptyMap(),
  val lastError: String? = null
)

/**
 * Connects as a CLIENT (not a server, unlike our Zigbee/Kincony bridges) to
 * the user's own SUPLA Cloud MQTT broker (enabled from "Twoja SUPLA ->
 * Integracja -> Broker MQTT" in the web portal). Lets the user watch any
 * number of existing SUPLA channels for a simple threshold condition
 * (value >, <, or = something) and feeds a match into [AlarmController]'s
 * shared LED/notification system, tagged with the watch's own name.
 *
 * Topic format (from SUPLA's MQTT integration docs):
 *   supla/{SUID}/devices/{deviceId}/channels/{channelId}/state/{property}
 * The user copies the full topic for the property they care about
 * directly from their SUPLA panel/tool of choice - this class does not
 * attempt channel discovery.
 */
class SuplaMqttController(
  // Pro supplies its alarm callback; Lite only uses real MQTT display values.
  private val alarmReporter: ((Context, String, Boolean) -> Unit)? = null
) {

  private val _state = MutableStateFlow(SuplaMqttState())
  val state: StateFlow<SuplaMqttState> = _state.asStateFlow()

  private var client: MqttClient? = null
  private var appContext: Context? = null
  @Volatile private var shouldReconnect = false

  fun loadSavedConfig(context: Context) {
    val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    val configJson = prefs.getString(KEY_CONFIG, null)
    var legacyUsername = ""
    var legacyPassword = ""
    val baseConfig = if (configJson != null) {
      runCatching {
        val o = JsonObject(configJson)
        legacyUsername = o.getString("username", "")
        legacyPassword = o.getString("password", "")
        SuplaMqttConfig(
          host = o.getString("host", ""),
          port = o.getInteger("port", 8883),
          useTls = o.getBoolean("useTls", true)
        )
      }.getOrDefault(SuplaMqttConfig())
    } else SuplaMqttConfig()

    // Credentials are kept outside SharedPreferences plaintext and protected
    // by Android Keystore (AES/GCM). Migrate older plaintext values once.
    var secureCredentials = SecureCredentialStore.read(context, CREDENTIALS_NAMESPACE)
    if (secureCredentials == null && (legacyUsername.isNotBlank() || legacyPassword.isNotBlank())) {
      if (SecureCredentialStore.write(context, CREDENTIALS_NAMESPACE, legacyUsername, legacyPassword)) {
        secureCredentials = SecureCredentialStore.Credentials(legacyUsername, legacyPassword)

        // Remove old plaintext username/password after successful migration.
        val cleaned = JsonObject()
          .put("host", baseConfig.host)
          .put("port", baseConfig.port)
          .put("useTls", baseConfig.useTls)
        prefs.edit().putString(KEY_CONFIG, cleaned.encode()).apply()
      } else {
        // If the Keystore is temporarily unavailable, keep the legacy values
        // in memory so the connection still works. They are not rewritten.
        secureCredentials = SecureCredentialStore.Credentials(legacyUsername, legacyPassword)
      }
    }

    val config = baseConfig.copy(
      username = secureCredentials?.username.orEmpty(),
      password = secureCredentials?.password.orEmpty()
    )

    val watchesJson = prefs.getString(KEY_WATCHES, null)
    val watches = if (watchesJson != null) {
      runCatching {
        val arr = JsonArray(watchesJson)
        (0 until arr.size()).map { i ->
          val o = arr.getJsonObject(i)
          SuplaWatch(
            name = o.getString("name"),
            topic = o.getString("topic"),
            operator = WatchOperator.valueOf(o.getString("operator")),
            threshold = o.getString("threshold")
          )
        }
      }.getOrDefault(emptyList())
    } else emptyList()

    val displayWatchesJson = prefs.getString(KEY_DISPLAY_WATCHES, null)
    val displayWatches = if (displayWatchesJson != null) {
      runCatching {
        val arr = JsonArray(displayWatchesJson)
        (0 until arr.size()).map { i ->
          val o = arr.getJsonObject(i)
          DisplayWatch(name = o.getString("name"), topic = o.getString("topic"))
        }
      }.getOrDefault(emptyList())
    } else emptyList()

    _state.value = _state.value.copy(config = config, watches = if (alarmReporter != null) watches else emptyList(), displayWatches = displayWatches)
  }

  private fun persist(context: Context) {
    val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    val c = _state.value.config

    // Never save the Cloud login/password in plaintext preferences.
    if (!SecureCredentialStore.write(context, CREDENTIALS_NAMESPACE, c.username, c.password)) {
      Log.e(TAG, "Could not save SUPLA Cloud credentials in Android Keystore")
    }

    val configJson = JsonObject()
      .put("host", c.host).put("port", c.port)
      .put("useTls", c.useTls)
    val watchesJson = JsonArray(
      _state.value.watches.map {
        JsonObject().put("name", it.name).put("topic", it.topic)
          .put("operator", it.operator.name).put("threshold", it.threshold)
      }
    )
    val displayWatchesJson = JsonArray(
      _state.value.displayWatches.map {
        JsonObject().put("name", it.name).put("topic", it.topic)
      }
    )
    prefs.edit()
      .putString(KEY_CONFIG, configJson.encode())
      .putString(KEY_WATCHES, watchesJson.encode())
      .putString(KEY_DISPLAY_WATCHES, displayWatchesJson.encode())
      .apply()
  }

  fun updateConfig(context: Context, config: SuplaMqttConfig) {
    _state.value = _state.value.copy(config = config)
    persist(context)
  }

  fun addWatch(context: Context, watch: SuplaWatch) {
    if (alarmReporter == null) return
    _state.value = _state.value.copy(watches = _state.value.watches + watch)
    persist(context)
    client?.let { subscribeWatch(it, watch) }
  }

  fun updateWatch(context: Context, oldName: String, watch: SuplaWatch) {
    val current = _state.value.watches
    if (current.none { it.name == oldName }) return

    val updated = current
      .filterNot { it.name != oldName && it.name == watch.name }
      .map { if (it.name == oldName) watch else it }

    _state.value = _state.value.copy(watches = updated)
    persist(context)

    // If the visible alarm name changed, close the old active alarm entry.
    if (oldName != watch.name) {
      alarmReporter?.invoke(context, oldName, false)
    }

    // We do not need to unsubscribe the old MQTT topic: publishHandler filters
    // incoming messages against the CURRENT watch list, so old-topic messages
    // are ignored. We only need to subscribe the new/current topic.
    if (_state.value.connected) {
      client?.let { subscribeWatch(it, watch) }
    }
  }

  fun removeWatch(context: Context, name: String) {
    _state.value = _state.value.copy(watches = _state.value.watches.filterNot { it.name == name })
    persist(context)
    alarmReporter?.invoke(context, name, false)
  }

  fun addDisplayWatch(context: Context, watch: DisplayWatch) {
    _state.value = _state.value.copy(displayWatches = _state.value.displayWatches + watch)
    persist(context)
    // Subscribing before the client has actually finished connecting
    // crashes deep inside vert.x's MQTT internals (its socket is still
    // null at that point) - if we're not connected yet, skip subscribing
    // now; connect()'s own displayWatches.forEach subscribe loop already
    // covers this topic as soon as the connection does succeed.
    if (_state.value.connected) {
      runCatching { client?.subscribe(watch.topic, 1) }
        .onFailure { Log.e(TAG, "Failed to subscribe to ${watch.topic}", it) }
    }
  }

  fun removeDisplayWatch(context: Context, name: String) {
    _state.value = _state.value.copy(
      displayWatches = _state.value.displayWatches.filterNot { it.name == name },
      displayValues = _state.value.displayValues - name
    )
    persist(context)
  }

  fun connect(context: Context) {
    appContext = context.applicationContext
    shouldReconnect = true
    val config = _state.value.config
    if (config.host.isBlank()) {
      _state.value = _state.value.copy(lastError = "Podaj adres brokera")
      return
    }
    disconnect(keepRetrying = true)

    val options = MqttClientOptions().apply {
      setSsl(config.useTls)
      if (config.useTls) setHostnameVerificationAlgorithm("HTTPS") // vert.x refuses to connect over TLS at all without this explicitly set
      if (config.username.isNotBlank()) setUsername(config.username)
      if (config.password.isNotBlank()) setPassword(config.password)
    }
    val mqttClient = MqttClient.create(SharedVertx.instance, options)
    client = mqttClient

    mqttClient.publishHandler { msg ->
      if (client !== mqttClient) return@publishHandler
      val topic = msg.topicName()
      val payload = msg.payload().toString().trim()
      // Keep user MQTT payloads out of public-app diagnostic logs.
      _state.value.watches.filter { it.topic == topic }.forEach { watch ->
        evaluateWatch(watch, payload)
      }
      _state.value.displayWatches.filter { it.topic == topic }.forEach { watch ->
        _state.value = _state.value.copy(displayValues = _state.value.displayValues + (watch.name to payload))
      }
    }
    mqttClient.closeHandler {
      if (client !== mqttClient) return@closeHandler
      _state.value = _state.value.copy(connected = false, displayValues = emptyMap())
      // A close triggered by our OWN disconnect() (whether the user's or
      // the cleanup-before-reconnect one at the top of this function)
      // must NOT also schedule a reconnect - otherwise every fresh
      // connect() tears down the old client, which fires this handler,
      // which schedules ANOTHER reconnect on top of the new connection
      // that's forming, and the two keep disconnecting each other
      // forever (exactly what caused the MQTT tile to flicker red/green
      // in a loop).
      scheduleReconnect()
    }

    mqttClient.connect(config.port, config.host) { result ->
      if (client !== mqttClient) return@connect
      if (result.succeeded()) {
        Log.i(TAG, "Connected to SUPLA MQTT broker")
        _state.value = _state.value.copy(connected = true, lastError = null)
        _state.value.watches.forEach { subscribeWatch(mqttClient, it) }
        _state.value.displayWatches.forEach { mqttClient.subscribe(it.topic, 1) }
      } else {
        Log.e(TAG, "Failed to connect to SUPLA MQTT broker", result.cause())
        _state.value = _state.value.copy(connected = false, lastError = result.cause()?.message)
        scheduleReconnect()
      }
    }
  }

  /**
   * Retries the connection after a short delay, for as long as
   * [shouldReconnect] stays true (cleared only by an explicit,
   * user-initiated disconnect()) - without this, a single transient
   * failure (e.g. WiFi not fully back up yet right after the app
   * restarts, which is exactly what caused the thermometer feature to
   * silently stop working after any restart) left the connection dead
   * forever, unlike SuplaDeviceController which already retries.
   */
  private fun scheduleReconnect() {
    if (!shouldReconnect) return
    val retryClient = client
    val context = appContext ?: return
    Thread {
      runCatching { Thread.sleep(10_000) }
      if (shouldReconnect && client === retryClient && !_state.value.connected) connect(context)
    }.apply { isDaemon = true; start() }
  }

  fun disconnect(keepRetrying: Boolean = false) {
    if (!keepRetrying) shouldReconnect = false
    val previous = client
    client = null
    previous?.disconnect()
    _state.value = _state.value.copy(connected = false, displayValues = emptyMap())
  }

  private fun subscribeWatch(mqttClient: MqttClient, watch: SuplaWatch) {
    mqttClient.subscribe(watch.topic, 1)
  }

  private fun evaluateWatch(watch: SuplaWatch, payload: String) {
    val context = appContext ?: return
    val matches = runCatching {
      val payloadNum = payload.toDoubleOrNull()
      val thresholdNum = watch.threshold.toDoubleOrNull()
      when {
        payloadNum != null && thresholdNum != null -> when (watch.operator) {
          WatchOperator.GREATER -> payloadNum > thresholdNum
          WatchOperator.LESS -> payloadNum < thresholdNum
          WatchOperator.EQUALS -> payloadNum == thresholdNum
        }
        else -> watch.operator == WatchOperator.EQUALS && payload.equals(watch.threshold, ignoreCase = true)
      }
    }.getOrDefault(false)

    alarmReporter?.invoke(context, watch.name, matches)
  }
}
