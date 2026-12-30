package org.supla.android.features.localpanel

import android.content.Context
import kotlin.math.roundToInt
import android.util.Log
import io.netty.handler.codec.mqtt.MqttQoS
import io.netty.handler.codec.mqtt.MqttConnectReturnCode
import io.vertx.core.Vertx
import io.vertx.core.buffer.Buffer
import io.vertx.core.json.JsonArray
import io.vertx.core.json.JsonObject
import io.vertx.mqtt.MqttEndpoint
import io.vertx.mqtt.MqttServer
import io.vertx.mqtt.MqttServerOptions
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.supla.android.data.source.remote.hvac.SuplaHvacMode
import org.supla.android.data.source.remote.hvac.SuplaHvacThermometerType

private const val TAG = "ZigbeeController"
private const val MAX_LOG_LINES = 300
private const val MAX_DEVICE_LOG_LINES = 100
private const val MAX_DEVICES = 10
private const val ZIGBEE_PREFS_NAME = "zigbee_mode"
private const val ZIGBEE_IDENTITY_PREFS = "zigbee_device_identity_v1"
private const val ZIGBEE_FIRMWARE_PREFS = "zigbee_firmware_versions_v1"
private const val ZIGBEE_EVENT_MODE_PREFS = "zigbee_event_mode_v1"
private const val ZIGBEE_LAST_MEASUREMENTS_PREFS = "zigbee_last_measurements_v1"
private const val EVENT_MODE_RETRY_MS = 180_000L
private const val DEVICE_PROBE_PERIOD_MS = 5_000L
private const val MQTT_GATEWAY_WATCHDOG_MS = 10_000L
private const val MQTT_GATEWAY_SILENCE_MS = 90_000L
private const val MQTT_GATEWAY_BUSY_SILENCE_MS = 180_000L
private const val DEVICE_PROBE_TIMEOUT_MS = 10_000L
private const val DEVICE_PROBE_DEFAULT_INTERVAL_SECONDS = 330
private const val DEVICE_PROBE_FAILURE_LIMIT = 3
private const val OFFLINE_PROBE_FIRST_MS = 180_000L
private const val OFFLINE_PROBE_SECOND_MS = 600_000L
private const val OFFLINE_PROBE_REPEAT_MS = 1_800_000L
private const val REPORT_GRACE_MS = 330_000L
private const val BACKGROUND_READ_QUEUE_LIMIT = 64
private const val BACKGROUND_READ_EXPIRY_MS = 120_000L
private const val BACKGROUND_READ_PAUSE_MS = 30_000L
private const val ZIGBEE_MONITOR_PREFS = "suplat_zigbee_monitor_v1"

/** Standard ZCL cluster id for On/Off (0x0006), used to detect controllable devices. */
private const val CLUSTER_ON_OFF = "0x0006"

enum class ZigbeeMode { COORDINATOR, ROUTER }

/**
 * A paired device. [canToggle] is true only if the device exposes On/Off
 * as a server ("In") cluster - meaning it accepts on/off commands (a bulb,
 * a plug). Devices that only expose On/Off as a client ("Out") cluster are
 * remotes/buttons: they send commands to control other devices, and can't
 * themselves be turned on/off from here.
 */
data class ZigbeeMonitorSettings(
  val batteryPowered: Boolean,
  val intervalMinutes: Int,
  val missedAttempts: Int,
  val intervalSeconds: Int = DEVICE_PROBE_DEFAULT_INTERVAL_SECONDS
)

data class ThermostatRequest(val value: Int, val token: Long, val sent: Boolean = false)

data class ZigbeeDevice(
  val eui64: String,
  val on: Boolean = false,
  /** Last actual On/Off attribute, separate from optimistic local controls. */
  val confirmedOn: Boolean? = null,
  val canToggle: Boolean = false,
  val brightnessPercent: Int? = null,
  val colorTemperatureMired: Int? = null,
  val colorX: Int? = null,
  val colorY: Int? = null,
  val colorHue: Int? = null,
  val colorSaturation: Int? = null,
  /** ZCL ColorCapabilities bitmask: Hue/Sat=1, XY=8, CCT=16. */
  val colorCapabilities: Int? = null,
  /** Most recently selected RGB color, shared by local tile and SUPLA Cloud. */
  val selectedRgb: Int? = null,
  /** True when RGB color is selected, false when controlling CCT white. */
  val rgbMode: Boolean = false,
  /** null = not confirmed yet, true = device responded, false = repeated probe failures. */
  val reachable: Boolean? = null,
  val lastSeenAtMs: Long? = null,
  /** Reported by the actual Zigbee Basic / OTA clusters, not guessed from model name. */
  val firmwareBuildId: String? = null,
  val firmwareFileVersion: Long? = null,
  val otaUpgradeCluster: Boolean = false,
  /** Only accepted from a complete, validated Query Next Image Request frame. */
  val otaManufacturerCode: Int? = null,
  val otaImageType: Int? = null,
  val otaQueryFileVersion: Long? = null,
  val otaQueryStatus: String = "Nie przechwycono kompletnego zapytania OTA",
  val otaPendingVersion: Long? = null,
  val otaCleanupStatus: String? = null,
  val otaSuccessVersion: String? = null,
  val otaPreviousVersion: String? = null,
  /** Largest requested image byte offset; requests are not proof of delivery. */
  val otaRequestedOffset: Long? = null,
  val otaImageSize: Long? = null,
  val otaBytesSent: Long? = null,
  val otaLastBlockAtMs: Long? = null,
  val otaRateBytesPerSecond: Double? = null,
  val otaLastOffsetAtMs: Long? = null,
  val otaUpgradeEndAtMs: Long? = null,
  val firmwareCheckStatus: String = "Nie sprawdzono",
  val modelId: String? = null,
  val manufacturerName: String? = null,
  val z2sDriver: String? = null,
  val kind: String = "unknown",
  val clusterSummary: String = "",
  val nodeId: String? = null,
  val endpointId: Int = 1,
  /** Each Zigbee endpoint has its own clusters; never let Green Power overwrite the light. */
  val endpointClusters: Map<Int, String> = emptyMap(),
  /** Passive reports, never an optimistic command or a cached value from another endpoint. */
  val tileChannelStates: Map<Int, Boolean> = emptyMap(),
  val diagnosticEvents: List<String> = emptyList(),
  val identityReadStatus: String = "Nie rozpoczęto",
  val capabilityPlan: String = "Nieznane funkcje",
  val lastZigbeeSignal: String? = null,
  val zigbeeSignalCount: Int = 0,
  val batteryPercent: Int? = null,
  val signalPercent: Int? = null,
  /** Zigbee standard measured values; 0x8000/0xFFFF are not valid readings. */
  val temperatureCelsius: Double? = null,
  val humidityPercent: Double? = null,
  val lastHumidityReportAtMs: Long? = null,
  val contactOpen: Boolean? = null,
  val thermostatSetpointCenti: Int? = null,
  val thermostatSystemMode: Int? = null,
  val thermostatLastSetpointCenti: Int? = null,
  val thermostatLastSystemMode: Int? = null,
  val thermostatScheduleActive: Boolean = false,
  val thermostatScheduleOverride: Boolean = false,
  val thermostatSwitchToManual: Boolean = true,
  val thermostatChildLock: Boolean? = null,
  val thermostatSensorSelect: Int? = null,
  val thermostatExternalCenti: Int? = null,
  val thermostatHeating: Boolean? = null,
  val thermostatHeatingReadAtMs: Long? = null,
  val thermostatWriteStatus: String? = null,
  val thermostatPending: Map<Int, ThermostatRequest> = emptyMap(),
  val lastClimateReportAtMs: Long? = null,
  val relaySettings: Map<String, Int> = emptyMap(),
  val z2sEnergyProfile: String? = null,
  val z2mFeatures: Set<String> = emptySet(),
  val plugMeasurements: Map<Int, Long> = emptyMap(),
  /** Standard metering cluster 0x0702: total counter, multiplier, divisor. */
  val plugMetering: Map<Int, Long> = emptyMap(),
  /** Monotonic receive timestamps; never present cached measurements as fresh. */
  val plugMeasurementTimes: Map<Int, Long> = emptyMap(),
  val plugSettings: Map<String, Int> = emptyMap(),
  val plugThresholds: Map<Int, Long>? = null,
  val plugThresholdStatus: String = "Nie odczytano progów",
  /** Latest lifecycle state from an OEM devices snapshot or DEVICE_LEFT event. */
  val deviceTableState: Int? = null,
  val hvacModeReportAtMs: Long? = null,
  val hvacSetpointReportAtMs: Long? = null,
  val hvacRelayReportAtMs: Long? = null,
  val thermostatCalibrationStatus: Int? = null,
  val thermostatCalibrationUntilElapsedMs: Long = 0L,
  val thermostatPidMode: Int? = null,
  val hvacContactReportAtMs: Long? = null,
  val thermostatNativeHysteresis: Int? = null,
  val thermostatAutoWindow: ZigbeeTrvAutoWindowState = ZigbeeTrvAutoWindowState.UNKNOWN,
  val thermostatAbsoluteMin: Int? = null,
  val thermostatAbsoluteMax: Int? = null,
  val thermostatConfiguredMin: Int? = null,
  val thermostatConfiguredMax: Int? = null,
  val thermostatValveOpeningPercent: Int? = null
) {
  internal val thermostatPidProfile: ZigbeeThermostatPidProfile?
    get() = ZigbeeThermostatPidProfile.forDevice(manufacturerName, modelId)

  val thermostatPidEnabled: Boolean?
    get() = thermostatPidProfile?.decode(thermostatPidMode)

  val isTrvGen2: Boolean get() = manufacturerName.equals("SONOFF", true) &&
    modelId?.trim()?.equals("TRV-ZBT", true) == true

  val isThermostat: Boolean get() = DeviceCapabilityEngine.hasServerCluster(this, "0x0201")
  internal val isTrvGen1: Boolean get() = manufacturerName?.trim().equals("SONOFF", true) &&
    modelId?.trim().equals("TRVZB", true)
  internal val supportsSonoffHysteresis: Boolean get() = (isTrvGen1 || isTrvGen2) &&
    DeviceCapabilityEngine.hasServerCluster(this, "0xFC11")
  internal val heatRange: ZigbeeThermostatRange? get() =
    ZigbeeThermostatRange.resolve(manufacturerName, modelId, thermostatAbsoluteMin,
      thermostatAbsoluteMax, thermostatConfiguredMin, thermostatConfiguredMax)

  /** Unknown thermostats must demonstrate a heating setpoint before exposing heating control. */
  internal val supportsHeating: Boolean get() = isThermostat &&
    (isTrvGen2 || isTrvGen1 || thermostatSetpointCenti != null || thermostatLastSetpointCenti != null)

  /** Selecting a logical main thermometer is a SUPLA feature. In cooling
   * the tablet uses its reading directly; native heating needs a verified
   * radio adapter to feed that temperature into the valve's own regulator. */
  internal val supportsSonoffExternalThermometer: Boolean get() = (isTrvGen1 || isTrvGen2) &&
    DeviceCapabilityEngine.hasServerCluster(this, "0xFC11")

  internal fun supportsExternalMainThermometer(subfunction: SuplaHvacProtocol.Subfunction): Boolean =
    isThermostat && (subfunction == SuplaHvacProtocol.Subfunction.COOL ||
      supportsSonoffExternalThermometer)

  val isTrvWindowSensor: Boolean get() = DeviceCapabilityEngine.isIasContact(this)
  val isTrvTemperatureSensor: Boolean get() = !isThermostat &&
    (endpointClusters[endpointId] ?: clusterSummary).contains("0x0402", true)
}

data class RouterNeighbor(
  val eui64: String,
  val nodeId: String,
  val lqi: Int,
  val bitFields: String,
  val relationship: Int
) {
  val isChild: Boolean get() = relationship == 1 || relationship == 4
}

data class AutoBindProgress(val eui: String, val stage: String, val detail: String = "",
  val finished: Boolean = false, val successful: Boolean = false)

data class ZigbeeState(
  val gatewayConnected: Boolean = false,
  val networkUp: Boolean = false,
  val networkPanId: String? = null,
  val networkExtendedPanId: String? = null,
  val radioChannel: Int? = null,
  val radioTxPower: Int? = null,
  val radioChannelUpdatedAt: Long = 0,
  /** Present only once the router binary has actually gotten a response from the physical EFR32 chip over UART - a distinct signal from gatewayConnected (which only proves the MQTT link to the binary itself, not the chip behind it). */
  val ncpStackVersion: String? = null,
  /** When [ncpStackVersion] was last (re)confirmed - without this, a stale value from before a UART failure could keep showing green forever. */
  val ncpStackVersionUpdatedAt: Long? = null,
  val mode: ZigbeeMode? = null,
  val devices: List<ZigbeeDevice> = emptyList(),
  val log: List<String> = emptyList(),
  val pairingEndTimeMs: Long? = null,
  val pairingEarlyEndTimeMs: Long? = null,
  val justJoinedEui64: String? = null,
  val autoBindProgress: List<AutoBindProgress> = emptyList(),
  /** Set right after sending the router-join command, cleared once a heartbeat confirms networkUp - lets us tell a real success from just having asked. */
  val pendingRouterJoinSince: Long? = null,
  /** Same idea as [pendingRouterJoinSince], but for Coordinator network creation. */
  val pendingCoordinatorStartSince: Long? = null,
  /** Purely local, user-given label for the current network - Zigbee has no native "network name" the way WiFi has an SSID. */
  val networkName: String? = null,
  val routerNeighbors: List<RouterNeighbor> = emptyList(),
  val routerLqiLoading: Boolean = false,
  val routerRoutesLoading: Boolean = false,
  val routerRouteSummary: String? = null
)

/**
 * Runs a local MQTT server (port 1883) that the panel's built-in Zigbee
 * coordinator module connects to as a client - this is how Zigbee is wired
 * up in the manufacturer's factory app (com.elc.smt_test.ZigbeeActivity):
 * the app is the MQTT *server*, the coordinator firmware is the client,
 * and they exchange EmberZNet CLI-style text commands as JSON over MQTT
 * topics `gw/{gatewayId}/commands` (app -> coordinator) and
 * `gw/{gatewayId}/devices` (coordinator -> app).
 *
 * Ported/adapted from the decompiled factory app - not from official
 * documentation, since none exists for this part.
 *
 * IMPORTANT: the module keeps its network state (formed or joined) in its
 * own non-volatile memory, independent of this app or the tablet rebooting.
 * A heartbeat with `networkUp:true` on first connect means it is already
 * on a network from a previous session - call [leaveNetwork] before
 * picking a different mode, or network-steering/network-creator may be
 * ignored.
 */
internal data class ZigbeeActionEvent(val eui64: String, val action: Int)

private const val ZIGBEE_AT_SINGLE = 1 shl 11
private const val ZIGBEE_AT_DOUBLE = 1 shl 12
private const val ZIGBEE_AT_HOLD = 1 shl 10
private const val ZIGBEE_AT_RIGHT = 1 shl 14
private const val ZIGBEE_AT_LEFT = 1 shl 15

internal interface ZigbeeHvacHardware {
  fun readHvacRelay(index: Int): Boolean?
  fun setHvacRelay(index: Int, on: Boolean): Boolean
}

data class ZigbeeBrokerStatus(val running: Boolean = false, val starting: Boolean = false, val error: String? = null)

class ZigbeeController {

  private val _brokerStatus = MutableStateFlow(ZigbeeBrokerStatus())
  val brokerStatus = _brokerStatus.asStateFlow()


  private val _state = MutableStateFlow(ZigbeeState())
  val state: StateFlow<ZigbeeState> = _state.asStateFlow()

  /** Contact reports have a single independent source of truth. A device-table
   * snapshot or a concurrent thermostat/diagnostic update cannot roll them back. */
  internal data class ContactReading(val open: Boolean, val receivedAtMs: Long?)
  private val _contactReadings = MutableStateFlow<Map<String, ContactReading>>(emptyMap())
  internal val contactReadings = _contactReadings.asStateFlow()

  internal fun contactReading(device: ZigbeeDevice?,
    readings: Map<String, ContactReading> = _contactReadings.value): ContactReading? {
    if (device == null) return null
    // A verified, received report survives temporary catalogue reloading.
    return readings[device.eui64.uppercase()]
      ?: device.takeIf { it.isTrvWindowSensor }?.contactOpen?.let { ContactReading(it, device.hvacContactReportAtMs) }
  }

  internal fun visibleContactState(device: ZigbeeDevice?,
    readings: Map<String, ContactReading> = _contactReadings.value): Boolean? =
    contactReading(device, readings)?.open?.takeIf { deviceAvailability(device) == true }

  data class RemovalStatus(val pending: Boolean, val token: Long, val message: String)
  private val _removals = MutableStateFlow<Map<String, RemovalStatus>>(emptyMap())
  val removals = _removals.asStateFlow()
  private val missingSnapshots = java.util.concurrent.ConcurrentHashMap<String, Int>()
  private val removalSequence = java.util.concurrent.atomic.AtomicLong()
  private fun updateRemoval(key: String, status: RemovalStatus?) {
    _removals.update { if (status == null) it - key else it + (key to status) }
  }

  private fun isDeviceRemovalBlocked(device: ZigbeeDevice): Boolean =
    ZigbeeTableState.blocksCommunication(device.deviceTableState,
      _removals.value[device.eui64.uppercase()]?.pending == true)

  @Volatile private var started = false
  private var mqttServer: MqttServer? = null
  @Volatile private var endpoint: MqttEndpoint? = null
  @Volatile private var gatewayId: String? = null
  private data class BackgroundRead(
    val eui: String, val commands: JsonArray, val queuedAt: Long,
    val allowOffline: Boolean, val urgent: Boolean, val onSent: (() -> Unit)?
  )
  private class GatewaySession(val endpoint: MqttEndpoint, val id: String, val context: io.vertx.core.Context) {
    var lastReceivedAt = android.os.SystemClock.elapsedRealtime()
    var watchdog: Long? = null
    var initialRefreshScheduled = false
    // Session-local; accessed only on this endpoint's event loop.
    val backgroundReads = LinkedHashMap<String, BackgroundRead>()
    var backgroundPausedUntil = android.os.SystemClock.elapsedRealtime() + 10_000L
    var nextBackgroundReadAt = 0L
    var nextDeviceMonitorAt = 0L
    val backgroundTargetPause = mutableMapOf<String, Long>()
  }
  @Volatile private var gatewaySession: GatewaySession? = null
  private var appContext: Context? = null
  internal val gatewayStageStatus = MutableStateFlow<ZigbeeGatewayOperations.Status?>(null)
  internal val gatewayLastScan = MutableStateFlow<Map<Int, Int>>(emptyMap())
  @Volatile private var gatewayMaintenance = false
  internal val gatewayEui64: String? get() = gatewayId

  @Synchronized
  internal fun beginGatewayMaintenance(): Boolean {
    val s = _state.value
    if (gatewayMaintenance || s.pairingEndTimeMs != null || s.pendingRouterJoinSince != null ||
      s.pendingCoordinatorStartSince != null || s.autoBindProgress.any { !it.finished } ||
      s.devices.any { d -> d.otaPendingVersion != null ||
        appContext?.let { ZigbeeOtaCatalog.pending(it, d.eui64)?.started } == true }) return false
    gatewayMaintenance = true
    return true
  }

  @Synchronized
  internal fun endGatewayMaintenance() { gatewayMaintenance = false }

  internal fun sendStage11Command(command: String): Boolean {
    if (!gatewayMaintenance || !_state.value.gatewayConnected || endpoint == null || gatewayId == null) return false
    publishCommand(command, 100)
    return true
  }
  private var otaLogTimer: Long? = null
  private var otaLogProcess: Process? = null
  private var otaLogGeneration = 0L
  private var otaLogStarting = false
  private var otaLogRetryAt = 0L
  private val otaMqttOffsetAt = mutableMapOf<String, Long>()
  private data class OtaRateSample(val at: Long, val offset: Long)
  private val otaRateSamples = mutableMapOf<String, java.util.ArrayDeque<OtaRateSample>>()
  private val otaRatePublishedAt = mutableMapOf<String, Long>()
  private data class OtaProbe(val session: Long, val anchor: Long, val attempt: Int, val at: Long)
  private val otaProbes = mutableMapOf<String, OtaProbe>()
  private val otaSessionSeenAt = mutableMapOf<String, Pair<Long, Long>>()
  private val otaNativeRx = Regex("""^T[0-9A-Fa-f]+:RX len \d+, ep [0-9A-Fa-f]+, clus 0x0019 .* FC ([0-9A-Fa-f]{2}) seq [0-9A-Fa-f]{2} cmd (03|04|06) payload\[([0-9A-Fa-f ]+)\]\s*$""")
  private val otaNativeSender = Regex("""^emAfPluginCommandRelayPreCommandReceivedCallback mac \d+: ([0-9A-Fa-f]{16}) ret: \d+\s*$""")
  // Identity interview is triggered once by devicejoined, never by reconnect.
  private val identityInterviews = mutableSetOf<String>()
  private val snapshotIdentityAttempts = mutableSetOf<String>()
  private val pendingIdentityReads = mutableMapOf<String, Long>()
  private val lastEventModeAttemptAt = mutableMapOf<String, Long>()
  private val lastBatteryReadAttemptAt = mutableMapOf<String, Long>()
  private val deviceProbePendingAt = mutableMapOf<String, Long>()
  private val deviceProbeFailures = mutableMapOf<String, Int>()
  private data class OfflineProbeRetry(val attempts: Int, val anchor: Long)
  private val offlineProbeRetries = mutableMapOf<String, OfflineProbeRetry>()
  private val deviceProbeLastSentAt = mutableMapOf<String, Long>()
  // Pending RGB request is diagnostic only until actual XY attributes match.
  private val pendingRgbReadback = mutableMapOf<String, Triple<Int, Int, Int>>()

  /** The OEM MQTT adapter sends HS for this model; XY was never delivered. */
  private fun usesEwelinkHs(device: ZigbeeDevice): Boolean =
    device.manufacturerName.equals("eWeLink", ignoreCase = true) &&
      device.modelId?.startsWith("CK-BL702-AL-01", ignoreCase = true) == true
  private var deviceProbeTimerId: Long? = null
  private val actionLock = Any()
  private val pendingSingleTimers = mutableMapOf<String, Long>()
  private val actionEvents = java.util.concurrent.ConcurrentLinkedQueue<ZigbeeActionEvent>()

  /** Drain only for the active Cloud registration, never replay after a reconnect. */
  internal fun drainActionTriggerEvents(): List<ZigbeeActionEvent> {
    val result = mutableListOf<ZigbeeActionEvent>()
    repeat(64) {
      val event = actionEvents.poll() ?: return result
      val device = _state.value.devices.firstOrNull { it.eui64.equals(event.eui64, true) }
      if (device != null && !isDeviceRemovalBlocked(device)) result.add(event)
    }
    return result
  }

  private fun emitRemoteAction(eui64: String, action: Int) {
    val device = _state.value.devices.firstOrNull { it.eui64.equals(eui64, true) } ?: return
    if (isDeviceRemovalBlocked(device)) return
    if (actionEvents.size >= 64) actionEvents.poll()
    actionEvents.offer(ZigbeeActionEvent(eui64.uppercase(), action))
    val message = "-- pilot $eui64: AT action 0x${action.toString(16)} --"
    appendLog(message)
    Log.d(TAG, message)
  }

  /** Five TS004F actions from its OEM commands. Merge two FD/00 within 500 ms. */
  private fun decodeRemoteAction(device: ZigbeeDevice, signal: ZigbeeDeviceEngine.Signal) {
    // The device snapshot can briefly lose the current Z2S classification.
    // Use only an already approved, persisted Action Trigger reservation as a fallback.
    val supportedDrivers = setOf(
      "TUYA_SMART_BUTTON_5F", "TUYA_SMART_BUTTON_3F", "TUYA_SMART_BUTTON_2F")
    val cloudDriver = appContext?.let { context ->
      ZigbeeCloudRegistry.load(context).firstOrNull {
        it.eui64.equals(device.eui64, true)
      }?.driver
    }
    val driver = device.z2sDriver?.takeIf { it in supportedDrivers } ?: cloudDriver
    if (driver !in supportedDrivers ||
        signal.clusterId != 0x0006 || signal.endpoint != device.endpointId) {
      Log.d(TAG, "AT ignored: ${device.eui64} kind=${device.kind} driver=${device.z2sDriver} " +
        "cloudDriver=$cloudDriver cluster=${signal.clusterId} ep=${signal.endpoint}/${device.endpointId}")
      return
    }
    val code = signal.commandData.removePrefix("0x").removePrefix("0X")
      .toIntOrNull(16) ?: return
    if (code !in 0..2) return
    val key = device.eui64.uppercase()
    synchronized(actionLock) {
      if (signal.commandId == 0xFD && code == 0) {
        val existing = pendingSingleTimers.remove(key)
        if (existing != null) {
          SharedVertx.instance.cancelTimer(existing)
          emitRemoteAction(key, ZIGBEE_AT_DOUBLE)
        } else {
          val timer = SharedVertx.instance.setTimer(500L) {
            synchronized(actionLock) {
              if (pendingSingleTimers.remove(key) != null)
                emitRemoteAction(key, ZIGBEE_AT_SINGLE)
            }
          }
          pendingSingleTimers[key] = timer
        }
      } else {
        if (signal.commandId == 0xFD) {
          pendingSingleTimers.remove(key)?.let(SharedVertx.instance::cancelTimer)
        }
        val action = when {
          signal.commandId == 0xFD && code == 1 -> ZIGBEE_AT_DOUBLE
          signal.commandId == 0xFD && code == 2 -> ZIGBEE_AT_HOLD
          signal.commandId == 0xFC && code == 0 -> ZIGBEE_AT_RIGHT
          signal.commandId == 0xFC && code == 1 -> ZIGBEE_AT_LEFT
          else -> null
        }
        if (action != null) emitRemoteAction(key, action)
      }
    }
  }
  private var lastHeartbeatLogAt = 0L

  private fun deviceEvent(eui64: String, message: String) {
    val now = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.ROOT)
      .format(java.util.Date())
    _state.value = _state.value.copy(devices = _state.value.devices.map { device ->
      if (device.eui64.equals(eui64, true)) device.copy(
        diagnosticEvents = (device.diagnosticEvents + "$now  $message")
          .takeLast(MAX_DEVICE_LOG_LINES)
      ) else device
    })
  }

  private fun identityStatus(eui64: String, status: String) {
    _state.value = _state.value.copy(devices = _state.value.devices.map {
      if (it.eui64.equals(eui64, true)) it.copy(identityReadStatus = status) else it
    })
  }

  private fun inspectDeviceMessage(topic: String, payload: String) {
    if (topic.endsWith("/heartbeat") || topic.endsWith("/settings")) return
    // Capture actual MQTT evidence before attempting to interpret OEM payloads.
    val known = _state.value.devices
    for (device in known) {
      val node = device.nodeId
      val matches = payload.contains(device.eui64, true) ||
        payload.contains("0x" + device.eui64, true) ||
        (node != null && Regex("(?i)(?<![0-9a-f])" +
          Regex.escape(node) + "(?![0-9a-f])").containsMatchIn(payload))
      if (matches && !topic.endsWith("/devices")) {
        deviceEvent(device.eui64, "MQTT [$topic] " + payload.take(1700))
      }
    }
    // Record a response candidate even if OEM omits EUI64/Node ID.
    if (!topic.endsWith("/devices") && !topic.endsWith("/devicejoined") &&
        !topic.endsWith("/deviceleft") && pendingIdentityReads.isNotEmpty()) {
      if (topic.contains("response", true) || topic.contains("zcl", true) ||
          payload.contains("attribute", true) || payload.contains("0x0004") ||
          payload.contains("0x0005")) {
        pendingIdentityReads.keys.toList().forEach { eui ->
          deviceEvent(eui, "Możliwa odpowiedź od mostu: [$topic] " + payload.take(1700))
          identityStatus(eui, "Odebrano możliwą odpowiedź MQTT; odczyt danych niepotwierdzony")
        }
      }
    }
  }


  /** Restore firmware values read from the real device across APK upgrades/restarts. */
  private fun savedFirmware(eui64: String): Pair<String?, Long?> {
    val p = appContext?.getSharedPreferences(ZIGBEE_FIRMWARE_PREFS, Context.MODE_PRIVATE)
      ?: return null to null
    val key = eui64.uppercase()
    val buildId = p.getString("${key}_build", null)?.takeIf { it.isNotBlank() }
    val version = if (p.contains("${key}_ota")) p.getLong("${key}_ota", -1L)
      .takeIf { it in 0..0xFFFFFFFFL } else null
    return buildId to version
  }

  private fun saveFirmware(eui64: String, buildId: String? = null,
    otaVersion: Long? = null, clearBuild: Boolean = false) {
    if (buildId == null && otaVersion == null && !clearBuild) return
    val key = eui64.uppercase()
    appContext?.getSharedPreferences(ZIGBEE_FIRMWARE_PREFS, Context.MODE_PRIVATE)
      ?.edit()?.apply {
        if (clearBuild) remove("${key}_build")
        if (buildId != null) putString("${key}_build", buildId)
        if (otaVersion != null) putLong("${key}_ota", otaVersion)
      }?.apply()
  }

  private fun cachedIdentity(eui64: String): Pair<String?, String?> {
    val raw = appContext?.getSharedPreferences(ZIGBEE_IDENTITY_PREFS, Context.MODE_PRIVATE)
      ?.getString(eui64.uppercase(), null) ?: return null to null
    return runCatching {
      val json = JsonObject(raw)
      json.getString("model") to json.getString("manufacturer")
    }.getOrDefault(null to null)
  }

  private fun saveIdentity(device: ZigbeeDevice) {
    if (device.modelId.isNullOrBlank() && device.manufacturerName.isNullOrBlank()) return
    appContext?.getSharedPreferences(ZIGBEE_IDENTITY_PREFS, Context.MODE_PRIVATE)?.edit()
      ?.putString(device.eui64.uppercase(), JsonObject()
        .put("model", device.modelId)
        .put("manufacturer", device.manufacturerName).encode())
      ?.apply()
  }

  /** Restore only previously measured values, never estimates. */
  private fun lastMeasurements(eui64: String): Pair<Int?, Int?> {
    val prefs = appContext?.getSharedPreferences(
      ZIGBEE_LAST_MEASUREMENTS_PREFS, Context.MODE_PRIVATE) ?: return null to null
    val key = eui64.uppercase()
    val battery = if (prefs.contains("${key}_battery"))
      prefs.getInt("${key}_battery", -1).takeIf { it in 0..100 } else null
    val signal = if (prefs.contains("${key}_signal"))
      prefs.getInt("${key}_signal", -1).takeIf { it in 0..100 } else null
    return battery to signal
  }

  private fun saveLastMeasurement(eui64: String, battery: Int? = null, signal: Int? = null) {
    if (battery == null && signal == null) return
    val prefs = appContext?.getSharedPreferences(
      ZIGBEE_LAST_MEASUREMENTS_PREFS, Context.MODE_PRIVATE) ?: return
    val key = eui64.uppercase()
    val editor = prefs.edit()
    battery?.takeIf { it in 0..100 }?.let { editor.putInt("${key}_battery", it) }
    signal?.takeIf { it in 0..100 }?.let { editor.putInt("${key}_signal", it) }
    editor.apply()
  }

  /** Local Zigbee measurements only: never create SUPLA Cloud channels. */
  private fun savedClimate(eui64: String): Triple<Double?, Double?, Long?> {
    val p = appContext?.getSharedPreferences(
      "zigbee_climate_measurements_v1", Context.MODE_PRIVATE) ?: return Triple(null, null, null)
    val key = eui64.uppercase()
    val temperature = if (p.contains("${key}_temp"))
      p.getFloat("${key}_temp", 0f).toDouble().takeIf { it in -273.15..327.67 } else null
    val humidity = if (p.contains("${key}_humidity"))
      p.getFloat("${key}_humidity", 0f).toDouble().takeIf { it in 0.0..100.0 } else null
    // Legacy storage shared a single timestamp; it is unambiguous only
    // when the device had no humidity reading.
    val timestamp = p.getLong("${key}_temp_at",
      if (humidity == null) p.getLong("${key}_at", 0L) else 0L).takeIf { it > 0L }
    return Triple(temperature, humidity, timestamp)
  }

  private fun saveClimate(eui64: String, temperature: Double? = null, humidity: Double? = null) {
    val p = appContext?.getSharedPreferences(
      "zigbee_climate_measurements_v1", Context.MODE_PRIVATE) ?: return
    val editor = p.edit()
    val key = eui64.uppercase()
    val now = System.currentTimeMillis()
    temperature?.let { editor.putFloat("${key}_temp", it.toFloat()).putLong("${key}_temp_at", now) }
    humidity?.let { editor.putFloat("${key}_humidity", it.toFloat()).putLong("${key}_humidity_at", now) }
    editor.apply()
  }

  // Persist only values received in valid Zigbee attribute reports.
  private fun confirmedAttribute(eui64: String, attribute: String): Int? {
    val p = appContext?.getSharedPreferences("zigbee_confirmed_attributes_v1", Context.MODE_PRIVATE)
      ?: return null
    val key = "${eui64.uppercase()}_$attribute"
    return if (p.contains(key)) p.getInt(key, 0) else null
  }

  private fun saveConfirmedAttribute(eui64: String, attribute: String, value: Int) {
    val p = appContext?.getSharedPreferences("zigbee_confirmed_attributes_v1", Context.MODE_PRIVATE) ?: return
    val key = "${eui64.uppercase()}_$attribute"
    if (!p.contains(key) || p.getInt(key, 0) != value) p.edit().putInt(key, value).apply()
  }

  // Display-only cache: never restore these into live control/Pending state.
  private fun savedTrvState(eui64: String): Pair<Int?, Int?> {
    val p = appContext?.getSharedPreferences("zigbee_trv_last_confirmed_v1", Context.MODE_PRIVATE)
      ?: return null to null
    val key = eui64.uppercase()
    return p.getInt("${key}_setpoint", -1).takeIf { it in 0..32767 } to
      p.getInt("${key}_mode", -1).takeIf { it in listOf(0, 1, 4) }
  }

  private fun saveTrvState(eui64: String, attribute: Int, value: Int) {
    val p = appContext?.getSharedPreferences("zigbee_trv_last_confirmed_v1", Context.MODE_PRIVATE) ?: return
    val suffix = if (attribute == 0x0012) "setpoint" else "mode"
    val key = "${eui64.uppercase()}_$suffix"
    if (p.getInt(key, -1) != value) p.edit().putInt(key, value).apply()
  }

  /** Zigbee ZCL MeasuredValue is a signed/unsigned 16-bit value in centi-units. */
  private fun decodeClimateRaw(raw: String): Int? {
    val value = raw.trim()
    if (!value.startsWith("0x", true)) return value.toIntOrNull()
    val hex = value.substring(2)
    if (!hex.matches(Regex("[0-9A-Fa-f]{4}"))) return null
    val low = hex.substring(0, 2).toInt(16)
    val high = hex.substring(2, 4).toInt(16)
    return low or (high shl 8)
  }

  fun monitorSettings(device: ZigbeeDevice): ZigbeeMonitorSettings {
    val preferences = appContext?.getSharedPreferences(ZIGBEE_MONITOR_PREFS, Context.MODE_PRIVATE)
    val key = device.eui64.uppercase()
    val defaultBattery = device.batteryPercent != null || device.isThermostat || device.kind != "actuator"
    val battery = preferences?.getBoolean("${key}_battery", defaultBattery) ?: defaultBattery
    val legacyMinutes = preferences?.getInt("${key}_minutes", 0) ?: 0
    // Prefer reports, with a quiet-time fallback for silent mains devices.
    // Preserve user-configured longer intervals and existing battery limits.
    val mainsDefault = if (!battery && legacyMinutes > 1)
      (legacyMinutes.toLong() * 60L).coerceIn(20L, 31_536_000L).toInt()
      else DEVICE_PROBE_DEFAULT_INTERVAL_SECONDS
    val clusters = device.endpointClusters.values.joinToString(" ") + " " + device.clusterSummary
    val defaultBatteryMinutes = when {
      device.isThermostat || clusters.contains("0x0201", true) ||
        clusters.contains("0x0402", true) || clusters.contains("0x0405", true) -> 60
      device.kind == "remote" -> 2_880
      else -> 1_440
    }
    val batteryDefault = if (battery && legacyMinutes > 0) legacyMinutes else defaultBatteryMinutes
    return ZigbeeMonitorSettings(
      batteryPowered = battery,
      intervalMinutes = (preferences?.getInt("${key}_battery_minutes", batteryDefault)
        ?: batteryDefault).coerceIn(1, 525_600),
      missedAttempts = (preferences?.getInt("${key}_attempts", DEVICE_PROBE_FAILURE_LIMIT)
        ?: DEVICE_PROBE_FAILURE_LIMIT).coerceIn(1, 20),
      intervalSeconds = (preferences?.getInt("${key}_seconds", mainsDefault)
        ?: mainsDefault).coerceIn(20, 31_536_000)
    )
  }

  /**
   * Physical availability, independent of channel values. A saved last-seen
   * timestamp bridges an APK restart without pretending a new packet arrived.
   * null means not yet verified by the monitor.
   */
  fun deviceAvailability(device: ZigbeeDevice?): Boolean? {
    val state = _state.value
    if (device == null || !state.gatewayConnected || !state.networkUp ||
        state.mode != ZigbeeMode.COORDINATOR || device.otaPendingVersion != null) return false
    if (isDeviceRemovalBlocked(device) || device.reachable == false) return false
    val settings = monitorSettings(device)
    val age = device.lastSeenAtMs?.let { System.currentTimeMillis() - it }
    if (settings.batteryPowered && age != null && age >= settings.intervalMinutes * 60_000L)
      return false
    if (device.reachable == true) return true
    if (age == null || age < 0L) return null
    // Last-seen persistence is throttled to once per minute. Allow that
    // rounding error only while the normal mains probes establish reachability.
    val limit = if (settings.batteryPowered) settings.intervalMinutes * 60_000L
      else settings.intervalSeconds * 1_000L * settings.missedAttempts +
        DEVICE_PROBE_TIMEOUT_MS + 60_000L
    return if (age < limit) true else null
  }

  fun saveMonitorSettings(eui64: String, batteryPowered: Boolean, interval: Int, attempts: Int) {
    if (attempts !in 1..20 ||
        (if (batteryPowered) interval !in 1..525_600 else interval !in 20..31_536_000)) return
    val device = _state.value.devices.firstOrNull { it.eui64.equals(eui64, true) } ?: return
    val key = device.eui64.uppercase()
    val previous = monitorSettings(device)
    appContext?.getSharedPreferences(ZIGBEE_MONITOR_PREFS, Context.MODE_PRIVATE)?.edit()
      ?.putBoolean("${key}_battery", batteryPowered)
      ?.putInt("${key}_battery_minutes", if (batteryPowered) interval else previous.intervalMinutes)
      ?.putInt("${key}_seconds", if (batteryPowered) previous.intervalSeconds else interval)
      ?.putInt("${key}_attempts", attempts)?.apply()
    deviceProbePendingAt.remove(key)
    deviceProbeFailures.remove(key)
    offlineProbeRetries.remove(key)
    deviceProbeLastSentAt.remove(key)
    appendLog("-- Zigbee monitoring $eui64: ${if (batteryPowered) "bateria" else "sieć"}, ${interval} ${if (batteryPowered) "min" else "s"}, ${attempts} prób --")
  }

  private fun forgetIdentity(eui64: String) {
    appContext?.let { ZigbeeTrvScheduleStore.forget(it, eui64) }
    val trvKey = eui64.uppercase()
    _contactReadings.update { it - trvKey }
    trvLinks()?.edit()?.remove("${trvKey}_main")?.remove("${trvKey}_main_local")
      ?.remove("${trvKey}_temperature")?.remove("${trvKey}_aux_type")?.remove("${trvKey}_window")?.apply()
    forgetTrvHvacRelations(trvKey)
    appContext?.getSharedPreferences("zigbee_trv_last_confirmed_v1", Context.MODE_PRIVATE)
      ?.edit()?.remove("${eui64.uppercase()}_setpoint")?.remove("${eui64.uppercase()}_mode")?.apply()
    lastTrvConfigReadAt.remove(eui64.uppercase())
    lastTrvHeatingReadAt.remove(eui64.uppercase())
    lastTrvBehaviorReadAt.remove(eui64.uppercase())
    valveOpeningReadAttempted.remove(eui64.uppercase())
    trvRemoteFeeds.remove(eui64.uppercase())
    trvRemoteSelectAttempt.remove(eui64.uppercase())
    deviceProbePendingAt.remove(eui64.uppercase())
    deviceProbeFailures.remove(eui64.uppercase())
    offlineProbeRetries.remove(eui64.uppercase())
    deviceProbeLastSentAt.remove(eui64.uppercase())
    pendingRgbReadback.remove(eui64.uppercase())
    identityInterviews.remove(eui64.uppercase())
    snapshotIdentityAttempts.remove(eui64.uppercase())
    pendingIdentityReads.remove(eui64.uppercase())
    lastEventModeAttemptAt.remove(eui64.uppercase())
    lastBatteryReadAttemptAt.remove(eui64.uppercase())
    lastClimateReadAttemptAt.remove(eui64.uppercase())
    synchronized(actionLock) {
      pendingSingleTimers.remove(eui64.uppercase())?.let(SharedVertx.instance::cancelTimer)
    }
    actionEvents.removeIf { it.eui64.equals(eui64, true) }
    appContext?.getSharedPreferences(ZIGBEE_LAST_MEASUREMENTS_PREFS, Context.MODE_PRIVATE)
      ?.edit()?.remove(eui64.uppercase() + "_battery")
      ?.remove(eui64.uppercase() + "_signal")?.apply()
    appContext?.getSharedPreferences(ZIGBEE_EVENT_MODE_PREFS, Context.MODE_PRIVATE)
      ?.edit()?.remove(eui64.uppercase())?.apply()
    appContext?.getSharedPreferences(ZIGBEE_IDENTITY_PREFS, Context.MODE_PRIVATE)?.edit()
      ?.remove(eui64.uppercase())?.apply()
    val key = eui64.uppercase()
    appContext?.getSharedPreferences(ZIGBEE_MONITOR_PREFS, Context.MODE_PRIVATE)
      ?.edit()?.remove("${key}_battery")?.remove("${key}_minutes")
      ?.remove("${key}_battery_minutes")?.remove("${key}_seconds")
      ?.remove("${key}_attempts")?.remove("${key}_seen")?.apply()
    appContext?.getSharedPreferences("zigbee_confirmed_attributes_v1", Context.MODE_PRIVATE)?.let { prefs ->
      val editor = prefs.edit()
      prefs.all.keys.filter { it.startsWith("${key}_") }.forEach { editor.remove(it) }
      editor.apply()
    }
    appContext?.getSharedPreferences("zigbee_last_energy_v1", Context.MODE_PRIVATE)
      ?.edit()?.remove(key)?.apply()
    appContext?.getSharedPreferences("zigbee_climate_measurements_v1", Context.MODE_PRIVATE)
      ?.edit()?.remove("${key}_temp")?.remove("${key}_humidity")?.remove("${key}_at")
      ?.remove("${key}_temp_at")?.remove("${key}_humidity_at")?.apply()
    // A re-paired device keeps the same IEEE EUI64. Drop its old user-assigned
    // name as well, so pairing is truly fresh; preserve other devices' names.
    appContext?.getSharedPreferences("suplat_zigbee_device_names_v1", Context.MODE_PRIVATE)
      ?.edit()?.remove("name_${eui64.uppercase()}")?.apply()
    // Do not remove SUPLA Cloud channel reservations here: their stable order
    // protects channel numbers for all remaining registered devices.
  }

  // Periodically refreshes the chip/UART confirmation status (see
  // requestChipStatusRefresh) so "Chip EFR32" doesn't rely on a one-time
  // value from initial connection - runs only while the gateway MQTT
  // connection is up, cancelled on disconnect.
  private var chipRefreshTimerId: Long? = null

  /**
   * Restores whichever mode (Router/Coordinator) was last confirmed
   * active, so the UI can show the right status immediately after an app
   * restart instead of the generic "already in a saved network, use
   * Opuść sieć" fallback - the EFR32 module itself already remembers its
   * own network membership regardless of this app, this just lets OUR
   * UI stay in sync with which mode that membership came from.
   */
  fun loadSavedMode(context: Context) {
    appContext = context.applicationContext
    Z2sDeviceCatalog.scheduleWeekly(context)
    Z2sDeviceCatalog.requestRefreshIfDue(context)
    val prefs = context.getSharedPreferences(ZIGBEE_PREFS_NAME, Context.MODE_PRIVATE)
    val saved = prefs.getString("mode", null)
    val mode = saved?.let { runCatching { ZigbeeMode.valueOf(it) }.getOrNull() }
    val savedName = prefs.getString("network_name", null)
    _state.value = _state.value.copy(
      mode = mode ?: _state.value.mode,
      networkName = savedName
    )
  }

  /** A separate installation has no saved mode. Adopt only an existing,
   * user-confirmed network; never send a join/leave command to infer the mode. */
  @Synchronized
  fun adoptExistingMode(mode: ZigbeeMode) {
    val current = _state.value
    if (!current.gatewayConnected || !current.networkUp || current.mode != null ||
      current.pendingRouterJoinSince != null || current.pendingCoordinatorStartSince != null) return
    _state.update { it.copy(mode = mode) }
    persistMode(mode)
  }

  /** Purely local label the person can give the current network for their own reference - Zigbee itself has no such concept (unlike a WiFi SSID), so this is never sent to the module, just remembered here. */
  fun saveNetworkName(name: String) {
    val trimmed = name.trim()
    appContext?.getSharedPreferences(ZIGBEE_PREFS_NAME, Context.MODE_PRIVATE)?.edit()
      ?.putString("network_name", trimmed)
      ?.apply()
    _state.value = _state.value.copy(networkName = trimmed.ifBlank { null })
  }

  private fun persistMode(mode: ZigbeeMode?) {
    val prefs = appContext?.getSharedPreferences(ZIGBEE_PREFS_NAME, Context.MODE_PRIVATE) ?: return
    if (mode == null) prefs.edit().remove("mode").apply()
    else prefs.edit().putString("mode", mode.name).apply()
  }

  @Synchronized
  fun start() {
    if (started) return
    started = true
    _brokerStatus.value = ZigbeeBrokerStatus(starting = true)
    val vertxInstance = SharedVertx.instance

    mqttServer = MqttServer.create(
      vertxInstance,
      MqttServerOptions().apply {
        setHost("127.0.0.1")
        setPort(MqttServerOptions.DEFAULT_PORT)
        setAutoClientId(true)
        setTimeoutOnConnect(20)
        setMaxMessageSize(65536)
      }
    ).exceptionHandler { error ->
      Log.e(TAG, "MQTT server exception", error)
    }.endpointHandler { ep -> onEndpointConnect(ep) }

    otaLogTimer = vertxInstance.setPeriodic(2000L) {
      refreshOtaLogReader()
      checkOtaConfirmationTimeouts()
      val session = gatewaySession
      if (session == null) stopOwnedTabletRelays()
      else session.context.runOnContext {
        if (gatewaySession === session) tickTrvSchedules()
      }
    }
    val server = requireNotNull(mqttServer)
    server.listen { result ->
      synchronized(this) {
        if (mqttServer !== server) return@synchronized
        if (result.succeeded()) {
          _brokerStatus.value = ZigbeeBrokerStatus(running = true)
          Log.i(TAG, "MQTT server listening on port ${result.result().actualPort()}")
        } else {
          Log.e(TAG, "Failed to start MQTT server", result.cause())
          stop()
          _brokerStatus.value = ZigbeeBrokerStatus(error = "Nie można uruchomić portu 1883. Sprawdź, czy inna aplikacja nie używa lokalnej bramki.")
        }
      }
    }
  }

  @Synchronized
  fun stop() {
    if (_state.value.pairingEndTimeMs != null) cancelPairing()
    _brokerStatus.value = ZigbeeBrokerStatus()
    stopOwnedTabletRelays()
    autoBindQueue.clear()
    autoBindActive = null
    otaLogTimer?.let { SharedVertx.instance.cancelTimer(it) }
    otaLogTimer = null
    stopOtaLogReader()
    otaMqttOffsetAt.clear()
    otaRateSamples.clear()
    otaRatePublishedAt.clear()
    otaProbes.clear()
    otaSessionSeenAt.clear()
    deviceProbeTimerId?.let { SharedVertx.instance.cancelTimer(it) }
    deviceProbeTimerId = null
    deviceProbePendingAt.clear()
    deviceProbeFailures.clear()
    offlineProbeRetries.clear()
    deviceProbeLastSentAt.clear()
    started = false
    val session = gatewaySession
    gatewaySession = null
    session?.watchdog?.let { SharedVertx.instance.cancelTimer(it) }
    chipRefreshTimerId?.let { SharedVertx.instance.cancelTimer(it) }
    chipRefreshTimerId = null
    endpoint = null
    gatewayId = null
    mqttServer?.close()
    mqttServer = null
    gatewayStageStatus.value = null
    gatewayLastScan.value = emptyMap()
    missingSnapshots.clear()
    _removals.value = emptyMap()
    _contactReadings.value = emptyMap()
    _state.value = ZigbeeState()
  }

  private fun clearGatewaySession(session: GatewaySession, reason: String) {
    if (gatewaySession !== session) return
    gatewaySession = null
    missingSnapshots.clear()
    _removals.update { entries -> entries.mapValues { (_, status) ->
      if (status.pending) status.copy(pending = false, message = "Brak potwierdzenia – rozłączono bramkę") else status
    } }
    endpoint = null
    gatewayId = null
    session.watchdog?.let { SharedVertx.instance.cancelTimer(it) }
    session.watchdog = null
    gatewayStageStatus.value = null
    gatewayLastScan.value = emptyMap()
    Log.w(TAG, "MQTT gateway ${session.id} disconnected: $reason")
    appendLog("-- moduł Zigbee rozłączony: $reason --")
    chipRefreshTimerId?.let { SharedVertx.instance.cancelTimer(it) }
    chipRefreshTimerId = null
    deviceProbeTimerId?.let { SharedVertx.instance.cancelTimer(it) }
    deviceProbeTimerId = null
    deviceProbePendingAt.clear()
    deviceProbeFailures.clear()
    offlineProbeRetries.clear()
    valveOpeningReadAttempted.clear()
    _state.value = _state.value.copy(
      devices = _state.value.devices.map {
        if (it.isThermostat) it.copy(thermostatHeating = null, thermostatHeatingReadAtMs = null,
          thermostatValveOpeningPercent = null,
          hvacModeReportAtMs = null, hvacSetpointReportAtMs = null,
          thermostatPending = emptyMap(),
          thermostatWriteStatus = if (it.thermostatPending.isNotEmpty()) "Przerwano połączenie z głowicą" else it.thermostatWriteStatus)
        else if (it.kind == "actuator") it.copy(reachable = null, hvacRelayReportAtMs = null) else it
      },
      gatewayConnected = false,
      networkUp = false,
      ncpStackVersion = null,
      networkPanId = null,
      networkExtendedPanId = null,
      radioChannel = null,
      radioChannelUpdatedAt = 0,
      radioTxPower = null,
      ncpStackVersionUpdatedAt = null,
      pendingRouterJoinSince = null,
      pendingCoordinatorStartSince = null
    )
  }

  private fun closeGatewaySession(session: GatewaySession, reason: String) {
    // All socket access belongs to this endpoint's event loop. Closing an
    // old endpoint on a different loop can deadlock with its publish handler.
    session.context.runOnContext {
      clearGatewaySession(session, reason)
      runCatching { if (session.endpoint.isConnected) session.endpoint.close() }
        .onFailure { Log.w(TAG, "MQTT endpoint close failed", it) }
    }
  }

  private fun onEndpointConnect(ep: MqttEndpoint) {
    val clientId = ep.clientIdentifier()
    val auxiliary = clientId.startsWith("route-bridge")
    if (!started || (!auxiliary && (!clientId.startsWith("gw") || clientId.length <= 2))) {
      Log.w(TAG, "Rejecting MQTT client id: $clientId")
      ep.reject(MqttConnectReturnCode.CONNECTION_REFUSED_IDENTIFIER_REJECTED)
      return
    }

    // Vert.x defaults subscription/publish auto-ack to false. MQTT requires a
    // SUBACK for SUBSCRIBE and a QoS-specific acknowledge, never PUBACK for QoS 0.
    ep.subscriptionAutoAck(true)
    ep.publishAutoAck(true)
    ep.autoKeepAlive(true)

    if (auxiliary) {
      ep.exceptionHandler { error ->
        Log.w(TAG, "MQTT route bridge exception", error)
        runCatching { if (ep.isConnected) ep.close() }
      }
      ep.publishHandler { msg ->
        runCatching {
          val topic = msg.topicName()
          val id = gatewayId
          if (id != null && topic == "gw/$id/zdoresponse") {
            val payload = msg.payload().toString()
            Log.d(TAG, "Received route bridge on $topic: $payload")
            appendLog("< [$topic] $payload")
            handleZdoResponse(payload)
          }
        }.onFailure { Log.e(TAG, "MQTT route payload failed", it) }
      }
      // This embedded server does not persist MQTT sessions or subscriptions.
      ep.accept(false)
      return
    }

    val id = clientId.substring(2)
    val context = Vertx.currentContext() ?: SharedVertx.instance.getOrCreateContext()
    val session = GatewaySession(ep, id, context)
    val previous = gatewaySession
    if (previous != null) {
      clearGatewaySession(previous, "nowe połączenie")
      closeGatewaySession(previous, "zastąpiono sesję MQTT")
    }
    ep.exceptionHandler { error ->
      Log.e(TAG, "MQTT gateway exception ($id)", error)
      closeGatewaySession(session, "błąd MQTT: ${error.message ?: error.javaClass.simpleName}")
    }
    ep.closeHandler { clearGatewaySession(session, "zamknięcie TCP/MQTT") }
    ep.subscribeHandler { msg ->
      if (gatewaySession === session) {
        msg.topicSubscriptions().forEach { sub ->
          Log.d(TAG, "Coordinator subscribed to ${sub.topicName()}")
        }
        // Wait for the automatic SUBACK before requesting the initial refresh.
        if (!session.initialRefreshScheduled) {
          session.initialRefreshScheduled = true
          SharedVertx.instance.setTimer(1000L) {
            if (gatewaySession === session) requestChipStatusRefresh()
          }
        }
      }
    }
    ep.publishHandler { msg ->
      // A late packet from an old socket must never resurrect that session.
      if (gatewaySession === session) {
        val topic = msg.topicName()
        if (topic.startsWith("gw/$id/")) {
          session.lastReceivedAt = android.os.SystemClock.elapsedRealtime()
          runCatching {
            val payload = msg.payload().toString()
            Log.d(TAG, "Received on $topic: $payload")
            if (!topic.endsWith("/heartbeat") ||
                System.currentTimeMillis() - lastHeartbeatLogAt > 60_000L) {
              appendLog("< [$topic] $payload")
              if (topic.endsWith("/heartbeat")) lastHeartbeatLogAt = System.currentTimeMillis()
            }
            inspectDeviceMessage(topic, payload)
            when (topic) {
              "gw/$id/heartbeat" -> handleHeartbeat(payload)
              "gw/$id/settings" -> handleNetworkSettings(payload)
              "gw/$id/devices" -> handleDevicesPayload(payload)
              "gw/$id/devicejoined" -> handleDeviceJoined(payload)
              "gw/$id/deviceleft" -> handleDeviceLeft(payload)
              "gw/$id/zdoresponse" -> handleZdoResponse(payload)
              "gw/$id/zclresponse" -> handleZclResponse(payload)
              "gw/$id/trafficreportevent" -> handleTrafficReportEvent(payload)
              "gw/$id/otaevent" -> handleOtaEvent(payload)
              "gw/$id/apsresponse" -> handleApsResponse(payload)
              else -> Unit
            }
          }.onFailure { Log.e(TAG, "MQTT gateway payload failed: $topic", it) }
        }
      }
    }

    ep.accept(false)
    gatewaySession = session
    endpoint = ep
    gatewayId = id
    _state.value = _state.value.copy(gatewayConnected = true)
    Log.i(TAG, "MQTT gateway connected: $id, clean=${ep.isCleanSession()}, keepalive=${ep.keepAliveTimeSeconds()}s")
    appendLog("-- moduł Zigbee połączony (gateway $id) --")
    session.watchdog = SharedVertx.instance.setPeriodic(MQTT_GATEWAY_WATCHDOG_MS) {
      if (gatewaySession === session) {
        val state = _state.value
        val busy = gatewayMaintenance || state.pairingEndTimeMs != null ||
          state.pendingRouterJoinSince != null || state.pendingCoordinatorStartSince != null ||
          state.devices.any { it.otaPendingVersion != null }
        val timeout = if (busy) MQTT_GATEWAY_BUSY_SILENCE_MS else MQTT_GATEWAY_SILENCE_MS
        if (android.os.SystemClock.elapsedRealtime() - session.lastReceivedAt >= timeout) {
          closeGatewaySession(session, "brak danych MQTT przez ${timeout / 1000}s; oczekiwanie na reconnect")
        }
      }
    }

    // Do not request "lm get devices": it caused an EZSP reset loop previously.
    chipRefreshTimerId?.let { SharedVertx.instance.cancelTimer(it) }
    chipRefreshTimerId = SharedVertx.instance.setPeriodic(180_000) {
      if (gatewaySession === session) requestChipStatusRefresh()
    }
    deviceProbeTimerId?.let { SharedVertx.instance.cancelTimer(it) }
    deviceProbeTimerId = SharedVertx.instance.setPeriodic(1_000L) {
      session.context.runOnContext {
        if (gatewaySession === session) {
          val now = android.os.SystemClock.elapsedRealtime()
          if (now >= session.nextDeviceMonitorAt) {
            session.nextDeviceMonitorAt = now + DEVICE_PROBE_PERIOD_MS
            checkMainsDeviceReachability()
            pollLocalZigbeeMeters()
          }
          drainBackgroundRead(session)
        }
      }
    }
  }

  private fun handleHeartbeat(payload: String) {
    runCatching {
      val data = JsonObject(payload)
      updateNetworkInfo(data)
      val networkUp = data.getBoolean("networkUp", false)
      val current = _state.value
      when {
        networkUp && current.pendingRouterJoinSince != null -> {
          appendLog("Dołączono Do Sieci Zigbee")
          _state.value = current.copy(networkUp = networkUp, mode = ZigbeeMode.ROUTER, pendingRouterJoinSince = null)
          persistMode(ZigbeeMode.ROUTER)
        }
        networkUp && current.pendingCoordinatorStartSince != null -> {
          appendLog("Utworzono Sieć Zigbee (Koordynator)")
          _state.value = current.copy(networkUp = networkUp, mode = ZigbeeMode.COORDINATOR, pendingCoordinatorStartSince = null)
          persistMode(ZigbeeMode.COORDINATOR)
        }
        else -> {
          // A heartbeat can report networkUp:false without any MQTT
          // disconnect happening at all (the module can lose network
          // membership on its own) - without this, PAN ID/channel/etc
          // from the old network would keep showing as if still current.
          _state.value = if (!networkUp) {
            current.copy(
              networkUp = false,
              networkPanId = null,
              networkExtendedPanId = null,
              radioChannel = null,
              radioTxPower = null
            )
          } else {
            current.copy(networkUp = true)
          }
        }
      }
    }.onFailure { Log.w(TAG, "Could not parse Zigbee heartbeat", it) }
  }

  private fun handleNetworkSettings(payload: String) {
    runCatching { updateNetworkInfo(JsonObject(payload)) }
      .onFailure { Log.w(TAG, "Could not parse Zigbee settings", it) }
  }

  private fun updateNetworkInfo(data: JsonObject) {
    val current = _state.value
    val extended = data.getString("networkExtendedPanId")
      ?.removePrefix("0x")?.removePrefix("0X")
      ?.takeIf { it.length == 16 && it.all { c -> c in '0'..'9' || c in 'a'..'f' || c in 'A'..'F' } }
      ?.chunked(2)?.joinToString(":") { it.uppercase() }
    // NOTE: this timestamp only proves OUR app saw a fresh MQTT message
    // containing this field - it can't verify whether the native router
    // binary itself re-queried the chip over UART for this particular
    // message, or is just republishing a value it already had cached in
    // its own memory. That distinction is outside what this app can see;
    // this timestamp is the best staleness signal available to us.
    val ncpVersion = data.getString("ncpStackVersion")
    _state.value = current.copy(
      networkPanId = data.getString("networkPanId") ?: current.networkPanId,
      networkExtendedPanId = extended ?: current.networkExtendedPanId,
      radioChannel = data.getInteger("radioChannel") ?: current.radioChannel,
      radioChannelUpdatedAt = if (data.getInteger("radioChannel") != null) android.os.SystemClock.elapsedRealtime() else current.radioChannelUpdatedAt,
      radioTxPower = data.getInteger("radioTxPower") ?: current.radioTxPower,
      ncpStackVersion = ncpVersion ?: current.ncpStackVersion,
      ncpStackVersionUpdatedAt = if (ncpVersion != null) System.currentTimeMillis() else current.ncpStackVersionUpdatedAt
    )
  }

  /**
   * Remotes send On/Off commands from a client ("Out") cluster.
   * For ambiguous server + client reports, do not expose ON/OFF until
   * an endpoint-specific interview confirms an actuator.
   */
  private fun hasClientOnOff(clusters: JsonArray): Boolean =
    (0 until clusters.size()).any { i ->
      val cluster = clusters.getJsonObject(i) ?: return@any false
      val id = cluster.getString("clusterId") ?: return@any false
      (id.equals(CLUSTER_ON_OFF, true) || id.equals("0x6", true) || id == "6") &&
        cluster.getString("clusterType")?.trim()?.equals("out", true) == true
    }

  private fun supportsLocalOnOff(clusters: JsonArray, knownActuator: Boolean = false): Boolean {
    var hasServer = false
    var hasClient = false
    for (idx in 0 until clusters.size()) {
      val cluster = clusters.getJsonObject(idx) ?: continue
      val rawId = cluster.getString("clusterId") ?: continue
      val isOnOff = rawId.equals(CLUSTER_ON_OFF, ignoreCase = true) ||
        rawId.equals("0x6", ignoreCase = true) || rawId == "6"
      if (!isOnOff) continue
      when (cluster.getString("clusterType")?.trim()?.lowercase()) {
        "in" -> hasServer = true
        "out" -> hasClient = true
      }
    }
    return hasServer && (!hasClient || knownActuator)
  }

  // Use only identity and cluster data that the existing MQTT bridge really reports.
  // Never run an unverified NCP CLI command just to interrogate a sleepy remote.
  private fun reportedField(root: JsonObject, endpoint: JsonObject, vararg names: String): String? {
    for (name in names) {
      val value = endpoint.getValue(name) ?: root.getValue(name) ?: continue
      val text = value.toString().trim()
      if (text.isNotBlank() && text != "null") return text
    }
    return null
  }

  private fun withCapabilityPlan(device: ZigbeeDevice): ZigbeeDevice {
    val classified = if (device.isThermostat || device.isTrvWindowSensor)
      device.copy(kind = "sensor", canToggle = false, on = false)
    else device
    return classified.copy(capabilityPlan = DeviceCapabilityEngine.fromZigbee(classified).summary())
  }

  private fun classifyDriver(driver: String?, features: Set<String> = emptySet()): String {
    val d = driver?.uppercase().orEmpty()
    // A Zigbee wall switch can be either an actuator or a sender. Leave
    // ambiguous identifiers unclassified instead of enabling a wrong toggle.
    return when {
      listOf("BUTTON", "REMOTE", "SYMFONISK", "CUBE", "ROTARY").any { it in d } -> "remote"
      listOf("SENSOR", "MOTION", "PRESENCE", "CONTACT", "TEMPHUMI", "REPEATER", "TRV", "WEATHER").any { it in d } -> "sensor"
      listOf("RELAY", "BULB", "LIGHT_SOURCE", "OUTLET", "SMART_PLUG").any { it in d } -> "actuator"
      "switch" in features || "light" in features -> "actuator"
      else -> "unknown"
    }
  }

  /**
   * Tuya TS004F-family remotes have a vendor-defined OnOff operation-mode
   * attribute (0x0006/0x8004). Z2S writes enum8 value 1 for scene/events.
   * Do not change any other Zigbee device, chip firmware or network settings.
   *
   * One attempt at most every 180s. Save success only after an attribute
   * readback from the correct EUI64; APS delivery success is insufficient.
   */
  private fun ensureRemoteEventMode(device: ZigbeeDevice) {
    if (isDeviceRemovalBlocked(device)) return
    if (_state.value.mode != ZigbeeMode.COORDINATOR ||
        !_state.value.networkUp || !_state.value.gatewayConnected) return
    if (device.endpointId !in 1..240 || device.modelId != "TS004F") return
    if (device.z2sDriver !in setOf(
        "TUYA_SMART_BUTTON_5F", "TUYA_SMART_BUTTON_3F", "TUYA_SMART_BUTTON_2F")) return
    val context = appContext ?: return
    val key = device.eui64.uppercase()
    if (context.getSharedPreferences(ZIGBEE_EVENT_MODE_PREFS, Context.MODE_PRIVATE)
        .getBoolean(key, false)) return
    val now = System.currentTimeMillis()
    if (now - (lastEventModeAttemptAt[key] ?: 0L) < EVENT_MODE_RETRY_MS) return
    lastEventModeAttemptAt[key] = now
    val commands = JsonArray()
      .add(JsonObject().put("command", "zcl global direction 0").put("postDelayMs", 30))
      .add(JsonObject().put("command", "zcl global write 0x0006 0x8004 0x30 {01}")
        .put("postDelayMs", 40))
      .add(JsonObject().put("command", "plugin device-table send {${device.eui64}} ${device.endpointId}")
        .put("postDelayMs", 400))
      .add(JsonObject().put("command", "zcl global direction 0").put("postDelayMs", 30))
      .add(JsonObject().put("command", "zcl global read 0x0006 0x8004").put("postDelayMs", 40))
      .add(JsonObject().put("command", "plugin device-table send {${device.eui64}} ${device.endpointId}")
        .put("postDelayMs", 100))
    Log.i(TAG, "Configure ${device.eui64}: TS004F event mode 0x0006/0x8004 = 1")
    publish(commands)
  }

  private val lastClimateReadAttemptAt = mutableMapOf<String, Long>()
  // Retry only on actual incoming traffic; no periodic polling of sleeping sensors.
  private val CLIMATE_READ_RETRY_MS = 2 * 60 * 1000L
  private val lastTrvHeatingReadAt = mutableMapOf<String, Long>()
  private val lastTrvConfigReadAt = mutableMapOf<String, Long>()

  /**
   * Ask for missing measurements only when the sleepy sensor has joined or
   * actually sent a packet. Never poll sleeping devices on a timer.
   */
  private val lastTrvBehaviorReadAt = mutableMapOf<String, Long>()
  // A single discovery request per gateway session/firmware, piggybacked
  // on the existing incoming-traffic exchange. Later values come from
  // actual reports or the existing user-requested refresh.
  private val valveOpeningReadAttempted = mutableSetOf<String>()
  private fun canReadValveOpening(device: ZigbeeDevice): Boolean =
    ZigbeeThermostatValvePosition.supportsModel(device.manufacturerName, device.modelId) &&
      hasControllableCluster(device, "0xFC11") &&
      ZigbeeThermostatValvePosition.supportsFirmware(device.firmwareBuildId, device.firmwareFileVersion)

  private fun requestMissingClimate(device: ZigbeeDevice) {
    if (isDeviceRemovalBlocked(device)) return
    if (device.isThermostat && !device.isTrvGen2) {
      val now = System.currentTimeMillis()
      val key = device.eui64.uppercase()
      if (device.thermostatPending.isNotEmpty() || now - (lastTrvHeatingReadAt[key] ?: 0L) < 60_000L) return
      val target = thermostatDevice(key) ?: return
      val commands = JsonArray()
      // This method is called from incoming traffic, never a polling timer.
      if (device.thermostatSetpointCenti == null) appendThermostatRead(commands, target, 0x0012)
      if (device.thermostatSystemMode == null) appendThermostatRead(commands, target, 0x001C)
      if (device.thermostatHeating == null) appendThermostatRead(commands, target, 0x0029)
      if (device.temperatureCelsius == null) appendThermostatRead(commands, target, 0x0000)
      if ((device.heatRange == null || device.thermostatConfiguredMin == null || device.thermostatConfiguredMax == null) &&
          (lastTrvConfigReadAt[key]?.let { now - it >= 900_000L } != false)) {
        for (attr in listOf(0x0003, 0x0004, 0x0015, 0x0016)) appendThermostatRead(commands, target, attr)
        lastTrvConfigReadAt[key] = now
      }
      val pidProfile = device.thermostatPidProfile
      val missingPid = pidProfile != null && device.thermostatPidEnabled == null
      val missingHysteresis = device.thermostatNativeHysteresis == null && device.thermostatPidEnabled != true
      val remoteMain = trvSensorLink(key, "main")
      val missingSensorSelection = device.supportsSonoffExternalThermometer &&
        device.thermostatSensorSelect == null &&
        (remoteMain != null || trvLinks()?.getBoolean("${key}_main_local", false) == true ||
          _state.value.devices.any { it.isTrvTemperatureSensor })
      val missingExternalValue = device.supportsSonoffExternalThermometer && remoteMain != null &&
        device.thermostatExternalCenti == null
      if (device.supportsSonoffHysteresis &&
          (missingPid || missingHysteresis || missingSensorSelection || missingExternalValue) &&
          now - (lastTrvBehaviorReadAt[key] ?: 0L) >= 900_000L) {
        if (missingPid) pidProfile?.let { appendThermostatRead(commands, target, it.attributeKey) }
        if (missingHysteresis) appendThermostatRead(commands, target, TRV_NATIVE_HYSTERESIS_KEY)
        if (missingSensorSelection) appendThermostatRead(commands, target, TRV_SENSOR_SELECT_KEY)
        if (missingExternalValue) appendThermostatRead(commands, target, TRV_EXTERNAL_TEMP_KEY)
        lastTrvBehaviorReadAt[key] = now
      }
      lastTrvHeatingReadAt[key] = now
      if (commands.size() > 0) publishBackgroundReads(commands)
      return
    }
    if (device.isTrvGen2) {
      // Only piggyback on incoming traffic. Besides RunningState, refresh
      // confirmed setpoint and mode so local knob changes reach SUPLA even
      // on devices/firmware that don't spontaneously report every attribute.
      val now = System.currentTimeMillis()
      val key = device.eui64.uppercase()
      if (device.thermostatPending.isEmpty() &&
          now - (lastTrvHeatingReadAt[key] ?: 0L) >= 60_000L) {
        thermostatDevice(device.eui64)?.let {
          lastTrvHeatingReadAt[key] = now
          val commands = JsonArray()
          if (device.lastClimateReportAtMs?.let { now - it >= 600_000L } != false)
            appendThermostatRead(commands, it, 0x0000)
          for (attribute in listOf(0x0012, 0x001C, 0x0029, TRV_CHILD_LOCK_KEY)) appendThermostatRead(commands, it, attribute)
          if (device.thermostatValveOpeningPercent == null && canReadValveOpening(device) &&
              valveOpeningReadAttempted.add(key))
            appendThermostatRead(commands, it, ZigbeeThermostatValvePosition.ATTRIBUTE_KEY)
          publishBackgroundReads(commands)
        }
      } else if (device.thermostatPending.isEmpty() &&
          device.thermostatSystemMode != null && device.thermostatSetpointCenti != null &&
          now - (lastTrvHeatingReadAt[key] ?: now) >= 5_000L &&
          now - (lastTrvConfigReadAt[key] ?: 0L) >= 300_000L) {
        // Discover the optional native algorithm/hysteresis independently
        // of opening the local thermostat dialog. Keep it a sparse exchange
        // triggered by actual battery-device traffic, not a radio polling loop.
        if (hasControllableCluster(device, "0xFC11") &&
            device.thermostatCalibrationUntilElapsedMs <= android.os.SystemClock.elapsedRealtime() &&
            (device.thermostatNativeHysteresis == null ||
              (device.thermostatPidProfile != null && device.thermostatPidEnabled == null) ||
              device.thermostatAutoWindow == ZigbeeTrvAutoWindowState.UNKNOWN) &&
            now - (lastTrvBehaviorReadAt[key] ?: 0L) >= 900_000L) {
          thermostatDevice(key)?.let {
            val commands = JsonArray()
            if (device.thermostatNativeHysteresis == null) appendThermostatRead(commands, it, TRV_NATIVE_HYSTERESIS_KEY)
            if (device.thermostatPidEnabled == null)
              device.thermostatPidProfile?.let { profile -> appendThermostatRead(commands, it, profile.attributeKey) }
            if (device.thermostatAutoWindow == ZigbeeTrvAutoWindowState.UNKNOWN)
              appendThermostatRead(commands, it, ZigbeeTrvAutoWindow.ATTRIBUTE_KEY)
            lastTrvBehaviorReadAt[key] = now
            lastTrvConfigReadAt[key] = now
            publishBackgroundReads(commands)
          }
          return
        }
        // Optional sensor settings are a separate exchange, only after the
        // basic state has been confirmed and a sensor is configured.
        val main = trvSensorLink(key, "main")
        val auxiliary = trvSensorLink(key, "temperature")
        val restoreLocal = trvLinks()?.getBoolean("${key}_main_local", false) == true &&
          device.thermostatSensorSelect != 0
        // Do not require an already saved link to discover source-selection
        // support: Cloud can offer the choice before a sensor is assigned.
        val discoverSource = device.thermostatSensorSelect == null &&
          hasControllableCluster(device, "0xFC11") &&
          _state.value.devices.any { it.isTrvTemperatureSensor }
        if (main != null || auxiliary != null || restoreLocal || discoverSource) {
          thermostatDevice(key)?.let {
            val commands = JsonArray()
            appendThermostatRead(commands, it, TRV_SENSOR_SELECT_KEY)
            if (main != null && device.thermostatSensorSelect != null)
              appendThermostatRead(commands, it, TRV_EXTERNAL_TEMP_KEY)
            lastTrvConfigReadAt[key] = now
            publishBackgroundReads(commands)
          }
        }
      }
      return
    }
    if (_state.value.mode != ZigbeeMode.COORDINATOR ||
        !_state.value.networkUp || !_state.value.gatewayConnected ||
        device.endpointId !in 1..240 || (device.kind != "sensor" && !device.isTrvWindowSensor)) return
    val now = System.currentTimeMillis()
    val needsTemp = DeviceCapabilityEngine.hasServerCluster(device, "0x0402") &&
      ZigbeeClimatePolicy.needsRead(ZigbeeClimatePolicy.temperature(device.temperatureCelsius),
        device.lastClimateReportAtMs, now)
    val needsHumidity = DeviceCapabilityEngine.hasServerCluster(device, "0x0405") &&
      ZigbeeClimatePolicy.needsRead(ZigbeeClimatePolicy.humidity(device.humidityPercent),
        device.lastHumidityReportAtMs, now)
    val needsContact = device.isTrvWindowSensor && contactReading(device) == null &&
      DeviceCapabilityEngine.hasServerCluster(device, "0x0500")
    if (!needsTemp && !needsHumidity && !needsContact) return
    val key = device.eui64.uppercase()
    val retryMs = if (needsTemp || needsHumidity) CLIMATE_READ_RETRY_MS else 30 * 60 * 1000L
    if (now - (lastClimateReadAttemptAt[key] ?: 0L) < retryMs) return
    lastClimateReadAttemptAt[key] = now
    val commands = JsonArray()
    for (cluster in listOfNotNull(
        if (needsTemp) "0x0402" else null,
        if (needsHumidity) "0x0405" else null,
        if (needsContact) "0x0500" else null)) {
      commands.add(JsonObject().put("command", "zcl global direction 0").put("postDelayMs", 30))
        .add(JsonObject().put("command", "zcl global read $cluster ${if (cluster == "0x0500") "0x0002" else "0x0000"}").put("postDelayMs", 30))
        .add(JsonObject().put("command",
          "plugin device-table send {${device.eui64}} ${device.endpointId}").put("postDelayMs", 150))
    }
    publishBackgroundReads(commands)
  }

  /** Opportunistic read of the standard battery percentage, not voltage.
   * Rate limited: sleepy Zigbee remotes may miss requests while asleep.
   */
  private fun requestBatteryPercent(device: ZigbeeDevice) {
    if (isDeviceRemovalBlocked(device)) return
    if (_state.value.mode != ZigbeeMode.COORDINATOR ||
        !_state.value.networkUp || !_state.value.gatewayConnected) return
    if (device.endpointId !in 1..240 || device.kind != "remote" ||
        !device.clusterSummary.contains("\"clusterId\":\"0x0001\"")) return
    val key = device.eui64.uppercase()
    val now = System.currentTimeMillis()
    if (now - (lastBatteryReadAttemptAt[key] ?: 0L) < 6 * 60 * 60 * 1000L) return
    lastBatteryReadAttemptAt[key] = now
    val commands = JsonArray()
      .add(JsonObject().put("command", "zcl global direction 0").put("postDelayMs", 30))
      .add(JsonObject().put("command", "zcl global read 0x0001 0x0021").put("postDelayMs", 30))
      .add(JsonObject().put("command", "plugin device-table send {${device.eui64}} ${device.endpointId}")
        .put("postDelayMs", 150))
    publishBackgroundReads(commands)
  }

  /**
   * Read-only firmware discovery for a paired Zigbee device. It does NOT start
   * an OTA transfer and does not request or flash an unverified image.
   */
  fun checkDeviceFirmware(eui64: String) {
    checkDeviceFirmwareInternal(eui64, false)
  }

  private fun checkDeviceFirmwareInternal(eui64: String, recovery: Boolean) {
    val device = _state.value.devices.firstOrNull { it.eui64.equals(eui64, true) } ?: return
    if (isDeviceRemovalBlocked(device)) return
    if (appContext?.let { ZigbeeOtaCatalog.pending(it, eui64)?.started } == true &&
        (!recovery || !otaRecoveryAllowed(device, System.currentTimeMillis()))) return
    if (_state.value.mode != ZigbeeMode.COORDINATOR ||
        !_state.value.gatewayConnected || !_state.value.networkUp ||
        device.endpointId !in 1..240 || (!recovery && device.reachable == false)) {
      updateDevice(eui64) { it.copy(firmwareCheckStatus = "Urządzenie lub koordynator Offline") }
      return
    }
    val otaEndpoint = device.endpointClusters.entries.firstOrNull { (ep, clusters) ->
      ep in 1..240 && runCatching {
        val array = JsonArray(clusters)
        (0 until array.size()).any { i ->
          val cluster = array.getJsonObject(i)
          cluster?.getString("clusterId")?.equals("0x0019", true) == true &&
            cluster.getString("clusterType")?.equals("Out", true) == true
        }
      }.getOrDefault(false)
    }?.key
    val supportsOta = otaEndpoint != null
    updateDevice(eui64) {
      it.copy(otaUpgradeCluster = supportsOta,
        firmwareCheckStatus = "Oczekiwanie na odpowiedź Zigbee…")
    }
    val commands = JsonArray()
      .add(JsonObject().put("command", "zcl global direction 0").put("postDelayMs", 30))
      .add(JsonObject().put("command", "zcl global read 0x0000 0x4000").put("postDelayMs", 30))
      .add(JsonObject().put("command", "plugin device-table send {${device.eui64}} ${device.endpointId}")
        .put("postDelayMs", 180))
    if (supportsOta) {
      // The OTA Upgrade cluster is CLIENT-side (Out) on the device.
      commands.add(JsonObject().put("command", "zcl global direction 1").put("postDelayMs", 30))
        .add(JsonObject().put("command", "zcl global read 0x0019 0x0002").put("postDelayMs", 30))
        .add(JsonObject().put("command", "plugin device-table send {${device.eui64}} $otaEndpoint")
          .put("postDelayMs", 180))
    }
    publish(commands)
    appendLog("-- Zigbee OTA: odczyt wersji ${device.eui64}, OTA cluster=$supportsOta --")
    SharedVertx.instance.setTimer(10_000L) {
      val current = _state.value.devices.firstOrNull { it.eui64.equals(eui64, true) }
      if (current?.firmwareCheckStatus == "Oczekiwanie na odpowiedź Zigbee…") {
        updateDevice(eui64) {
          it.copy(firmwareCheckStatus = "Brak odpowiedzi o wersji firmware (10 s)")
        }
      }
    }
  }

  /**
   * ADB-only, read-only OTA snapshot. It never issues Image Notify or
   * starts an OTA transfer. Responses from cluster 0x0019 are recorded
   * separately by handleZclResponse.
   */
  fun logOtaDiagnosticSnapshot(eui64: String) {
    val device = _state.value.devices.firstOrNull {
      it.eui64.equals(eui64, ignoreCase = true)
    }
    if (device == null) {
      Log.i("ZigbeeOtaDiag", "Brak sparowanego urządzenia: $eui64")
      return
    }
    val summary = "EUI=${device.eui64}, node=${device.nodeId}, " +
      "endpoint=${device.endpointId}, gateway=${_state.value.gatewayConnected}, " +
      "networkUp=${_state.value.networkUp}, mode=${_state.value.mode}, " +
      "otaCluster=${device.otaUpgradeCluster}, fileVersion=${device.firmwareFileVersion}, " +
      "firmwareStatus=${device.firmwareCheckStatus}, " +
      "manufacturerCode=${device.otaManufacturerCode}, imageType=${device.otaImageType}, " +
      "queryVersion=${device.otaQueryFileVersion}, queryStatus=${device.otaQueryStatus}"
    Log.i("ZigbeeOtaDiag", summary)
    deviceEvent(device.eui64, "Diagnostyka OTA ADB: $summary")
    Log.i("ZigbeeOtaDiag",
      "TRYB ODCZYTU. Nie wysłano notify. Pusty magazyn OTA nie został potwierdzony.")
  }

  private val lastOtaImageNotifyTestAt = mutableMapOf<String, Long>()
  private val otaCleanupInFlight = mutableSetOf<String>()

  /**
   * One-shot OTA discovery test for any paired Zigbee device exposing the
   * client OTA Upgrade cluster. No firmware is loaded or transmitted by this
   * method. Must be called explicitly via the permission-protected ADB receiver.
   */
  fun testOtaImageNotify(eui64: String) {
    sendOtaImageNotify(eui64, false)
  }

  /** A fresh Query Next Image is required for a newly downloaded eWeLink archive. */
  internal fun requestFreshOtaIdentity(eui64: String): Boolean = sendOtaImageNotify(eui64, true)

  private fun sendOtaImageNotify(eui64: String, fresh: Boolean): Boolean {
    if (appContext?.let { ZigbeeOtaCatalog.pending(it, eui64)?.started } == true) return false
    val device = _state.value.devices.firstOrNull {
      it.eui64.equals(eui64, ignoreCase = true)
    }
    if (device == null || !eui64.matches(Regex("[0-9A-Fa-f]{16}"))) {
      Log.w("ZigbeeOtaDiag", "Image Notify TEST odmowa: nieznane urządzenie $eui64")
      return false
    }
    if (_state.value.mode != ZigbeeMode.COORDINATOR ||
      !_state.value.gatewayConnected || !_state.value.networkUp ||
      endpoint == null || gatewayId == null || device.reachable == false) {
      Log.w("ZigbeeOtaDiag", "Image Notify TEST odmowa: Zigbee Offline")
      return false
    }
    val supportsOta = device.endpointClusters.any { (ep, clusters) ->
      ep in 1..240 && runCatching {
        val array = JsonArray(clusters)
        (0 until array.size()).any { i ->
          val cluster = array.getJsonObject(i)
          cluster?.getString("clusterId")?.equals("0x0019", true) == true &&
            cluster.getString("clusterType")?.equals("Out", true) == true
        }
      }.getOrDefault(false)
    }
    if (!supportsOta) {
      Log.w("ZigbeeOtaDiag", "Image Notify TEST odmowa: brak potwierdzonego klastra OTA Out")
      return false
    }
    if (fresh && (device.otaPendingVersion != null || appContext?.let { ZigbeeOtaCatalog.pending(it, eui64) } != null)) return false
    val now = System.currentTimeMillis()
    if (now - (lastOtaImageNotifyTestAt[eui64.uppercase()] ?: 0L) < 60_000L) {
      Log.w("ZigbeeOtaDiag", "Image Notify TEST: limit 1 powiadomienie / 60 s")
      return false
    }
    lastOtaImageNotifyTestAt[eui64.uppercase()] = now
    if (fresh) updateDevice(eui64) {
      it.copy(otaQueryFileVersion = null, otaQueryStatus = "Oczekiwanie na świeże zapytanie OTA")
    }

    // OEM MQTT dispatcher decodes the EUI64 followed by six arguments:
    // sourceEndpoint, payloadType, jitter, manufacturerCode, imageType, fileVersion.
    // payloadType=0 advertises no specific image/version; jitter=100.
    // The Zigbee OTA storage is NEVER written by this test.
    val command = "plugin ota-server notify {${device.eui64}} 1 0 100 0 0 0"
    Log.i("ZigbeeOtaDiag", "Image Notify TEST sending to ${device.eui64}; " +
      "payloadType=0, jitter=100, no firmware file")
    deviceEvent(device.eui64, "OTA Image Notify TEST: wysłano żądanie przez MQTT")
    publishCommand(command, 0)
    return true
  }

  /**
   * Request OTA only after a verified image has been staged in the existing
   * OEM OTA directory. Sending commands is NOT proof of transfer or completion.
   */
  @Synchronized
  internal fun requestOtaTransfer(candidate: ZigbeeOtaCatalog.Candidate): Boolean {
    if (gatewayMaintenance) return false
    val device = _state.value.devices.firstOrNull {
      it.eui64.equals(candidate.eui64, true)
    } ?: return false
    val current = _state.value
    if (current.mode != ZigbeeMode.COORDINATOR || !current.gatewayConnected ||
        !current.networkUp || endpoint == null || gatewayId == null ||
        isDeviceRemovalBlocked(device) || !ZigbeeOtaCatalog.canStart(device, candidate))
      return false
    // Never notify the device unless the exact selected image is registered.
    val context = appContext ?: return false
    val staged = ZigbeeOtaCatalog.pending(context, candidate.eui64) ?: return false
    if (staged.started || staged.source != candidate.source || staged.fileVersion != candidate.fileVersion)
      return false
    val cmd = JsonArray()
      .add(JsonObject().put("command", "plugin ota-storage-common reload")
        .put("postDelayMs", 2000))
      .add(JsonObject().put("command", "plugin ota-server notify {" +
        device.eui64 + "} 1 3 100 " + candidate.manufacturerCode + " " +
        candidate.imageType + " " + candidate.fileVersion)
        .put("postDelayMs", 0))
    ZigbeeOtaCatalog.recordStarted(context, candidate)
    otaMqttOffsetAt.remove(device.eui64.uppercase())
    otaRateSamples.remove(device.eui64.uppercase())
    otaRatePublishedAt.remove(device.eui64.uppercase())
    SharedVertx.instance.runOnContext { refreshOtaLogReader() }
    updateDevice(device.eui64) {
      it.copy(otaCleanupStatus = "Oczekiwanie na czujnik",
        otaManufacturerCode = candidate.manufacturerCode,
        otaImageType = candidate.imageType,
        otaRequestedOffset = null,
        otaBytesSent = null, otaLastBlockAtMs = null, otaRateBytesPerSecond = null,
        otaLastOffsetAtMs = null, otaUpgradeEndAtMs = null,
        otaImageSize = ZigbeeOtaCatalog.stagedImageSize(context, device.eui64))
    }
    appendLog("-- Zigbee OTA: żądanie reload + Image Notify " + device.eui64 +
      ", obraz " + candidate.source + " " + candidate.fileVersion +
      ". Transfer i wynik wymagają potwierdzenia przez koordynator. --")
    publish(cmd)
    return true
  }

  /**
   * Manual retry only after 10 minutes without an Image Block/Page Request.
   * Reuses the existing staged OTA file and sends ONE Image Notify only.
   * The shared persisted startedAtMs imposes the same cooldown after retries.
   */
  @Synchronized
  internal fun retryOtaNotify(eui64: String): Boolean {
    if (gatewayMaintenance) return false
    val context = appContext ?: return false
    val current = _state.value
    val device = current.devices.firstOrNull {
      it.eui64.equals(eui64, ignoreCase = true)
    } ?: return false
    val pending = ZigbeeOtaCatalog.pending(context, eui64) ?: return false
    val elapsedMs = System.currentTimeMillis() - pending.startedAtMs
    if (!pending.started || pending.startedAtMs <= 0L ||
        elapsedMs < 10 * 60_000L ||
        device.otaRequestedOffset != null || device.otaBytesSent != null ||
        device.otaPendingVersion != pending.fileVersion ||
        current.mode != ZigbeeMode.COORDINATOR ||
        !current.gatewayConnected || !current.networkUp ||
        endpoint == null || gatewayId == null ||
        device.reachable == false ||
        device.otaManufacturerCode == null || device.otaImageType == null ||
        ZigbeeOtaCatalog.stagedImageSize(context, eui64) == null)
      return false
    // Do not re-notify if the currently reported firmware matches the image.
    if (device.firmwareFileVersion == pending.fileVersion ||
        device.otaQueryFileVersion == pending.fileVersion) return false

    val cmd = "plugin ota-server notify {" + device.eui64 + "} 1 3 100 " +
      device.otaManufacturerCode + " " + device.otaImageType + " " +
      pending.fileVersion
    ZigbeeOtaCatalog.recordRetry(context, pending)
    updateDevice(eui64) {
      it.copy(otaCleanupStatus = "Ponowiono Image Notify; oczekiwanie na czujnik")
    }
    publishCommand(cmd, 0)
    deviceEvent(eui64, "OTA: ręczne ponowienie Image Notify po 10 min")
    return true
  }

  /**
   * Persist the staged image so confirmation works after UI close/restart.
   * Staging does NOT mean that the device accepted any OTA blocks.
   */
  internal fun noteOtaStaged(candidate: ZigbeeOtaCatalog.Candidate) {
    val context = appContext ?: return
    ZigbeeOtaCatalog.recordStaged(context, candidate)
    val key = candidate.eui64.uppercase()
    val device = _state.value.devices.firstOrNull { it.eui64.equals(key, true) }
    val previous = device?.firmwareBuildId ?: "0x" + candidate.installedVersion.toString(16).uppercase().padStart(8, '0')
    // Basic swBuildId can confirm SONOFF only when the old live OTA number and
    // old build independently establish the encoding, and the target agrees.
    val expectedBuild = if (device?.manufacturerName.equals("SONOFF", true) &&
        sonoffOtaBuild(candidate.installedVersion) == device?.firmwareBuildId &&
        sonoffOtaBuild(candidate.fileVersion) == candidate.readableVersion)
      candidate.readableVersion else null
    context.getSharedPreferences("zigbee_ota_completion_v1", Context.MODE_PRIVATE).edit()
      .remove("${key}_success").putString("${key}_previous", previous)
      .putString("${key}_target", candidate.readableVersion)
      .putString("${key}_expected_build", expectedBuild)
      .putLong("${key}_target_number", candidate.fileVersion).apply()
    updateDevice(candidate.eui64) {
      it.copy(otaPendingVersion = candidate.fileVersion,
        otaSuccessVersion = null, otaPreviousVersion = previous,
        otaCleanupStatus = "Plik OTA przygotowany; oczekiwanie na rozpoczęcie",
        otaRequestedOffset = null,
        otaBytesSent = null, otaLastBlockAtMs = null, otaRateBytesPerSecond = null,
        otaLastOffsetAtMs = null, otaUpgradeEndAtMs = null,
        otaImageSize = ZigbeeOtaCatalog.stagedImageSize(context, candidate.eui64))
    }
  }

  /** User-confirmed withdrawal of the exact image; not proof of client abort. */
  internal fun cancelOta(eui64: String, finishUnconfirmed: Boolean = false, onResult: (String, Boolean) -> Unit) {
    val context = appContext ?: return onResult("Brak kontekstu OTA.", false)
    val key = eui64.uppercase()
    val pending = ZigbeeOtaCatalog.pending(context, key)
      ?: return onResult("Brak zapisanego OTA.", false)
    val device = _state.value.devices.firstOrNull { it.eui64.equals(key, true) }
    if (!pending.started || device == null ||
        (if (finishUnconfirmed) !otaConfirmationTimedOut(device, System.currentTimeMillis()) else device.otaUpgradeEndAtMs != null) ||
        !_state.value.gatewayConnected || endpoint == null || gatewayId == null)
      return onResult("Anulowanie niedostępne.", false)
    synchronized(otaCleanupInFlight) {
      if (!otaCleanupInFlight.add(key)) return onResult("Trwa kończenie OTA.", false)
    }
    Thread({
      val result = ZigbeeOtaCatalog.removeStaged(context, key, explicitCancel = true)
      SharedVertx.instance.runOnContext {
        if (result.removed) {
          otaFileRemoved(key, if (finishUnconfirmed) "OTA zakończone bez potwierdzenia wersji" else "Wycofano plik OTA; stan czujnika niepotwierdzony")
          checkDeviceFirmware(key)
        }
        synchronized(otaCleanupInFlight) { otaCleanupInFlight.remove(key) }
        onResult(result.message, result.removed)
      }
    }, "zigbee-ota-cancel").start()
  }

  /** Refresh the OEM OTA storage after a confirmed removal. */
  internal fun otaFileRemoved(eui64: String, message: String) {
    otaProbes.remove(eui64.uppercase())
    otaSessionSeenAt.remove(eui64.uppercase())
    otaRateSamples.remove(eui64.uppercase())
    otaRatePublishedAt.remove(eui64.uppercase())
    updateDevice(eui64) {
      it.copy(otaPendingVersion = null, otaCleanupStatus = message,
        otaRequestedOffset = null, otaImageSize = null,
        otaBytesSent = null, otaLastBlockAtMs = null, otaRateBytesPerSecond = null,
        otaLastOffsetAtMs = null, otaUpgradeEndAtMs = null)
    }
    if (_state.value.gatewayConnected && endpoint != null && gatewayId != null) {
      publishCommand("plugin ota-storage-common reload", 0)
      deviceEvent(eui64, "Magazyn OTA: wysłano polecenie reload po usunięciu pliku")
    }
  }

  /**
   * Accept ONLY a fresh, directly received device firmware version matching
   * the pending target. Never confirm OTA from restored SharedPreferences or
   * from Image Notify / an APS ACK alone.
   */
  private fun sonoffOtaBuild(value: Long): String? {
    if (value !in 0x1000L..0x9999L) return null
    val hex = value.toString(16)
    if (!hex.all { it in '0'..'9' }) return null
    return "${hex[0]}.${hex[1]}.${hex.substring(2).toInt()}"
  }

  internal fun acknowledgeOtaSuccess(eui64: String) {
    val key = eui64.uppercase()
    appContext?.getSharedPreferences("zigbee_ota_completion_v1", Context.MODE_PRIVATE)
      ?.edit()?.remove("${key}_success")?.apply()
    updateDevice(key) { it.copy(otaSuccessVersion = null) }
  }

  private fun onOtaBuildObserved(eui64: String, build: String) {
    val context = appContext ?: return
    val key = eui64.uppercase()
    val pending = ZigbeeOtaCatalog.pending(context, key) ?: return
    val prefs = context.getSharedPreferences("zigbee_ota_completion_v1", Context.MODE_PRIVATE)
    if (pending.started && prefs.getLong("${key}_target_number", -1L) == pending.fileVersion &&
        prefs.getString("${key}_expected_build", null) == build)
      onOtaFirmwareVersionObserved(key, pending.fileVersion)
  }

  private fun onOtaFirmwareVersionObserved(eui64: String, observed: Long) {
    val context = appContext ?: return
    val pending = ZigbeeOtaCatalog.pending(context, eui64) ?: return
    if (!pending.started || pending.fileVersion != observed) return
    val key = eui64.uppercase()
    synchronized(otaCleanupInFlight) {
      if (!otaCleanupInFlight.add(key)) return
    }
    deviceEvent(key, "OTA: czujnik zgłosił oczekiwaną wersję " +
      "0x" + observed.toString(16).uppercase() + "; usuwanie pliku")
    updateDevice(key) { it.copy(otaCleanupStatus = "Potwierdzono wersję; usuwanie pliku OTA…") }
    Thread({
      val result = ZigbeeOtaCatalog.removeStaged(context, key,
        verifiedFirmwareVersion = observed)
      SharedVertx.instance.runOnContext {
        if (result.removed) {
          val prefs = context.getSharedPreferences("zigbee_ota_completion_v1", Context.MODE_PRIVATE)
          val matchingTarget = prefs.getLong("${key}_target_number", -1L) == observed
          val version = (if (matchingTarget) prefs.getString("${key}_target", null) else null)
            ?: ("0x" + observed.toString(16).uppercase().padStart(8, '0'))
          val previous = if (matchingTarget) prefs.getString("${key}_previous", null) else null
          prefs.edit().putString("${key}_success", version)
            .putString("${key}_previous", previous).apply()
          otaFileRemoved(key, "OTA potwierdzone; " + result.message)
          updateDevice(key) { it.copy(otaSuccessVersion = version, otaPreviousVersion = previous) }
          checkDeviceFirmware(key)
        }
        else updateDevice(key) { it.copy(otaCleanupStatus = result.message) }
        synchronized(otaCleanupInFlight) { otaCleanupInFlight.remove(key) }
      }
    }, "zigbee-ota-cleanup").start()
  }

  /** Re-evaluate known devices when the local Z2S database changes. */
  fun refreshDeviceCatalog() {
    val context = appContext ?: return
    _state.value = _state.value.copy(devices = _state.value.devices.map { device ->
      val model = device.modelId
      val manufacturer = device.manufacturerName
      val match = if (!model.isNullOrBlank() && !manufacturer.isNullOrBlank())
        Z2sDeviceCatalog.find(context, model, manufacturer) else null
      val features = if (model != null && manufacturer != null)
        Z2mDeviceCatalog.features(context, model, manufacturer) else emptySet()
      val kind = classifyDriver(match?.driver, features).let {
        if (it == "unknown" && (DeviceCapabilityEngine.hasServerCluster(device, "0x0402") ||
            DeviceCapabilityEngine.hasServerCluster(device, "0x0405"))) "sensor"
        else if (it == "unknown" && runCatching {
            hasClientOnOff(JsonArray(device.clusterSummary))
          }.getOrDefault(false)) "remote" else it
      }
      device.copy(
        z2sDriver = match?.driver,
        z2mFeatures = features,
        z2sEnergyProfile = if (model != null && manufacturer != null) Z2sDeviceCatalog.profile(context, model, manufacturer)?.energyProfile else null,
        kind = kind,
        canToggle = kind == "actuator" && runCatching {
          supportsLocalOnOff(JsonArray(device.clusterSummary), knownActuator = true)
        }.getOrDefault(false),
        on = if (kind == "actuator") device.on else false,
      ).let(::withCapabilityPlan)
    })
    _state.value.devices.forEach {
      ensureRemoteEventMode(it)
      requestBatteryPercent(it)
    }
  }

  private fun handleDevicesPayload(payload: String) {
    runCatching {
      val root = JsonObject(payload)
      val devicesArray = root.getJsonArray("devices") ?: return
      // Only a complete, well-formed coordinator snapshot can prove absence.
      val snapshot = mutableSetOf<String>()
      val tableStates = mutableMapOf<String, Int>()
      for (i in 0 until devicesArray.size()) {
        val entry = devicesArray.getJsonObject(i) ?: return
        val raw = entry.getJsonObject("deviceEndpoint")?.getString("eui64") ?: return
        val key = raw.removePrefix("0x").removePrefix("0X").uppercase()
        if (!key.matches(Regex("[0-9A-F]{16}"))) return
        snapshot.add(key)
        ZigbeeTableState.parse(entry.getValue("deviceState"))?.let { state ->
          tableStates[key] = ZigbeeTableState.mergeEndpoints(tableStates[key], state)
        }
      }
      if (_state.value.mode == ZigbeeMode.COORDINATOR && _state.value.gatewayConnected &&
          _state.value.networkUp && _state.value.pairingEndTimeMs == null) {
        for (device in _state.value.devices) {
          val key = device.eui64.uppercase()
          if (key in snapshot) {
            missingSnapshots.remove(key)
          } else if ((missingSnapshots.merge(key, 1) { a, b -> a + b } ?: 0) >= 2) {
            completeDeviceRemoval(key)
          }
        }
      } else {
        missingSnapshots.clear()
      }
      for (i in 0 until devicesArray.size()) {
        val deviceObj = devicesArray.getJsonObject(i) ?: continue
        val endpointObj = deviceObj.getJsonObject("deviceEndpoint") ?: continue
        val rawEui64 = endpointObj.getString("eui64") ?: continue
        val eui64 = rawEui64.removePrefix("0x").removePrefix("0X")
        val clusters = endpointObj.getJsonArray("clusterInfo") ?: JsonArray()
        val nodeId = deviceObj.getString("nodeId")
        val endpointId = endpointObj.getInteger("endpoint") ?: 1
        addOrKeepDevice(eui64,
          reportedField(deviceObj, endpointObj, "modelId", "modelID", "model", "modelIdentifier"),
          reportedField(deviceObj, endpointObj, "manufacturerName", "manufacturer", "manufacturerCodeName"),
          clusters.encode(), nodeId, endpointId, tableStates[eui64.uppercase()])
        val observed = _state.value.devices.firstOrNull { it.eui64.equals(eui64, true) } ?: continue
        if (isDeviceRemovalBlocked(observed)) continue
        ensureRemoteEventMode(observed)
        requestBatteryPercent(observed)
        // The OEM gateway may deliver the node address in the table snapshot
        // after devicejoined. Finish the pending one-time interview then.
        val key = eui64.uppercase()
        if (identityInterviews.contains(key) &&
            _state.value.devices.any { it.eui64.equals(eui64, true) } &&
            identityInterviews.remove(key)) {
          snapshotIdentityAttempts.add(key)
          requestDeviceIdentity(eui64)
        } else if (_state.value.mode == ZigbeeMode.COORDINATOR &&
            _state.value.networkUp && !pendingIdentityReads.containsKey(key) &&
            snapshotIdentityAttempts.add(key) &&
            _state.value.devices.any { it.eui64.equals(eui64, true) &&
              (it.modelId.isNullOrBlank() || it.manufacturerName.isNullOrBlank()) }) {
          // A single opportunistic recovery read from a naturally received
          // device-table snapshot. Never request a snapshot via 'lm get devices'
          // (it was implicated in an EZSP 0x28 reset loop).
          appendLog("-- jednorazowa próba identyfikacji już sparowanego urządzenia $eui64 --")
          requestDeviceIdentity(eui64)
        }
      }
    }.onFailure { Log.w(TAG, "Could not parse devices payload: $payload", it) }
  }

  /** A single new device announcing itself right after pairing - different topic/shape than the bulk "devices" snapshot above. */
  private fun handleDeviceJoined(payload: String) {
    runCatching {
      val root = JsonObject(payload)
      val endpointObj = root.getJsonObject("deviceEndpoint") ?: return
      val rawEui64 = endpointObj.getString("eui64") ?: return
      val eui64 = rawEui64.removePrefix("0x").removePrefix("0X")
      val clusters = endpointObj.getJsonArray("clusterInfo") ?: JsonArray()
      val newPairing = _state.value.pairingEndTimeMs?.let { it > System.currentTimeMillis() } == true &&
        _state.value.devices.none { it.eui64.equals(eui64, true) }
      addOrKeepDevice(eui64,
        reportedField(root, endpointObj, "modelId", "modelID", "model", "modelIdentifier"),
        reportedField(root, endpointObj, "manufacturerName", "manufacturer", "manufacturerCodeName"),
        clusters.encode(), root.getString("nodeId"), endpointObj.getInteger("endpoint") ?: 1)
      appendLog("-- nowe urządzenie dołączyło: $eui64 --")
      if (!newPairing) confirmDeviceReachable(eui64)
      if (newPairing) {
        appContext?.let { ZigbeeCloudRegistry.allowFreshPairing(it, eui64) }
        queueAutoBind(eui64)
      }
      _state.value.devices.firstOrNull { it.eui64.equals(eui64, true) }
        ?.let { ensureRemoteEventMode(it); requestBatteryPercent(it); requestMissingClimate(it) }
      _state.value = _state.value.copy(justJoinedEui64 = eui64)
      // Track real join events, including devices first seen in a table snapshot.
      // Do not close immediately: later endpoints may still be discovered.
      recordPairingJoin(eui64)
      // A new pairing is the ideal time to query the Basic Cluster.
      // Do not automatically query old devices or on any MQTT reconnect.
      val key = eui64.uppercase()
      val device = _state.value.devices.firstOrNull { it.eui64.equals(eui64, true) }
      if (device != null &&
          (device.modelId.isNullOrBlank() || device.manufacturerName.isNullOrBlank()) &&
          identityInterviews.add(key)) {
        SharedVertx.instance.setTimer(500L) {
          if (_state.value.mode == ZigbeeMode.COORDINATOR && _state.value.networkUp &&
              _state.value.devices.any { it.eui64.equals(eui64, true) } &&
              identityInterviews.remove(key)) {
            appendLog("-- automatyczna identyfikacja przy parowaniu: $eui64 --")
            requestDeviceIdentity(eui64)
          }
        }
      }
    }.onFailure { Log.w(TAG, "Could not parse devicejoined payload: $payload", it) }
  }

  /**
   * Silicon Labs Zigbee gateway publishes Read Attributes results to
   * gw/{gateway}/zclresponse. OEM bridges may vary; unknown payloads are
   * kept in diagnostic history rather than treated as valid manufacturer IDs.
   */
  /** Mark only positively received device traffic as proof of availability. */
  private fun confirmDeviceReachable(eui64: String) {
    val key = eui64.uppercase()
    val device = _state.value.devices.firstOrNull { it.eui64.equals(eui64, true) } ?: return
    val now = System.currentTimeMillis()
    val prefs = appContext?.getSharedPreferences(ZIGBEE_MONITOR_PREFS, Context.MODE_PRIVATE)
    if (now - (prefs?.getLong("${key}_seen", 0L) ?: 0L) >= 60_000L) {
      prefs?.edit()?.putLong("${key}_seen", now)?.apply()
    }
    deviceProbePendingAt.remove(key)
    deviceProbeFailures.remove(key)
    if (offlineProbeRetries.remove(key) != null) {
      // A returning device no longer needs a queued offline probe.
      gatewaySession?.backgroundReads?.entries?.removeAll {
        it.value.eui == key && it.value.allowOffline && it.value.onSent != null
      }
    }
    if (device.reachable != true) gatewaySession?.backgroundTargetPause?.remove(key)
    // A packet can arrive while a Leave request is still in flight. It
    // updates the last-heard timestamp, but not the removal/table state.
    val reachable = !ZigbeeTableState.blocksCommunication(device.deviceTableState)
    if (device.reachable != reachable || device.lastSeenAtMs != now) {
      updateDevice(eui64) { it.copy(reachable = reachable, lastSeenAtMs = now) }
    }
    if (reachable && device.reachable != true && !isDeviceRemovalBlocked(device) &&
        device.kind == "actuator" && device.canToggle && !monitorSettings(device).batteryPowered) {
      // A genuine report or join restores availability without waiting for a probe.
      // Refresh each supported state once, paced and lower priority than control.
      val commands = JsonArray()
      fun read(cluster: Int, attr: Int) {
        commands.add(JsonObject().put("command", "zcl global direction 0").put("postDelayMs", 30))
          .add(JsonObject().put("command", "zcl global read ${relayHex(cluster)} ${relayHex(attr)}").put("postDelayMs", 40))
          .add(JsonObject().put("command", "plugin device-table send {${device.eui64}} ${device.endpointId}").put("postDelayMs", 150))
      }
      read(6, 0)
      if (hasControllableCluster(device, "0x0008")) read(8, 0)
      if (hasControllableCluster(device, "0x0300")) {
        read(0x0300, 8)
        val capabilities = device.colorCapabilities
        if (capabilities == null || (capabilities and 0x10) != 0) read(0x0300, 7)
        if (capabilities == null || (capabilities and 0x08) != 0) {
          read(0x0300, 3); read(0x0300, 4)
        }
        if (capabilities == null || (capabilities and 0x01) != 0) {
          read(0x0300, 0); read(0x0300, 1)
        }
      }
      publishBackgroundReads(commands)
    }
  }

  /**
   * Monitor awake, mains-powered actuators only. A silent remote or sleeping
   * sensor is not evidence of disconnection. Read the On/Off attribute on the
   * discovered application endpoint; require three unanswered probes before
   * changing status to Offline.
   */
  private fun checkMainsDeviceReachability() {
    if (_state.value.mode != ZigbeeMode.COORDINATOR ||
        !_state.value.gatewayConnected || !_state.value.networkUp) return
    val now = System.currentTimeMillis()
    for (device in _state.value.devices) {
      val settings = monitorSettings(device)
      val key = device.eui64.uppercase()
      if (isDeviceRemovalBlocked(device) || device.otaPendingVersion != null) continue
      if (settings.batteryPowered) {
        val seen = device.lastSeenAtMs
          ?: appContext?.getSharedPreferences(ZIGBEE_MONITOR_PREFS, Context.MODE_PRIVATE)
            ?.getLong("${key}_seen", 0L)?.takeIf { it > 0L }
        if (seen != null && now - seen >= settings.intervalMinutes * 60_000L &&
            device.reachable != false) {
          updateDevice(device.eui64) { it.copy(reachable = false) }
          appendLog("-- Zigbee Offline: ${device.eui64}, brak aktywności ${settings.intervalMinutes} min --")
        }
        continue
      }
      if (device.endpointId !in 1..240) continue
      val pending = deviceProbePendingAt[key]
      if (pending != null) {
        if (now - pending < DEVICE_PROBE_TIMEOUT_MS) continue
        deviceProbePendingAt.remove(key)
        val missed = (deviceProbeFailures[key] ?: 0) + 1
        deviceProbeFailures[key] = missed
        if (missed >= settings.missedAttempts && device.reachable != false) {
          updateDevice(device.eui64) { it.copy(reachable = false) }
          appendLog("-- Zigbee Offline: ${device.eui64}, brak odpowiedzi na $missed zapytania --")
        }
      }
      val lastSent = deviceProbeLastSentAt[key] ?: 0L
      val failures = deviceProbeFailures[key] ?: 0
      val offline = device.reachable == false || failures >= settings.missedAttempts
      val interval = settings.intervalSeconds * 1_000L
      if (offline) {
        // Count actual offline transmissions, not online misses or queued reads.
        // Begin a new cycle when the device is first detected offline.
        val elapsed = android.os.SystemClock.elapsedRealtime()
        val retry = offlineProbeRetries.getOrPut(key) { OfflineProbeRetry(0, elapsed) }
        val retryInterval = when (retry.attempts) {
          0 -> OFFLINE_PROBE_FIRST_MS
          1 -> OFFLINE_PROBE_SECOND_MS
          else -> OFFLINE_PROBE_REPEAT_MS
        }
        if (elapsed - retry.anchor < retryInterval) continue
      } else {
        offlineProbeRetries.remove(key)
        if (now - lastSent < interval) continue
      }
      // Spontaneous reports prove availability. Do not poll an awake device
      // that has already spoken within the configured/report grace period.
      val recentReport = if (device.kind == "actuator" && device.canToggle)
        device.hvacRelayReportAtMs else device.lastSeenAtMs
      if (!offline && recentReport?.let {
          now - it in 0L until maxOf(interval, REPORT_GRACE_MS)
        } == true) continue
      val probeCluster = if (device.kind == "actuator" && device.canToggle) "0x0006" else "0x0000"
      val probeAttribute = if (probeCluster == "0x0006") "0x0000" else "0x0004"
      val commands = JsonArray()
        .add(JsonObject().put("command", "zcl global direction 0").put("postDelayMs", 30))
        .add(JsonObject().put("command", "zcl global read $probeCluster $probeAttribute").put("postDelayMs", 30))
        .add(JsonObject().put("command", "plugin device-table send {${device.eui64}} ${device.endpointId}")
          .put("postDelayMs", 100))
      // Start the online/offline timeout only when the probe actually leaves
      // the background queue. Other reads never bypass the radio budget.
      publishBackgroundReads(commands, allowOfflineFirst = true, onFirstSent = {
        val sent = System.currentTimeMillis()
        deviceProbePendingAt[key] = sent
        deviceProbeLastSentAt[key] = sent
        if (offline) {
          offlineProbeRetries[key]?.let { retry ->
            offlineProbeRetries[key] = OfflineProbeRetry(
              (retry.attempts + 1).coerceAtMost(2), android.os.SystemClock.elapsedRealtime())
          }
        }
      })
    }
  }

  /** Gateway reports bytes sent; this is not proof of installation. */
  private fun handleOtaEvent(payload: String) {
    runCatching {
      val root = JsonObject(payload)
      if (root.getString("messageType") != "otaBlockSent") return
      val eui = root.getString("eui64")?.removePrefix("0x")?.removePrefix("0X")?.uppercase() ?: return
      if (!eui.matches(Regex("[0-9A-F]{16}"))) return
      val context = appContext ?: return
      val pending = ZigbeeOtaCatalog.pending(context, eui) ?: return
      if (!pending.started) return
      fun number(key: String): Long? {
        val raw = root.getValue(key)?.toString() ?: return null
        return if (raw.startsWith("0x", true)) raw.substring(2).toLongOrNull(16) else raw.toLongOrNull()
      }
      if (number("firmwareVersion") != pending.fileVersion) return
      val device = _state.value.devices.firstOrNull { it.eui64.equals(eui, true) } ?: return
      if (device.otaManufacturerCode != null && number("manufacturerId") != device.otaManufacturerCode.toLong()) return
      if (device.otaImageType != null && number("imageTypeId") != device.otaImageType.toLong()) return
      val size = ZigbeeOtaCatalog.stagedImageSize(context, eui) ?: return
      val bytes = number("bytesSent")?.takeIf { it >= 0L } ?: return
      val now = System.currentTimeMillis()
      updateDevice(eui) {
        it.copy(otaPendingVersion = pending.fileVersion, otaImageSize = size,
          otaBytesSent = bytes, otaLastBlockAtMs = if (it.otaUpgradeEndAtMs != null) it.otaLastBlockAtMs else now,
          otaCleanupStatus = if (it.otaUpgradeEndAtMs != null)
            "Oczekiwanie na potwierdzenie wersji" else "Przesyłanie firmware")
      }
    }.onFailure { Log.w(TAG, "Could not parse OTA event", it) }
  }

  /** LQI is reported on trafficreportevent, not on the ZCL command frame. */
  private fun handleTrafficReportEvent(payload: String) {
    runCatching {
      val root = JsonObject(payload.trim().replaceFirst(Regex("^\\d+\\|(?=\\{)"), ""))
      val messageType = root.getString("messageType")
      if (messageType == "messageSent" && root.getString("status").equals("0x72", true)) {
        gatewaySession?.let { session ->
          session.backgroundPausedUntil = maxOf(session.backgroundPausedUntil,
            android.os.SystemClock.elapsedRealtime() + BACKGROUND_READ_PAUSE_MS)
        }
      }
      if (messageType != "preMessageReceived") return
      val eui = root.getJsonObject("deviceEndpoint")?.getString("eui64")
        ?.removePrefix("0x")?.removePrefix("0X") ?: return
      val incomingDevice = _state.value.devices.firstOrNull { it.eui64.equals(eui, true) } ?: return
      if (incomingDevice.isThermostat) lastTrvFrameElapsed[eui.uppercase()] = android.os.SystemClock.elapsedRealtime()
      confirmDeviceReachable(eui)
      _state.value.devices.firstOrNull { it.eui64.equals(eui, true) }
        ?.let { requestMissingClimate(it) }
      val raw = when (val value = root.getValue("linkQuality")) {
        is Number -> value.toInt()
        is String -> if (value.startsWith("0x", true)) value.substring(2).toIntOrNull(16)
          else value.toIntOrNull()
        else -> null
      }?.takeIf { it in 0..255 } ?: return
      val percent = (raw * 100 + 127) / 255
      saveLastMeasurement(eui, signal = percent)
      _state.value = _state.value.copy(devices = _state.value.devices.map {
        if (it.eui64.equals(eui, true)) it.copy(signalPercent = percent) else it
      })
    }.onFailure { Log.w(TAG, "Bad Zigbee traffic report", it) }
  }

  /** Recovery reads are safe only after a reported end or a quiet OTA window.
   * After an app restart, observe a fresh quiet window before probing.
   */
  private fun otaQuietAnchor(device: ZigbeeDevice): Long? {
    val context = appContext ?: return null
    val p = ZigbeeOtaCatalog.pending(context, device.eui64) ?: return null
    if (!p.started) return null
    val seen = otaSessionSeenAt[device.eui64.uppercase()]?.takeIf { it.first == p.startedAtMs }?.second
      ?: return null
    return maxOf(p.startedAtMs, seen, device.otaLastBlockAtMs ?: 0L, device.otaLastOffsetAtMs ?: 0L)
  }

  private fun otaRecoveryAllowed(device: ZigbeeDevice, now: Long): Boolean {
    val quiet = otaQuietAnchor(device) ?: return false
    return device.otaUpgradeEndAtMs != null || now - quiet >= 600_000L
  }

  internal fun otaConfirmationTimedOut(device: ZigbeeDevice, now: Long): Boolean {
    val quiet = otaQuietAnchor(device) ?: return false
    val end = device.otaUpgradeEndAtMs
    return now - maxOf(quiet, end ?: 0L) >= 600_000L
  }

  internal fun retryOtaVersionRead(eui64: String): Boolean {
    val device = _state.value.devices.firstOrNull { it.eui64.equals(eui64, true) } ?: return false
    val now = System.currentTimeMillis()
    if (!otaConfirmationTimedOut(device, now) || !_state.value.gatewayConnected ||
        !_state.value.networkUp || endpoint == null || gatewayId == null) return false
    val key = eui64.uppercase()
    if (now - (otaProbes[key]?.at ?: 0L) < 10_000L) return false
    val p = appContext?.let { ZigbeeOtaCatalog.pending(it, key) } ?: return false
    otaProbes[key] = OtaProbe(p.startedAtMs, device.otaUpgradeEndAtMs ?: (otaQuietAnchor(device) ?: now), 3, now)
    checkDeviceFirmwareInternal(key, true)
    return true
  }

  private fun checkOtaConfirmationTimeouts() {
    val context = appContext ?: return
    if (!started || _state.value.mode != ZigbeeMode.COORDINATOR) return
    val now = System.currentTimeMillis()
    for (device in _state.value.devices) {
      val key = device.eui64.uppercase()
      val p = ZigbeeOtaCatalog.pending(context, key)
      if (p?.started != true) {
        otaSessionSeenAt.remove(key)
        otaProbes.remove(key)
        continue
      }
      if (otaSessionSeenAt[key]?.first != p.startedAtMs) {
        otaSessionSeenAt[key] = p.startedAtMs to now
        otaProbes.remove(key)
      }
      if (!_state.value.gatewayConnected || !_state.value.networkUp || endpoint == null || gatewayId == null) continue
      if (synchronized(otaCleanupInFlight) { key in otaCleanupInFlight }) continue
      val quiet = otaQuietAnchor(device) ?: continue
      val end = device.otaUpgradeEndAtMs
      val anchor = if (end != null) maxOf(end, quiet) else quiet
      val elapsed = now - anchor
      val delays = if (end != null) listOf(30_000L, 120_000L, 300_000L)
        else listOf(600_000L, 720_000L, 900_000L)
      val old = otaProbes[key]?.takeIf { it.session == p.startedAtMs && it.anchor == anchor }
      val attempt = old?.attempt ?: 0
      if (attempt < delays.size && elapsed >= delays[attempt] &&
          now - (old?.at ?: 0L) >= 10_000L && otaRecoveryAllowed(device, now)) {
        otaProbes[key] = OtaProbe(p.startedAtMs, anchor, attempt + 1, now)
        checkDeviceFirmwareInternal(key, true)
      }
    }
  }

  /** Follow only new native log lines while a persisted OTA is active.
   * Root access is confined to a read-only tail; no gateway restart or file changes.
   * Every RX frame must be immediately followed by its actual sender callback.
   */
  private fun refreshOtaLogReader() {
    val context = appContext
    val active = started && context != null && _state.value.mode == ZigbeeMode.COORDINATOR &&
      _state.value.devices.any { ZigbeeOtaCatalog.pending(context, it.eui64)?.started == true }
    if (!active) {
      if (otaLogProcess != null || otaLogStarting) stopOtaLogReader()
      return
    }
    if (otaLogProcess != null || otaLogStarting || System.currentTimeMillis() < otaLogRetryAt) return
    otaLogStarting = true
    val generation = ++otaLogGeneration
    Thread({
      var process: Process? = null
      try {
        val p = ProcessBuilder("su").redirectErrorStream(true).start()
        process = p
        p.outputStream.bufferedWriter().use {
          it.write("exec tail -n 0 -F /data/vensi/zigbee.log\n")
        }
        SharedVertx.instance.runOnContext {
          if (generation == otaLogGeneration && started) {
            otaLogProcess = p
            otaLogStarting = false
          } else p.destroy()
        }
        var frame: MatchResult? = null
        p.inputStream.bufferedReader().useLines { lines ->
          lines.forEach { line ->
            val previous = frame
            frame = otaNativeRx.matchEntire(line)
            val sender = otaNativeSender.matchEntire(line)
            if (previous != null && sender != null &&
                (previous.groupValues[1].toInt(16) and 0x0D) == 0x01) {
              val eui = sender.groupValues[1].uppercase()
              val cmd = "0x" + previous.groupValues[2]
              val data = previous.groupValues[3].replace(" ", "")
              SharedVertx.instance.runOnContext {
                if (generation == otaLogGeneration && started)
                  handleOtaClientFrame(eui, cmd, data, native = true)
              }
            }
          }
        }
      } catch (e: Exception) {
        Log.w(TAG, "OTA native log reader unavailable", e)
      } finally {
        process?.destroy()
        SharedVertx.instance.runOnContext {
          if (generation == otaLogGeneration) {
            otaLogProcess = null
            otaLogStarting = false
            otaLogRetryAt = System.currentTimeMillis() + 15_000L
          }
        }
      }
    }, "zigbee-ota-log").apply { isDaemon = true }.start()
  }

  private fun stopOtaLogReader() {
    otaLogGeneration++
    otaLogProcess?.destroy()
    otaLogProcess = null
    otaLogStarting = false
    otaLogRetryAt = 0L
  }

  /** Estimate net file progress over a 45-second window, not inter-line arrival
   * intervals: native stdout may deliver many OTA requests in one burst.
   * Keep one sample per second and publish at most every ten seconds.
   */
  private fun updateOtaRate(key: String, offset: Long, previousRate: Double?): Double? {
    val now = android.os.SystemClock.elapsedRealtime()
    val samples = otaRateSamples.getOrPut(key) { java.util.ArrayDeque<OtaRateSample>() }
    val last = samples.peekLast()
    if (last != null && offset < last.offset) {
      samples.clear()
      otaRatePublishedAt.remove(key)
    }
    val newest = samples.peekLast()
    if (newest == null || now - newest.at >= 1_000L) {
      samples.addLast(OtaRateSample(now, offset))
    }
    // Preserve the last sample at or before the 45-second boundary.
    while (samples.size > 2) {
      val iterator = samples.iterator()
      iterator.next()
      if (now - iterator.next().at < 45_000L) break
      samples.removeFirst()
    }
    val first = samples.peekFirst() ?: return null
    val elapsed = now - first.at
    if (elapsed < 45_000L) return null
    val published = otaRatePublishedAt[key]
    if (published != null && now - published < 10_000L) return previousRate
    otaRatePublishedAt[key] = now
    val bytes = offset - first.offset
    return if (bytes > 0L) bytes * 1000.0 / elapsed else null
  }

  private fun handleOtaClientFrame(eui: String, commandId: String, commandData: String, native: Boolean) {
    val device = _state.value.devices.firstOrNull { it.eui64.equals(eui, true) } ?: return
        // OTA Image Block/Page Request (0x03/0x04) asks for an offset in
        // the firmware file. This is a useful APPROXIMATE progress signal;
        // it does not prove that the coordinator delivered the block.
        if (
            (commandId.equals("0x03", true) || commandId.equals("0x04", true))) {
          val pending = appContext?.let { ZigbeeOtaCatalog.pending(it, eui) }
          if (pending?.started == true) {
            val hex = commandData
              .removePrefix("0x").removePrefix("0X").replace(" ", "")
            if (hex.length >= 28 && hex.length % 2 == 0 && hex.matches(Regex("[0-9a-fA-F]+"))) {
              val bytes = runCatching { hex.chunked(2).map { it.toInt(16) } }.getOrNull()
              if (bytes != null && bytes.size >= 13) {
                fun le(offset: Int, count: Int): Long {
                  var value = 0L
                  for (i in 0 until count)
                    value = value or (bytes[offset + i].toLong() shl (8 * i))
                  return value
                }
                val manufacturer = le(1, 2).toInt()
                val imageType = le(3, 2).toInt()
                val fileVersion = le(5, 4)
                val imageOffset = le(9, 4)
                val current = _state.value.devices.firstOrNull {
                  it.eui64.equals(eui, true)
                }
                val size = appContext?.let { ZigbeeOtaCatalog.stagedImageSize(it, eui) }
                if (current != null && fileVersion == pending.fileVersion &&
                    manufacturer == current.otaManufacturerCode &&
                    imageType == current.otaImageType &&
                    size != null && imageOffset < size) {
                  val now = System.currentTimeMillis()
                  val key = eui.uppercase()
                  if (native && now - (otaMqttOffsetAt[key] ?: 0L) < 15_000L) return
                  if (!native) otaMqttOffsetAt[key] = now
                  updateDevice(eui) {
                    val rate = updateOtaRate(key, imageOffset, it.otaRateBytesPerSecond)
                    it.copy(
                      otaPendingVersion = pending.fileVersion, otaImageSize = size,
                      otaRequestedOffset = imageOffset, otaLastOffsetAtMs = now,
                      otaRateBytesPerSecond = rate, otaUpgradeEndAtMs = null,
                      otaCleanupStatus = "Czujnik żąda fragmentów firmware"
                    )
                  }
                }
              }
            }
          }
        }
        // Upgrade End Request: success means client reports download/validation,
        // not that the new firmware is running. Leave the image until verified.
        if ( commandId.equals("0x06", true)) {
          val pending = appContext?.let { ZigbeeOtaCatalog.pending(it, eui) }
          val hex = commandData.removePrefix("0x")
            .removePrefix("0X").replace(" ", "")
          if (pending?.started == true && hex.length == 18 && hex.matches(Regex("[0-9a-fA-F]+"))) {
            val b = hex.chunked(2).map { it.toInt(16) }
            fun le(at: Int, count: Int): Long {
              var v = 0L
              for (i in 0 until count) v = v or (b[at + i].toLong() shl (8 * i))
              return v
            }
            if (le(1, 2).toInt() == device.otaManufacturerCode &&
                le(3, 2).toInt() == device.otaImageType && le(5, 4) == pending.fileVersion) {
              if (b[0] == 0) {
                if (device.otaUpgradeEndAtMs != null) return
                val now = System.currentTimeMillis()
                updateDevice(eui) { it.copy(otaUpgradeEndAtMs = now,
                  otaCleanupStatus = "Oczekiwanie na potwierdzenie wersji") }
                otaProbes.remove(eui.uppercase())
              } else {
                updateDevice(eui) { it.copy(otaCleanupStatus =
                  "Czujnik zgłosił błąd OTA: 0x" + b[0].toString(16).uppercase()) }
              }
            }
          }
        }

  }

  private fun handleZclResponse(payload: String) {
    runCatching {
      val root = JsonObject(payload.trim().replaceFirst(Regex("^\\d+\\|(?=\\{)"), ""))
      val endpointInfo = root.getJsonObject("deviceEndpoint")
      val eui = (endpointInfo?.getString("eui64") ?: root.getString("eui64"))
        ?.removePrefix("0x")?.removePrefix("0X") ?: return
      val device = _state.value.devices.firstOrNull { it.eui64.equals(eui, true) } ?: return
      confirmDeviceReachable(eui)
      if (isDeviceRemovalBlocked(device)) return
      // A real ZCL response/report is also a wake hint, even when the gateway
      // omits the separate trafficreportevent. Never use outgoing APS status.
      if (device.isThermostat)
        lastTrvFrameElapsed[eui.uppercase()] = android.os.SystemClock.elapsedRealtime()
      // Decode contact events before generic remote diagnostics. Persist only
      // confirmed IAS values; listeners of the independent flow see every change.
      if (device.isTrvWindowSensor || _contactReadings.value.containsKey(eui.uppercase())) {
        ZigbeeDeviceEngine.decodeIasContact(root, device.endpointId)?.let { open ->
          val now = System.currentTimeMillis()
          saveConfirmedAttribute(eui, "contact", if (open) 1 else 0)
          _contactReadings.update { it + (eui.uppercase() to ContactReading(open, now)) }
          recordTrvWindowContact(eui, open, now)
          _state.update { current ->
            current.copy(devices = current.devices.map {
              if (it.eui64.equals(eui, true) && !isDeviceRemovalBlocked(it))
                it.copy(contactOpen = open, hvacContactReportAtMs = now,
                  reachable = true, lastSeenAtMs = now) else it
            })
          }
          Log.d(TAG, "IAS contact ${eui.uppercase()}: ${if (open) "Otwarte" else "Zamknięte"}")
        }
      }
      if (device.isThermostat) {
        _state.value.devices.firstOrNull { it.eui64.equals(eui, true) }?.let { requestMissingClimate(it) }
      }
      // Only display real link-quality samples attached to this device; a
      // network-wide router-neighbor LQI value does not describe this remote.
      val quality = when (val value = root.getValue("lqi") ?: root.getValue("linkQuality")) {
        is Number -> value.toInt()
        is String -> if (value.startsWith("0x", true)) value.substring(2).toIntOrNull(16) else value.toIntOrNull()
        else -> null
      }?.takeIf { it in 0..255 }
      if (quality != null) {
        val percent = (quality * 100 + 127) / 255
        saveLastMeasurement(eui, signal = percent)
        _state.value = _state.value.copy(devices = _state.value.devices.map {
          if (it.eui64.equals(eui, true)) it.copy(signalPercent = percent) else it
        })
      }
      // Decode all device-specific ZCL events through the shared family engine.
      // An attribute report is not necessarily a button press: do not
      // translate it into a SUPLA ActionTrigger until its semantics are known.
      if (root.getBoolean("clusterSpecific", false) &&
          root.getValue("attributeId") == null) {
        val signal = ZigbeeDeviceEngine.decodeZcl(root)
        if (signal != null) {
          val summary = signal.describe()
          _state.value = _state.value.copy(devices = _state.value.devices.map {
            if (it.eui64.equals(eui, true)) it.copy(
              lastZigbeeSignal = summary,
              zigbeeSignalCount = it.zigbeeSignalCount + 1
            ) else it
          })
          deviceEvent(eui, "Zdarzenie Zigbee: $summary")
          appendLog("-- zdarzenie Zigbee ${device.eui64}: $summary --")
          decodeRemoteAction(device, signal)
        }
      }
      val cluster = root.getString("clusterId")?.removePrefix("0x")
        ?.toIntOrNull(16) ?: return
      receivePlugInching(root, eui, cluster)
      expertReceive(root, eui, cluster)
      if (cluster == 0x0019) {
        if (root.getBoolean("clusterSpecific", false)) {
          handleOtaClientFrame(eui, root.getString("commandId").orEmpty(),
            root.getString("commandData").orEmpty(), native = false)
        }
        val message = "OTA Zigbee RX eui=$eui cluster=0x0019 " +
          "command=${root.getString("commandId")} status=${root.getString("status")} " +
          "data=${root.getString("commandData")?.take(160)}"
        Log.i("ZigbeeOtaDiag", message)
        deviceEvent(eui, message)
        if (root.getString("commandId").equals("0x01", true) &&
          root.getBoolean("clusterSpecific", false)) {
          val parsed = ZigbeeOtaQueryDecoder.parse(root.getString("commandData"))
          if (parsed.query != null) {
            val query = parsed.query
            val changed = device.firmwareFileVersion != null && device.firmwareFileVersion != query.fileVersion
            if (changed) valveOpeningReadAttempted.remove(eui.uppercase())
            updateDevice(eui) {
              it.copy(
                otaManufacturerCode = query.manufacturerCode,
                otaImageType = query.imageType,
                otaQueryFileVersion = query.fileVersion,
                firmwareFileVersion = query.fileVersion,
                firmwareBuildId = if (changed) null else it.firmwareBuildId,
                thermostatValveOpeningPercent = if (changed) null else it.thermostatValveOpeningPercent,
                otaQueryStatus = parsed.detail
              )
            }
            saveFirmware(eui, otaVersion = query.fileVersion, clearBuild = changed)
            onOtaFirmwareVersionObserved(eui, query.fileVersion)
            if (changed) checkDeviceFirmware(eui)
            Log.i("ZigbeeOtaDiag",
              "ZWERYFIKOWANE Query Next Image: manufacturerCode=0x" +
                query.manufacturerCode.toString(16).uppercase().padStart(4, '0') +
                " imageType=0x" + query.imageType.toString(16).uppercase().padStart(4, '0') +
                " fileVersion=0x" + query.fileVersion.toString(16).uppercase().padStart(8, '0'))
          } else {
            // A malformed frame is not evidence that previously verified IDs changed.
            // Preserve IDs but mark the repeat query as unconfirmed.
            updateDevice(eui) {
              it.copy(otaQueryFileVersion = null, otaQueryStatus = parsed.detail)
            }
            Log.w("ZigbeeOtaDiag", "OTA Query rejected: ${parsed.detail}; raw payload untrusted")
          }
        }
      }
      // DefaultResponse (0x0B): command ID and Zigbee status. A successful
      // APS ack alone does not prove that MoveToColor changed the bulb.
      val commandData = root.getString("commandData").orEmpty().removePrefix("0x")
      if (cluster == 0x0300 && root.getString("commandId").equals("0x0B", true) &&
          commandData.length >= 4 && commandData.substring(0, 2).equals("07", true)) {
        val status = commandData.substring(2, 4)
        appendLog("-- RGB XY: żarówka ${device.eui64} odpowiedź MoveToColor status 0x$status --")
        if (!status.equals("00", true)) pendingRgbReadback.remove(device.eui64.uppercase())
      }
      val attribute = root.getString("attributeId")?.removePrefix("0x")
        ?.toIntOrNull(16) ?: return
      val parsedValue = (root.getString("attributeBuffer") ?: root.getString("value"))
        ?.let { raw ->
          if (raw.startsWith("0x", true)) {
            val bytes = raw.substring(2)
            // Attribute buffers are wire-order bytes (little-endian for
            // 16-bit Zigbee values such as XY, mired and capabilities).
            if (bytes.length == 4 && bytes.matches(Regex("[0-9a-fA-F]{4}"))) {
              val low = bytes.substring(0, 2).toInt(16)
              val high = bytes.substring(2, 4).toInt(16)
              low or (high shl 8)
            } else bytes.toIntOrNull(16)
          } else raw.toIntOrNull()
        }
      if (isSonoffMiniR2(device) && ZigbeeRelaySetting.entries.any { it.cluster == cluster && it.attribute == attribute }) {
        val setting = ZigbeeRelaySetting.entries.first { it.cluster == cluster && it.attribute == attribute }
        val sourceEndpoint = ZigbeeDeviceEngine.decodeZcl(root)?.endpoint
        if (sourceEndpoint == device.endpointId && parsedValue != null &&
            root.getString("status")?.let { it == "0" || it.equals("0x00", true) } != false) {
          updateDevice(eui) { it.copy(relaySettings = it.relaySettings + (setting.name to parsedValue)) }
          deviceEvent(eui, "Ustawienia SONOFF: ${setting.name} = $parsedValue")
        }
      }
      if (isSonoffEnergyPlug(device)) {
        val setting = PlugSetting.entries.firstOrNull { it.cluster == cluster && it.attribute == attribute }
        if (setting != null && ZigbeeDeviceEngine.decodeZcl(root)?.endpoint == device.endpointId &&
            parsedValue != null && parsedValue in setting.values &&
            root.getString("status")?.let { it == "0" || it.equals("0x00", true) } != false) {
          updateDevice(eui) { it.copy(plugSettings = it.plugSettings + (setting.name to parsedValue)) }
        }
      }
      // OEM sends the decoded attribute separately from the raw command frame;
      // decodeZcl normalizes an attribute-only response to Read Attributes Response.
      if (isSonoffEnergyPlug(device) && cluster == 0xFC11 && attribute == 0x7003 &&
          ZigbeeDeviceEngine.decodeZcl(root)?.isAttributeReadOrReport(device.endpointId) == true) {
        val ok = root.getString("status")?.let { it == "0" || it.equals("0x00", true) } != false
        val thresholds = if (ok) decodePlugThresholds(root.getString("attributeBuffer") ?: root.getString("value")) else null
        val requested = pendingPlugThresholds.remove(eui.uppercase())
        updateDevice(eui) { it.copy(plugThresholds = thresholds, plugThresholdStatus = when {
          thresholds == null -> "Brak poprawnego odczytu progów"
          requested == null -> "Odczytano progi z gniazdka"
          requested == thresholds -> "Zapis potwierdzony odczytem"
          else -> "Odczyt różni się od żądanych progów"
        }) }
        return
      }
      if (((cluster == 0x0702 && ZigbeeMetering.standardMetering(device)) ||
          (cluster == 0x0B04 && ZigbeeMetering.standardElectrical(device))) &&
          ZigbeeDeviceEngine.decodeZcl(root)?.isAttributeReadOrReport(device.endpointId) == true &&
          root.getString("status")?.let { it == "0" || it.equals("0x00", true) } != false) {
        val value = ZigbeeMetering.decode(cluster, attribute,
          root.getString("attributeBuffer") ?: root.getString("value"))
        if (value != null) {
          updateDevice(eui) { it.copy(
            plugMetering = it.plugMetering + (attribute to value),
            plugMeasurementTimes = it.plugMeasurementTimes +
              (attribute to android.os.SystemClock.elapsedRealtime())
          ) }
        }
        return
      }
      if (ZigbeeMetering.privateSonoff(device) && cluster == 0xFC11 &&
          attribute in plugAttributes && ZigbeeDeviceEngine.decodeZcl(root)?.endpoint == device.endpointId &&
          root.getString("status")?.let { it == "0" || it.equals("0x00", true) } != false) {
        val raw = root.getString("attributeBuffer") ?: root.getString("value")
        val value = raw?.let {
          if (it.startsWith("0x", true)) {
            val hex = it.substring(2)
            if (hex.matches(Regex("[0-9a-fA-F]{8}")))
              hex.chunked(2).reversed().joinToString("").toLongOrNull(16)
            else null
          } else it.toLongOrNull()
        }
        if (value != null && value in 0L..0xFFFFFFFEL)
          updateDevice(eui) { it.copy(
            plugMeasurements = it.plugMeasurements + (attribute to value),
            plugMeasurementTimes = it.plugMeasurementTimes +
              (attribute to android.os.SystemClock.elapsedRealtime())
          ) }
        return
      }
      // The native temperature-drop setting is independent of the IAS contact
      // and the local HVAC window policy. Only an attribute response confirms it.
      if (device.isTrvGen2 && cluster == ZigbeeTrvAutoWindow.CLUSTER && attribute == ZigbeeTrvAutoWindow.ATTRIBUTE &&
          ZigbeeDeviceEngine.decodeZcl(root)?.isAttributeReadOrReport(device.endpointId) == true) {
        val state = ZigbeeTrvAutoWindow.decode(root.getValue("status"), root.getValue("attributeDataType"),
          root.getValue("attributeBuffer") ?: root.getValue("value"))
        if (state != null) updateDevice(eui) { current ->
          val key = ZigbeeTrvAutoWindow.ATTRIBUTE_KEY
          val request = current.thermostatPending[key]
          val updated = current.copy(thermostatAutoWindow = state)
          when {
            state == ZigbeeTrvAutoWindowState.UNSUPPORTED -> updated.copy(
              thermostatPending = current.thermostatPending - key,
              thermostatWriteStatus = if (request != null) "Głowica nie obsługuje automatycznego wykrywania okna."
                else current.thermostatWriteStatus)
            request != null && ZigbeeTrvAutoWindow.confirms(state, request.value, request.sent) ->
              updated.copy(thermostatPending = current.thermostatPending - key, thermostatWriteStatus = null)
            else -> updated
          }
        }
        return
      }
      // A native PID mode is exposed only when the identified model returns its documented value.
      val pidProfile = device.thermostatPidProfile
      if (pidProfile != null && cluster == 0xFC11 && attribute == (pidProfile.attributeKey and 0xFFFF) &&
          ZigbeeDeviceEngine.decodeZcl(root)?.isAttributeReadOrReport(device.endpointId) == true) {
        val status = root.getString("status")
        if (status == null || status == "0" || status.equals("0x00", true)) {
          val value = parsedValue?.takeIf { pidProfile.decode(it) != null }
          if (device.isTrvGen1 && device.thermostatPidEnabled == true && pidProfile.decode(value) == false)
            lastTrvBehaviorReadAt.remove(eui.uppercase())
          updateDevice(eui) { current ->
            val request = current.thermostatPending[pidProfile.attributeKey]
            val updated = current.copy(thermostatPidMode = value)
            if (value != null && request != null && request.sent && request.value == value)
              updated.copy(thermostatPending = current.thermostatPending - pidProfile.attributeKey,
                thermostatWriteStatus = null)
            else updated
          }
        } else if (status.equals("0x86", true) || status == "134") {
          // Explicit UNSUPPORTED_ATTRIBUTE must not leave a stale switch enabled.
          updateDevice(eui) { current -> current.copy(thermostatPidMode = null,
            thermostatPending = current.thermostatPending - pidProfile.attributeKey) }
        }
        return
      }
      // SONOFF temperature_accuracy (FC11/6011 INT16): the valve opens
      // at target minus this positive hysteresis and closes at target.
      if (device.supportsSonoffHysteresis && cluster == 0xFC11 && attribute == 0x6011 &&
          ZigbeeDeviceEngine.decodeZcl(root)?.isAttributeReadOrReport(device.endpointId) == true) {
        val status = root.getString("status")
        if (status == null || status == "0" || status.equals("0x00", true)) {
          val signed = parsedValue?.let { if (it in 32768..65535) it - 65536 else it }
          val value = signed?.let { -it }?.takeIf { it in 20..100 && it % 20 == 0 }
          updateDevice(eui) { current ->
            val request = current.thermostatPending[TRV_NATIVE_HYSTERESIS_KEY]
            val updated = current.copy(thermostatNativeHysteresis = value)
            if (value != null && request?.sent == true && request.value == -value)
              updated.copy(thermostatPending = current.thermostatPending - TRV_NATIVE_HYSTERESIS_KEY,
                thermostatWriteStatus = null)
            else updated
          }
        } else if (status.equals("0x86", true) || status == "134") {
          updateDevice(eui) { it.copy(thermostatNativeHysteresis = null,
            thermostatPending = it.thermostatPending - TRV_NATIVE_HYSTERESIS_KEY) }
        }
        return
      }
      // TRV-ZBT firmware 1.1.6+: actual valve position, not a control command.
      // A genuine valid report can also confirm the feature before version discovery.
      if (ZigbeeThermostatValvePosition.supportsModel(device.manufacturerName, device.modelId) &&
          cluster == ZigbeeThermostatValvePosition.CLUSTER && attribute == ZigbeeThermostatValvePosition.ATTRIBUTE &&
          ZigbeeDeviceEngine.decodeZcl(root)?.isAttributeReadOrReport(device.endpointId) == true) {
        val status = root.getString("status")
        if (status == null || status == "0" || status.equals("0x00", true)) {
          val value = ZigbeeThermostatValvePosition.decode(
            root.getString("attributeBuffer") ?: root.getValue("value")?.toString(),
            root.getValue("attributeDataType")?.toString())
          updateDevice(eui) { it.copy(thermostatValveOpeningPercent = value) }
        } else if (status.equals("0x86", true) || status == "134") {
          updateDevice(eui) { it.copy(thermostatValveOpeningPercent = null) }
        }
        valveOpeningReadAttempted.add(eui.uppercase())
        return
      }
      // TRV-ZBT motor travel calibration result (read/report only, UINT8).
      if (device.isTrvGen2 && cluster == 0xFC11 && attribute == 0x6037 &&
          ZigbeeDeviceEngine.decodeZcl(root)?.isAttributeReadOrReport(device.endpointId) == true &&
          root.getString("status")?.let { it == "0" || it.equals("0x00", true) } != false) {
        if (parsedValue != null && parsedValue in 0..0xFE)
          updateDevice(eui) { it.copy(thermostatCalibrationStatus = parsedValue) }
        return
      }
      if (cluster == 0xFC11 && ((device.isTrvGen2 && attribute in listOf(0x0000, 0x600D, 0x600E)) ||
          (device.isTrvGen1 && device.supportsSonoffExternalThermometer && attribute in listOf(0x600D, 0x600E))) &&
          ZigbeeDeviceEngine.decodeZcl(root)?.isAttributeReadOrReport(device.endpointId) == true &&
          root.getString("status")?.let { it == "0" || it.equals("0x00", true) } != false) {
        val value = parsedValue
        val key = when (attribute) {
          0x0000 -> TRV_CHILD_LOCK_KEY
          0x600D -> TRV_EXTERNAL_TEMP_KEY
          else -> TRV_SENSOR_SELECT_KEY
        }
        if (value != null && when (key) {
            TRV_CHILD_LOCK_KEY -> value in 0..1
            TRV_EXTERNAL_TEMP_KEY -> value in 0..9990
            else -> value in 0..3
          }) updateDevice(eui) { current ->
          val request = current.thermostatPending[key]
          val updated = when (key) {
            TRV_CHILD_LOCK_KEY -> current.copy(thermostatChildLock = value == 1)
            TRV_EXTERNAL_TEMP_KEY -> current.copy(thermostatExternalCenti = value)
            else -> current.copy(thermostatSensorSelect = value)
          }
          if (request != null && request.sent && request.value == value)
            updated.copy(thermostatPending = current.thermostatPending - key, thermostatWriteStatus = null)
          else updated
        }
        return
      }
      // Standard Thermostat server attributes, independent of manufacturer.
      if (device.isThermostat && cluster == 0x0201 &&
          attribute in listOf(0x0000, 0x0012, 0x001C, 0x0029, 0x0003, 0x0004, 0x0015, 0x0016) &&
          ZigbeeDeviceEngine.decodeZcl(root)?.isAttributeReadOrReport(device.endpointId) == true &&
          root.getString("status")?.let { it == "0" || it.equals("0x00", true) } != false) {
        val raw = root.getString("attributeBuffer") ?: root.getString("value")
        val value = if (attribute == 0x001C) parsedValue else raw?.let(::decodeClimateRaw)
        if (value != null) {
          when (attribute) {
            0x0000 -> {
              val signed = if (value in 32768..65535) value - 65536 else value
              if (value != 0x8000 && signed in -27315..32767) {
                val celsius = signed / 100.0
                updateDevice(eui) { it.copy(temperatureCelsius = celsius, lastClimateReportAtMs = System.currentTimeMillis()) }
                saveClimate(eui, temperature = celsius)
              }
            }
            0x0003, 0x0004, 0x0015, 0x0016 -> {
              if (value in 0..32767) updateDevice(eui) { current ->
                when (attribute) {
                  0x0003 -> current.copy(thermostatAbsoluteMin = value)
                  0x0004 -> current.copy(thermostatAbsoluteMax = value)
                  0x0015 -> current.copy(thermostatConfiguredMin = value)
                  else -> current.copy(thermostatConfiguredMax = value)
                }
              }
            }
            0x0029 -> {
              // ThermostatRunningState bitmap: first/second heating-stage
              // bits; 0x8000 is also reported as idle by supported TRVs.
              if (value in 0..65535 && value != 0xFFFF) {
                val heating = (value and 0x0009) != 0
                updateDevice(eui) { it.copy(thermostatHeating = heating,
                  thermostatHeatingReadAtMs = System.currentTimeMillis()) }
              }
            }
            0x0012, 0x001C -> {
              if ((attribute == 0x0012 && value in (if (device.isTrvGen2) 500..3000 else 0..32767)) ||
                  (attribute == 0x001C && value in listOf(0, 1, 4))) {
                saveTrvState(eui, attribute, value)
                updateDevice(eui) { current ->
                  val request = current.thermostatPending[attribute]
                  val matches = request != null && request.sent && request.value == value
                  val updated = if (attribute == 0x0012) current.copy(thermostatSetpointCenti = value,
                    thermostatLastSetpointCenti = value, hvacSetpointReportAtMs = System.currentTimeMillis())
                    else current.copy(thermostatSystemMode = value, thermostatLastSystemMode = value,
                      hvacModeReportAtMs = System.currentTimeMillis())
                  if (matches) updated.copy(thermostatPending = current.thermostatPending - attribute,
                    thermostatWriteStatus = null)
                  else updated
                }
              }
            }
          }
        }
        return
      }
      // Temperature Measurement (0x0402) and Relative Humidity (0x0405),
      // MeasuredValue (0x0000), from device attribute reports/read responses.
      // No assumptions based on the model name or OTA firmware version.
      if ((cluster == 0x0402 || cluster == 0x0405) && attribute == 0x0000 &&
          root.getString("status")?.let { it == "0" || it.equals("0x00", true) } != false) {
        val raw = root.getString("attributeBuffer") ?: root.getString("value")
        val measured = raw?.let { decodeClimateRaw(it) }
        if (measured != null) {
          if (cluster == 0x0402) {
            val signed = if (measured in 0..65535 && measured >= 32768)
              measured - 65536 else measured
            if (measured != 0x8000 && signed in -27315..32767) {
              val celsius = signed / 100.0
              val timestamp = System.currentTimeMillis()
              updateDevice(eui) { it.copy(temperatureCelsius = celsius, lastClimateReportAtMs = timestamp) }
              saveClimate(eui, temperature = celsius)
              appendLog("-- Zigbee ${device.eui64}: temperatura ${celsius} °C --")
            }
          } else if (measured in 0..10000) {
            val humidity = measured / 100.0
            val timestamp = System.currentTimeMillis()
            updateDevice(eui) { it.copy(humidityPercent = humidity, lastHumidityReportAtMs = timestamp) }
            saveClimate(eui, humidity = humidity)
            appendLog("-- Zigbee ${device.eui64}: wilgotność ${humidity}% --")
          }
        }
        return
      }
      // OTA client CurrentFileVersion is a 32-bit little-endian uint.
      // Basic swBuildId is a Zigbee character string (length-prefixed).
      val firmwareResponseOk = root.getString("status")?.let {
        it == "0" || it.equals("0x00", true)
      } != false
      if (firmwareResponseOk && cluster == 0x0000 && attribute == 0x4000) {
        val raw = root.getString("attributeBuffer") ?: root.getString("value")
        val version = raw?.let { decodeZclString(it) }
        if (!version.isNullOrBlank()) {
          val changed = device.firmwareBuildId != null && device.firmwareBuildId != version
          if (changed) valveOpeningReadAttempted.remove(eui.uppercase())
          updateDevice(eui) {
            it.copy(firmwareBuildId = version,
              thermostatValveOpeningPercent = if (changed) null else it.thermostatValveOpeningPercent,
              firmwareCheckStatus = "Odczytano wersję firmware")
          }
          saveFirmware(eui, buildId = version)
          onOtaBuildObserved(eui, version)
          deviceEvent(eui, "Firmware swBuildId: $version")
        }
        return
      }
      if (firmwareResponseOk && cluster == 0x0019 && attribute == 0x0002) {
        val raw = root.getString("attributeBuffer") ?: root.getString("value")
        val version = raw?.let {
          if (it.startsWith("0x", true)) {
            val hex = it.substring(2)
            if (hex.length == 8 && hex.matches(Regex("[0-9a-fA-F]{8}"))) {
              hex.chunked(2).reversed().joinToString("").toLongOrNull(16)
            } else hex.toLongOrNull(16)
          } else it.toLongOrNull()
        }
        if (version != null && version in 0..0xFFFFFFFFL) {
          val changed = device.firmwareFileVersion != null && device.firmwareFileVersion != version
          if (changed) valveOpeningReadAttempted.remove(eui.uppercase())
          updateDevice(eui) {
            it.copy(firmwareFileVersion = version,
              firmwareBuildId = if (changed) null else it.firmwareBuildId,
              thermostatValveOpeningPercent = if (changed) null else it.thermostatValveOpeningPercent,
              otaQueryFileVersion = if (it.otaQueryFileVersion == version) version else null,
              otaUpgradeCluster = true,
              firmwareCheckStatus = "Odczytano wersję OTA")
          }
          saveFirmware(eui, otaVersion = version, clearBuild = changed)
          if (changed) checkDeviceFirmware(eui)
          onOtaFirmwareVersionObserved(eui, version)
          deviceEvent(eui, "OTA CurrentFileVersion: 0x${version.toString(16).uppercase().padStart(8, '0')}")
        }
        return
      }
      if (device.kind == "actuator" && root.getString("status")?.let {
          it == "0" || it.equals("0x00", true)
        } != false) {
        when {
          cluster == 0x0008 && attribute == 0x0000 && parsedValue != null && parsedValue in 0..254 -> {
            appendLog("-- RGB+CCT TRACE ZIGBEE RX eui=$eui LevelControl raw=$parsedValue " +
              "percent=${(parsedValue * 100 + 127) / 254}% before=${device.brightnessPercent}% " +
              "rgbMode=${device.rgbMode} --")
            saveConfirmedAttribute(eui, "level", (parsedValue * 100 + 127) / 254)
            updateDevice(eui) { it.copy(brightnessPercent = ((parsedValue * 100 + 127) / 254)) }
            return
          }
          cluster == 0x0300 && attribute == 0x400A && parsedValue != null -> {
            updateDevice(eui) { it.copy(colorCapabilities = parsedValue) }
            appendLog("-- Zigbee ${device.eui64}: ColorCapabilities=0x${parsedValue.toString(16)} --")
            return
          }
          cluster == 0x0300 && attribute == 0x0007 && parsedValue != null && parsedValue in 1..65279 -> {
            appendLog("-- RGB+CCT TRACE ZIGBEE RX eui=$eui colorTempMired=$parsedValue " +
              "before=${device.colorTemperatureMired} --")
            saveConfirmedAttribute(eui, "mired", parsedValue)
            updateDevice(eui) { it.copy(colorTemperatureMired = parsedValue) }
            return
          }
          // ZCL ColorMode: 0=Hue/Saturation, 1=XY, 2=Color temperature.
          // A physical controller or another Zigbee client can change this
          // independently of the SUPLA(t) UI.
          cluster == 0x0300 && attribute == 0x0008 && parsedValue != null && parsedValue in 0..2 -> {
            appendLog("-- RGB+CCT TRACE ZIGBEE RX eui=$eui colorMode=$parsedValue " +
              "rgbMode=${parsedValue != 2} before=${device.rgbMode} --")
            saveConfirmedAttribute(eui, "color_mode", parsedValue)
            updateDevice(eui) { it.copy(rgbMode = parsedValue != 2) }
            return
          }
          cluster == 0x0300 && attribute == 0x0000 && parsedValue != null && parsedValue in 0..254 -> {
            saveConfirmedAttribute(eui, "hue", parsedValue)
            updateDevice(eui) {
              it.copy(colorHue = parsedValue, selectedRgb =
                if (it.rgbMode && it.colorSaturation != null)
                  hsvColor(parsedValue, it.colorSaturation) else it.selectedRgb)
            }
            return
          }
          cluster == 0x0300 && attribute == 0x0001 && parsedValue != null && parsedValue in 0..254 -> {
            saveConfirmedAttribute(eui, "sat", parsedValue)
            updateDevice(eui) {
              it.copy(colorSaturation = parsedValue, selectedRgb =
                if (it.rgbMode && it.colorHue != null)
                  hsvColor(it.colorHue, parsedValue) else it.selectedRgb)
            }
            return
          }
          cluster == 0x0300 && attribute == 0x0003 && parsedValue != null && parsedValue in 0..65535 -> {
            updateDevice(eui) { it.copy(colorX = parsedValue) }
            checkRgbReadback(eui)
            return
          }
          cluster == 0x0300 && attribute == 0x0004 && parsedValue != null && parsedValue in 0..65535 -> {
            updateDevice(eui) { it.copy(colorY = parsedValue) }
            checkRgbReadback(eui)
            return
          }
        }
      }
      if (cluster == 0x0006 && attribute == 0x0000 &&
          device.kind == "actuator" && device.canToggle) {
        val raw = root.getString("attributeBuffer") ?: root.getString("value")
        val status = root.getString("status")
        if (status == null || status.equals("0x00", true) || status == "0") {
          val confirmedOn = when (raw?.lowercase()) {
            "0x00", "0" -> false
            "0x01", "1" -> true
            else -> null
          }
          if (confirmedOn != null) {
            val signal = ZigbeeDeviceEngine.decodeZcl(root)
            val source = signal?.endpoint
            val relayChannels = device.tileRelayEndpoints()
            val validChannelReport = source != null &&
              signal?.isAttributeReadOrReport(source) == true && source in relayChannels
            // Secondary endpoints must never replace the primary relay's cached value
            // or affect the existing Cloud/HVAC control path.
            if (relayChannels.size > 1 && source != null && source != device.endpointId) {
              if (validChannelReport) _state.update { current ->
                current.copy(devices = current.devices.map {
                  if (it.eui64.equals(eui, true))
                    it.copy(tileChannelStates = it.tileChannelStates + (source to confirmedOn)) else it
                })
              }
              return
            }
            if (device.kind == "actuator" && hasControllableCluster(device, "0x0300")) {
              appendLog("-- RGB+CCT TRACE ZIGBEE RX eui=$eui on=$confirmedOn before=${device.on} --")
            }
            saveConfirmedAttribute(eui, "on", if (confirmedOn) 1 else 0)
            _state.update { current ->
              current.copy(devices = current.devices.map {
                if (it.eui64.equals(eui, true)) it.copy(on = confirmedOn, confirmedOn = confirmedOn,
                  reachable = true, hvacRelayReportAtMs = System.currentTimeMillis(),
                  tileChannelStates = if (validChannelReport && source != null)
                    it.tileChannelStates + (source to confirmedOn) else it.tileChannelStates)
                else it
              })
            }
          }
        }
        return
      }
      if (cluster == 0x0001 && attribute == 0x0021) {
        // BatteryPercentageRemaining is in half-percent units (0..200).
        // 0xFF means unknown. Never calculate a percentage from voltage.
        val rawBattery = root.getString("attributeBuffer") ?: root.getString("value")
        val batteryValue = rawBattery?.let { raw ->
          val cleaned = raw.removePrefix("0x").removePrefix("0X")
          if (raw.startsWith("0x", true)) cleaned.toIntOrNull(16) else cleaned.toIntOrNull()
        }
        val percent = batteryValue?.takeIf { it in 0..200 }?.let { (it + 1) / 2 }
        if (percent != null) {
          saveLastMeasurement(eui, battery = percent)
          _state.value = _state.value.copy(devices = _state.value.devices.map {
            if (it.eui64.equals(eui, true)) it.copy(batteryPercent = percent) else it
          })
        }
        return
      }
      if (cluster == 0x0006 && attribute == 0x8004) {
        val status = root.getString("status")
        val rawMode = root.getString("attributeBuffer") ?: root.getString("value")
        if ((status == null || status.equals("0x00", true) || status == "0") &&
            (rawMode.equals("0x01", true) || rawMode.equals("0x3001", true) || rawMode == "1")) {
          appContext?.getSharedPreferences(ZIGBEE_EVENT_MODE_PREFS, Context.MODE_PRIVATE)
            ?.edit()?.putBoolean(device.eui64.uppercase(), true)?.apply()
          appendLog("-- pilot ${device.eui64}: potwierdzono tryb Event (0x8004 = 1) --")
          deviceEvent(device.eui64, "Tryb Event potwierdzony odczytem atrybutu 0x8004")
        } else {
          appendLog("-- pilot ${device.eui64}: odpowiedź 0x8004: status=$status, dane=$rawMode --")
        }
        return
      }
      if (cluster != 0x0000 || attribute !in listOf(0x0004, 0x0005)) return
      val raw = root.getString("attributeBuffer") ?: root.getString("value") ?: return
      val value = decodeZclString(raw)
      if (value.isNullOrBlank()) {
        identityStatus(device.eui64, "Odpowiedź ZCL: wartość identyfikatora pusta lub nieobsługiwana")
        deviceEvent(device.eui64, "Atrybut 0x${attribute.toString(16)}: nie udało się odczytać wartości: $raw")
        return
      }
      val updated = if (attribute == 0x0004) device.copy(manufacturerName = value)
        else device.copy(modelId = value)
      val currentDevice = updated.copy(
        identityReadStatus = "Odczytano " +
          (if (attribute == 0x0004) "producenta" else "model") + ": $value"
      )
      _state.value = _state.value.copy(devices = _state.value.devices.map {
        if (it.eui64.equals(eui, true)) currentDevice else it
      })
      saveIdentity(currentDevice)
      deviceEvent(eui, "Basic 0x0000 / 0x${attribute.toString(16).padStart(4,'0')}: $value")
      val complete = _state.value.devices.firstOrNull { it.eui64.equals(eui, true) }
      if (!complete?.modelId.isNullOrBlank() && !complete?.manufacturerName.isNullOrBlank()) {
        pendingIdentityReads.remove(eui.uppercase())
        refreshDeviceCatalog()
        _state.value.devices.firstOrNull { it.eui64.equals(eui, true) }
          ?.let { ensureRemoteEventMode(it); requestBatteryPercent(it) }
        identityStatus(eui, "Rozpoznano oba identyfikatory; sprawdzono bazę Z2S")
        deviceEvent(eui, "Dopasowanie Z2S: " +
          (_state.value.devices.firstOrNull { it.eui64.equals(eui, true) }?.z2sDriver
            ?: "brak definicji w bazie"))
      }
    }.onFailure { error ->
      Log.w(TAG, "Unrecognized ZCL response: $payload", error)
      appendLog("-- odpowiedź ZCL nierozpoznana: ${error.message} --")
    }
  }

  private fun decodeZclString(raw: String): String? {
    val trimmed = raw.trim()
    if (!trimmed.startsWith("0x", true)) return trimmed.takeIf { it.isNotBlank() }
    val hex = trimmed.substring(2)
    if (hex.length % 2 != 0 || !hex.matches(Regex("[0-9A-Fa-f]*"))) return null
    val data = hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    if (data.isEmpty()) return null
    // ZCL character string attributes are length-prefixed. The gateway may
    // report the full ZCL value or only the UTF-8 bytes.
    val count = data[0].toInt() and 0xFF
    val candidate = if (count != 0xFF && count == data.size - 1)
      data.copyOfRange(1, data.size) else data
    val str = candidate.toString(Charsets.UTF_8).trim().trimEnd(0.toChar())
    return str.takeIf { it.isNotEmpty() && it.all { c -> !Character.isISOControl(c) } }
  }

  private fun handleApsResponse(payload: String) {
    // APS delivery acknowledgements are diagnostic only. They are not proof
    // that Read Attributes Response has been returned by the Zigbee device.
    appendLog("-- APS odpowiedź: ${payload.take(900)} --")
    runCatching {
      val root = JsonObject(payload)
      val status = when (val raw = root.getValue("status")) {
        is Number -> raw.toInt()
        is String -> if (raw.startsWith("0x", true)) raw.substring(2).toIntOrNull(16) else raw.toIntOrNull()
        else -> null
      }
      val eui = root.getString("eui64")?.removePrefix("0x")?.removePrefix("0X")?.uppercase()
      val session = gatewaySession ?: return@runCatching
      val now = android.os.SystemClock.elapsedRealtime()
      if (status == 0x72) {
        session.backgroundPausedUntil = maxOf(session.backgroundPausedUntil, now + BACKGROUND_READ_PAUSE_MS)
      } else if (status == 0x66 && eui != null) {
        session.backgroundTargetPause[eui] = now + BACKGROUND_READ_PAUSE_MS
        // Discard the remainder of an unreachable target's read series.
        val iterator = session.backgroundReads.entries.iterator()
        while (iterator.hasNext()) if (iterator.next().value.eui == eui) iterator.remove()
      }
    }.onFailure { Log.w(TAG, "Unrecognized APS congestion status", it) }
  }

  private fun handleDeviceLeft(payload: String) {
    runCatching {
      val rawEui64 = JsonObject(payload).getString("eui64") ?: return
      val eui64 = rawEui64.removePrefix("0x").removePrefix("0X")
      appendLog("-- potwierdzenie DEVICE_LEFT: $eui64; oczekuję na tablicę bramki --")
      // OEM publishes this before saving; mark unavailable, never delete from
      // the app until complete snapshots confirm that the table entry is gone.
      updateDevice(eui64) { it.copy(deviceTableState = ZigbeeTableState.LEFT, reachable = false) }
      val session = gatewaySession
      for (delay in listOf(500L, 2_500L)) SharedVertx.instance.setTimer(delay) {
        if (gatewaySession === session && session != null) requestChipStatusRefresh()
      }
    }.onFailure { Log.w(TAG, "Could not parse deviceleft payload: $payload", it) }
  }

  private fun handleZdoResponse(payload: String) {
    runCatching {
      // The test bridge can prepend a log line number (e.g. 179|{...}).
      // Strip it only for a numeric prefix followed by a JSON object.
      val cleanPayload = payload.trim().replaceFirst(Regex("^\\d+\\|(?=\\{)"), "")
      val root = JsonObject(cleanPayload)
      val type = root.getString("zdoType") ?: root.getString("type") ?: root.getString("response") ?: ""
      if (expertReceiveZdo(root, type)) return
      val neighbors = root.getJsonArray("neighborTable")
      if (neighbors != null || type.contains("lqi", ignoreCase = true)) {
        val array = neighbors ?: JsonArray()
        val parsed = mutableListOf<RouterNeighbor>()
        for (i in 0 until array.size()) {
          val n = array.getJsonObject(i)
          val eui = (n.getString("eui64") ?: "").removePrefix("0x").removePrefix("0X")
          val node = n.getString("nodeId") ?: "-"
          val lqi = n.getInteger("lqi", 0)
          val bfText = n.getString("bitFields") ?: "0x0000"
          val bf = bfText.removePrefix("0x").removePrefix("0X").toIntOrNull(16) ?: 0
          val relationship = (bf shr 4) and 0x07
          if (eui.isNotBlank()) parsed += RouterNeighbor(eui, node, lqi, bfText, relationship)
        }
        _state.value = _state.value.copy(routerNeighbors = parsed, routerLqiLoading = false)
        appendLog("-- LQI Routera: ${parsed.size} wpisów sąsiadów --")
      } else if (type.contains("route", ignoreCase = true) || root.containsKey("routeTable")) {
        val routes = root.getJsonArray("routeTable")
        val count = routes?.size() ?: 0
        _state.value = _state.value.copy(
          routerRoutesLoading = false,
          routerRouteSummary = if (routes != null) "$count tras" else "Odpowiedź odebrana"
        )
      }
    }.onFailure {
      Log.w(TAG, "Could not parse ZDO response: $payload", it)
      _state.value = _state.value.copy(routerLqiLoading = false, routerRoutesLoading = false)
    }
  }

  /** Ack'd once the UI has shown/dismissed the "new device" confirmation banner. */
  fun clearJustJoinedNotice() {
    _state.value = _state.value.copy(justJoinedEui64 = null)
  }

  /** Creates a brand new Zigbee network, with this module as coordinator. */
  @Synchronized
  fun startAsCoordinator() {
    if (gatewayMaintenance) return
    val current = _state.value

    if (!current.gatewayConnected) {
      appendLog("-- BŁĄD: moduł Zigbee nie jest połączony, nie można utworzyć sieci --")
      return
    }

    // Nie pozwalaj zmieniać trybu, gdy moduł nadal należy do istniejącej sieci.
    // Najpierw użytkownik musi świadomie użyć "Opuść sieć".
    if (current.networkUp) {
      appendLog("-- BŁĄD: moduł jest już w sieci Zigbee; najpierw użyj 'Opuść sieć' --")
      return
    }

    if (current.pendingCoordinatorStartSince != null) {
      appendLog("-- tworzenie sieci koordynatora jest już w toku --")
      return
    }

    appendLog("-- wysyłam żądanie utworzenia nowej sieci Zigbee (koordynator) --")
    val attemptStartedAt = System.currentTimeMillis()
    _state.value = current.copy(
      mode = null,
      pendingRouterJoinSince = null,
      pendingCoordinatorStartSince = attemptStartedAt,
      ncpStackVersionUpdatedAt = null
    )
    publishCommand("plugin network-creator start 1", 0)

    // Same honesty guarantee as the Router path below: don't claim success
    // until a heartbeat actually confirms networkUp. 180s matches the same
    // standard window used for Router, for consistency - network creation
    // is normally much faster, but this stays generous rather than risk a
    // false failure.
    SharedVertx.instance.setTimer(180_000) {
      if (_state.value.pendingCoordinatorStartSince == attemptStartedAt) {
        appendLog("-- BŁĄD: brak potwierdzenia utworzenia sieci po 180s --")
        _state.value = _state.value.copy(pendingCoordinatorStartSince = null)
      }
    }
  }

  /**
   * Joins an existing Zigbee network as a router. The existing hub/
   * coordinator must have permit-joining ("open network") enabled at
   * roughly the same time for this to succeed. Call [leaveNetwork] first
   * if the module is already on a network (e.g. from previous testing).
   *
   * The tablet's original lmiot-efr32 does not expose the standard CLI
   * "plugin network-steering start 1" in its MQTT command dispatcher - a
   * modified test binary was built that replaces the "indicator light r"
   * command with "router join", routed to
   * emberAfPluginNetworkSteeringStart() in machine code. This means this
   * button currently requires that test binary to be running on the
   * tablet; it will silently do nothing against the original, unmodified
   * system binary.
   */
  /**
   * Ręczna ścieżka odzyskania Routera po utracie sieci.
   * Najpierw czyści stary stan członkostwa, potem po krótkiej przerwie
   * uruchamia normalny network steering.
   */
  @Synchronized
  fun rejoinAsRouter() {
    if (gatewayMaintenance) return
    val current = _state.value

    if (!current.gatewayConnected) {
      appendLog("-- BŁĄD: moduł Zigbee nie jest połączony, ponowne dołączenie nie zostało uruchomione --")
      return
    }

    if (current.networkUp) {
      appendLog("-- Router jest już połączony z siecią Zigbee --")
      return
    }

    if (current.pendingRouterJoinSince != null) {
      appendLog("-- żądanie ponownego dołączenia jako router jest już w toku --")
      return
    }

    appendLog("-- ponowne dołączenie Routera: opuszczam stary stan sieci --")
    publishCommand("network leave", 0)

    SharedVertx.instance.setTimer(1_000) {
      val latest = _state.value

      if (!latest.gatewayConnected) {
        appendLog("-- BŁĄD: utracono połączenie z modułem przed ponownym dołączeniem --")
        return@setTimer
      }

      if (latest.networkUp) {
        appendLog("-- Router odzyskał sieć przed ponownym steeringiem; pomijam router join --")
        return@setTimer
      }

      appendLog("-- ponowne dołączenie Routera: uruchamiam network steering --")
      val attemptStartedAt = System.currentTimeMillis()
      _state.value = latest.copy(
        mode = ZigbeeMode.ROUTER,
        pendingRouterJoinSince = attemptStartedAt,
        pendingCoordinatorStartSince = null,
        ncpStackVersionUpdatedAt = null
      )

      publishCommand("router join", 0)

      SharedVertx.instance.setTimer(180_000) {
        if (_state.value.pendingRouterJoinSince == attemptStartedAt) {
          appendLog("-- BŁĄD: brak potwierdzenia ponownego dołączenia do sieci po 180s --")
          _state.value = _state.value.copy(pendingRouterJoinSince = null)
        }
      }
    }
  }

  @Synchronized
  fun startAsRouter() {
    if (gatewayMaintenance) return
    val current = _state.value

    if (!current.gatewayConnected) {
      appendLog("-- BŁĄD: moduł Zigbee nie jest połączony, żądanie router join nie zostało wysłane --")
      return
    }

    // A heartbeat with networkUp=true BEFORE the request could otherwise be
    // mistaken for confirmation of this new router join. Require leaving the
    // old network first, exactly as described in the class documentation.
    if (current.networkUp) {
      appendLog("-- BŁĄD: moduł jest już w sieci Zigbee; najpierw opuść obecną sieć --")
      return
    }

    if (current.pendingRouterJoinSince != null) {
      appendLog("-- żądanie dołączenia jako router jest już w toku --")
      return
    }

    appendLog("-- wysyłam żądanie dołączenia jako router do istniejącej sieci (typ: scentralizowana) --")
    val attemptStartedAt = System.currentTimeMillis()
    _state.value = current.copy(mode = null, pendingRouterJoinSince = attemptStartedAt, pendingCoordinatorStartSince = null, ncpStackVersionUpdatedAt = null)
    publishCommand("router join", 0)

    // The module never ACKs this command directly - the only real signal
    // we get is a later heartbeat's networkUp flipping true. Without this
    // timeout, a rejected/failed join would leave the app waiting forever.
    // 180s matches the standard Zigbee "permit join" window most hubs
    // (Zigbee2MQTT included) use by default - a shorter timeout risked
    // reporting a false failure while the target network was still
    // legitimately open and the join simply hadn't completed yet.
    SharedVertx.instance.setTimer(180_000) {
      if (_state.value.pendingRouterJoinSince == attemptStartedAt) {
        appendLog("-- BŁĄD: brak potwierdzenia dołączenia do sieci po 180s, moduł mógł odrzucić żądanie (sprawdź czy \"permit join\" było włączone na hubie) --")
        _state.value = _state.value.copy(pendingRouterJoinSince = null)
      }
    }
  }

  /**
   * Leaves whatever network the module currently belongs to. The module
   * persists its network across app/tablet restarts, so this is needed
   * before switching between coordinator/router modes, or to fully reset.
   */
  fun showRouterChildren() {
    requestRouterLqi()
  }

  internal enum class CoordinatorRead(val label: String, val command: String?) {
    DEVICES("Device Table", null),
    CHILDREN("Child Table", "router children"),
    ROUTES("Route Table", "router routes")
  }
  internal data class CoordinatorResult(val rows: List<String>, val message: String, val time: Long)
  internal val coordinatorResults = MutableStateFlow<Map<CoordinatorRead, CoordinatorResult>>(emptyMap())
  internal val coordinatorReading = MutableStateFlow(false)

  internal fun readCoordinatorTables(read: CoordinatorRead? = null) {
    val s = _state.value
    if (s.mode != ZigbeeMode.COORDINATOR || !s.gatewayConnected || !s.networkUp ||
      gatewayMaintenance || coordinatorReading.value || s.pairingEndTimeMs != null ||
      s.pendingCoordinatorStartSince != null || s.pendingRouterJoinSince != null ||
      s.devices.any { it.otaPendingVersion != null } || s.autoBindProgress.any { !it.finished }) return
    val session = gatewaySession ?: return
    val reads = if (read == null) CoordinatorRead.values().toList() else listOf(read)
    coordinatorReading.value = true
    Thread({
      fun root(command: String): String {
        val proc = ProcessBuilder("su").redirectErrorStream(true).start()
        return try {
          proc.outputStream.bufferedWriter().use { it.write("exec sh -c '" + command + "'\n") }
          val output = proc.inputStream.bufferedReader().use { it.readText() }
          val code = proc.waitFor()
          check(code == 0) { "Odczyt nieudany (su: $code): ${output.trim().take(500)}" }
          output
        } finally { proc.destroy() }
      }
      fun result(item: CoordinatorRead, rows: List<String>, message: String) {
        coordinatorResults.value = coordinatorResults.value + (item to CoordinatorResult(rows, message, System.currentTimeMillis()))
      }
      try {
        for (item in reads) {
          try {
            if (item.command == null) {
              val rows = root("cat /data/vensi/device.txt").lineSequence().map { it.trim() }
                .filter { it.isNotEmpty() && !it.equals("ffffffff", true) }.toList()
              result(item, rows, "Wpisy endpointów: ${rows.size}")
              continue
            }
            val firstLine = root("wc -l < /data/vensi/zigbee.log").trim().toLong() + 1
            val command = item.command
            SharedVertx.instance.runOnContext {
              if (gatewaySession === session && _state.value.gatewayConnected)
                sendGatewayMessage(session, "gw/${session.id}/commands", JsonObject().put("commands",
                  JsonArray().add(JsonObject().put("command", command).put("postDelayMs", 1000))).encode())
            }
            var found: List<String>? = null
            var previousRoutes: List<String>? = null
            val rowPattern = Regex("""^\d+:\s+.*""")
            val headerPattern = if (item == CoordinatorRead.ROUTES)
              Regex("""^#\s+id\s+next\b.*""") else Regex("""^#\s+type\s+id\b.*""")
            for (attempt in 0 until 20) {
              Thread.sleep(1000)
              val lines = root("sed -n ${firstLine},2147483647p /data/vensi/zigbee.log").lines()
                .map { it.trim() }
              val start = lines.indexOfFirst { it.contains("Handling Commands Message:") && it.contains(command) }
              if (start < 0) continue
              val after = lines.drop(start + 1)
              val header = after.indexOfFirst { headerPattern.containsMatchIn(it) || (item == CoordinatorRead.CHILDREN && it.contains("framecounter", true) && it.contains("eui64", true)) }
              if (header < 0) continue
              val body = after.drop(header + 1).filter { it.isNotBlank() }
              val rows = body.takeWhile { rowPattern.matches(it) }
              if (item == CoordinatorRead.CHILDREN) {
                val summary = body.indexOfFirst { Regex("""\d+\s+of\s+\d+\s+entries\s+used""", RegexOption.IGNORE_CASE).containsMatchIn(it) }
                if (summary >= 0) {
                  found = body.take(summary).filter { rowPattern.matches(it) }
                  break
                }
              } else {
                if (body.size > rows.size || previousRoutes == rows) {
                  found = rows
                  break
                }
                previousRoutes = rows
              }
            }
            val rows = found
            if (rows == null) result(item, emptyList(), "Brak potwierdzonej odpowiedzi")
            else result(item, rows, "Liczba wpisów: ${rows.size}")
          } catch (e: Exception) { result(item, emptyList(), e.message ?: "Odczyt nieudany") }
        }
      } finally { coordinatorReading.value = false }
    }, "zigbee-coordinator-read").apply { isDaemon = true }.start()
  }

  fun showRouterNeighbors() {
    requestRouterLqi()
  }

  private fun requestRouterLqi() {
    val id = gatewayId
    if (!_state.value.gatewayConnected || id == null) {
      appendLog("-- BŁĄD: moduł Zigbee nie jest połączony --")
      return
    }
    _state.value = _state.value.copy(routerLqiLoading = true)
    appendLog("-- odczytuję tabelę sąsiadów/LQI Routera --")
    publishCommand("zdo mgmt-lqi {$id}", 0)
  }

  fun showRouterRoutes() {
    val id = gatewayId
    if (!_state.value.gatewayConnected || id == null) {
      appendLog("-- BŁĄD: moduł Zigbee nie jest połączony --")
      return
    }
    _state.value = _state.value.copy(routerRoutesLoading = true, routerRouteSummary = null)
    appendLog("-- odczytuję trasy Zigbee Routera --")
    publishCommand("router routes", 0)
    // Native printRouteTable() writes to the daemon's console, not MQTT.
    // Never leave the UI in an endless loading state if no MQTT response arrives.
    SharedVertx.instance.setTimer(5_000) {
      if (_state.value.routerRoutesLoading) {
        _state.value = _state.value.copy(
          routerRoutesLoading = false,
          routerRouteSummary = "Brak odpowiedzi MQTT"
        )
        appendLog("-- tabela tras została wypisana lokalnie; brak odpowiedzi MQTT dla aplikacji --")
      }
    }
  }

  @Synchronized
  fun leaveNetwork() {
    if (gatewayMaintenance) return
    gatewayStageStatus.value = null
    gatewayLastScan.value = emptyMap()
    appendLog("-- opuszczam obecną sieć --")
    identityInterviews.clear()
    snapshotIdentityAttempts.clear()
    pendingIdentityReads.clear()
    appContext?.getSharedPreferences(ZIGBEE_IDENTITY_PREFS, Context.MODE_PRIVATE)
      ?.edit()?.clear()?.apply()
    publishCommand("network leave", 0)
    _contactReadings.value = emptyMap()
    _state.value = _state.value.copy(
      networkUp = false,
      mode = null,
      devices = emptyList(),
      pendingRouterJoinSince = null,
      pendingCoordinatorStartSince = null,
      networkPanId = null,
      networkExtendedPanId = null,
      radioChannel = null,
      radioTxPower = null
    )
    persistMode(null)
  }

  /**
   * Opens this module's own network for new devices to join. Only
   * meaningful in COORDINATOR mode - in ROUTER mode, pairing new sensors
   * happens through your existing Zigbee hub, not this button.
   */
  private data class PairingDeviceSignature(
    val node: String, val model: String, val manufacturer: String,
    val endpoints: Map<Int, String>
  )

  private class PairingWindow(val endsAt: Long, val baseline: Set<String>) {
    val joined = mutableSetOf<String>()
    var signature: Map<String, PairingDeviceSignature>? = null
    var stableSince: Long = 0L
  }

  private var pairingWindow: PairingWindow? = null

  @Synchronized
  private fun recordPairingJoin(eui64: String) {
    val window = pairingWindow ?: return
    if (_state.value.pairingEndTimeMs != window.endsAt) return
    val key = eui64.uppercase()
    if (key.matches(Regex("[0-9A-F]{16}")) && key !in window.baseline) {
      window.joined.add(key)
    }
  }

  /**
   * The OEM reports endpoints individually, not an authoritative end-of-interview
   * event. Close only after a real new join, complete Basic identity and a usable
   * application endpoint, with 15 seconds of unchanged discovery data.
   * Incomplete/ambiguous discovery keeps the original 180-second window.
   */
  @Synchronized
  private fun checkPairingProgress(window: PairingWindow) {
    val current = _state.value
    if (pairingWindow !== window || current.pairingEndTimeMs != window.endsAt) return
    val now = System.currentTimeMillis()
    if (now >= window.endsAt) {
      finishPairing(window, "upłynęło 180 s")
      return
    }
    val fresh = current.devices.filter { it.eui64.uppercase() !in window.baseline }
    val signatures = mutableMapOf<String, PairingDeviceSignature>()
    val ready = current.gatewayConnected && current.networkUp &&
      current.mode == ZigbeeMode.COORDINATOR && window.joined.isNotEmpty() &&
      fresh.map { it.eui64.uppercase() }.toSet() == window.joined &&
      fresh.all { device ->
        val key = device.eui64.uppercase()
        val node = device.nodeId?.takeIf { it.isNotBlank() }
        val model = device.modelId?.takeIf { it.isNotBlank() }
        val manufacturer = device.manufacturerName?.takeIf { it.isNotBlank() }
        val clusters = device.endpointClusters[device.endpointId]
        val profile = if (model != null && manufacturer != null) appContext?.let {
          Z2sDeviceCatalog.profile(it, model, manufacturer)
        } else null
        val expectedEndpoints = profile?.endpoints?.map { it.id }.orEmpty()
        val validEndpoint = expectedEndpoints.all { device.endpointClusters.containsKey(it) } &&
          device.endpointId in 1..240 && clusters != null &&
          runCatching { JsonArray(clusters).size() > 0 }.getOrDefault(false)
        if (node == null || model == null || manufacturer == null || !validEndpoint ||
          pendingIdentityReads.containsKey(key) || identityInterviews.contains(key)) false
        else {
          signatures[key] = PairingDeviceSignature(node, model, manufacturer, device.endpointClusters.toMap())
          true
        }
      }
    if (!ready) {
      window.signature = null
      window.stableSince = 0L
      if (_state.value.pairingEarlyEndTimeMs != null)
        _state.value = _state.value.copy(pairingEarlyEndTimeMs = null)
    } else {
      val elapsed = android.os.SystemClock.elapsedRealtime()
      if (window.signature != signatures) {
        window.signature = signatures.toMap()
        window.stableSince = elapsed
        _state.value = _state.value.copy(pairingEarlyEndTimeMs = minOf(window.endsAt, now + 15_000L))
      } else if (elapsed - window.stableSince >= 15_000L) {
        finishPairing(window, "urządzenia rozpoznane; 15 s bez nowych endpointów")
        return
      }
    }
    SharedVertx.instance.setTimer(1000L) { checkPairingProgress(window) }
  }

  @Synchronized
  private fun finishPairing(window: PairingWindow, reason: String) {
    if (pairingWindow !== window || _state.value.pairingEndTimeMs != window.endsAt) return
    pairingWindow = null
    _state.value = _state.value.copy(pairingEndTimeMs = null, pairingEarlyEndTimeMs = null)
    publishCommand("plugin network-creator-security close-network", 0)
    appendLog("-- zakończono wyszukiwanie: $reason --")
  }

  // Shared local and Cloud pairing session. Keep the existing UI state.
  @Synchronized
  fun searchDevices() {
    if (gatewayMaintenance) return
    val current = _state.value
    if (current.mode != ZigbeeMode.COORDINATOR || !current.gatewayConnected || !current.networkUp) {
      appendLog("-- koordynator niegotowy do parowania --")
      return
    }
    if (current.devices.size >= MAX_DEVICES) {
      appendLog("-- osiągnięto limit urządzeń Zigbee --")
      return
    }
    if (current.pairingEndTimeMs?.let { it > System.currentTimeMillis() } == true) return
    appContext?.let { Z2sDeviceCatalog.requestRefreshIfDue(it) }
    appendLog("-- otwieram sieć do parowania na 180s --")
    val endsAt = System.currentTimeMillis() + 180_000L
    val window = PairingWindow(endsAt, current.devices.map { it.eui64.uppercase() }.toSet())
    pairingWindow = window
    _state.value = _state.value.copy(pairingEndTimeMs = endsAt, pairingEarlyEndTimeMs = null)
    publishCommand("plugin network-creator-security open-network", 100)
    SharedVertx.instance.setTimer(1000L) { checkPairingProgress(window) }
    // Keep the native permit-join refresh used by the existing coordinator.
    SharedVertx.instance.setTimer(150_000L) {
      if (_state.value.pairingEndTimeMs == endsAt) {
        publishCommand("plugin network-creator-security open-network", 100)
      }
    }
    SharedVertx.instance.setTimer(180_000L) {
      finishPairing(window, "upłynęło 180 s")
    }
  }

  /** Immediately closes permit-joining, ending the pairing window early. */
  @Synchronized
  fun cancelPairing() {
    appendLog("-- anuluję parowanie --")
    pairingWindow = null
    _state.value = _state.value.copy(pairingEndTimeMs = null, pairingEarlyEndTimeMs = null)
    publishCommand("plugin network-creator-security close-network", 0)
  }

  /**
   * Manual, read-only Zigbee Basic Cluster interview. CLI syntax is standard
   * EmberZNet, but response routing depends on the OEM MQTT bridge.
   * Triggered only after a new device joins, not on reconnect or from bulk
   * snapshots. OEM bridge response routing still requires verification.
   */
  fun requestDeviceIdentity(eui64: String) {
    if (_state.value.mode != ZigbeeMode.COORDINATOR || !_state.value.gatewayConnected) {
      appendLog("-- odczyt modelu: koordynator nie jest dostępny --")
      return
    }
    val device = _state.value.devices.firstOrNull { it.eui64 == eui64 } ?: return
    if (isDeviceRemovalBlocked(device)) return
    if (device.endpointId !in 1..240) {
      identityStatus(eui64, "Błąd: brak poprawnego endpointu")
      return
    }
    val destination = "{${device.eui64}} ${device.endpointId}"
    val commands = JsonArray()
      .add(JsonObject().put("command", "zcl global direction 0").put("postDelayMs", 30))
      .add(JsonObject().put("command", "zcl global read 0x0000 0x0004").put("postDelayMs", 30))
      .add(JsonObject().put("command", "plugin device-table send $destination").put("postDelayMs", 180))
      .add(JsonObject().put("command", "zcl global direction 0").put("postDelayMs", 30))
      .add(JsonObject().put("command", "zcl global read 0x0000 0x0005").put("postDelayMs", 30))
      .add(JsonObject().put("command", "plugin device-table send $destination").put("postDelayMs", 180))
    appendLog("-- Basic Cluster: czytam Manufacturer (0x0004) i Model (0x0005), " +
      "EUI64 ${device.eui64} endpoint ${device.endpointId}; czekam na zclresponse --")
    identityStatus(eui64, "Wysłano zapytania ZCL; oczekiwanie na odpowiedź MQTT")
    deviceEvent(eui64, "Wysłano: Basic 0x0000 / Manufacturer 0x0004 / Model 0x0005, EUI64 ${device.eui64} ep ${device.endpointId}")
    pendingIdentityReads[eui64.uppercase()] = System.currentTimeMillis()
    publish(commands)
    SharedVertx.instance.setTimer(10_000L) {
      if (pendingIdentityReads.remove(eui64.uppercase()) != null) {
        val current = _state.value.devices.firstOrNull { it.eui64.equals(eui64, true) }
        if (current != null && (current.modelId.isNullOrBlank() ||
            current.manufacturerName.isNullOrBlank())) {
          if (!current.identityReadStatus.startsWith("Odebrano możliwą")) {
            identityStatus(eui64, "Brak zidentyfikowanej odpowiedzi MQTT (10 s)")
          }
          deviceEvent(eui64, "Koniec okna odpowiedzi. " +
            "Nie uzyskano kompletnego Model ID i Manufacturer Name")
        }
      }
    }
  }

  fun toggleDevice(eui64: String) {
    val device = _state.value.devices.firstOrNull { it.eui64.equals(eui64, true) } ?: return
    setDeviceOn(eui64, !device.on)
  }

  /** Shared local / SUPLA Cloud command path. Never send to a remote or an offline device. */
  fun setDeviceOn(eui64: String, on: Boolean): Boolean {
    val device = _state.value.devices.firstOrNull { it.eui64.equals(eui64, true) } ?: return false
    if (isDeviceRemovalBlocked(device) || !device.canToggle || device.kind != "actuator" || device.reachable == false ||
        device.endpointId !in 1..240 || !_state.value.gatewayConnected || !_state.value.networkUp) {
      appendLog("-- Zigbee: ${device.eui64}, polecenie ON/OFF niedostępne (offline lub brak funkcji) --")
      return false
    }
    val commands = JsonArray()
      .add(JsonObject().put("command", if (on) "zcl on-off on" else "zcl on-off off").put("postDelayMs", 10))
      .add(JsonObject().put("command", "plugin device-table send {${device.eui64}} ${device.endpointId}").put("postDelayMs", 10))
    publish(commands)
    // Optimistic state is corrected by the next real Zigbee OnOff attribute report.
    updateDevice(device.eui64) { it.copy(on = on) }
    appendLog("-- Zigbee ${device.eui64}: ${if (on) "ON" else "OFF"} ep ${device.endpointId} --")
    return true
  }

  private fun hasControllableCluster(device: ZigbeeDevice, cluster: String): Boolean =
    runCatching {
      val array = JsonArray(device.endpointClusters[device.endpointId] ?: device.clusterSummary)
      (0 until array.size()).any { i ->
        val item = array.getJsonObject(i)
        item?.getString("clusterId")?.equals(cluster, true) == true &&
          item.getString("clusterType")?.equals("In", true) == true
      }
    }.getOrDefault(false)

  private fun commandableLight(eui64: String, cluster: String): ZigbeeDevice? {
    val device = _state.value.devices.firstOrNull { it.eui64.equals(eui64, true) } ?: return null
    if (isDeviceRemovalBlocked(device) || device.kind != "actuator" || device.reachable == false ||
        device.endpointId !in 1..240 || !device.canToggle ||
        !_state.value.gatewayConnected || !_state.value.networkUp ||
        !hasControllableCluster(device, cluster)) {
      appendLog("-- Zigbee ${device.eui64}: funkcja $cluster niedostępna (offline lub brak klastra) --")
      return null
    }
    return device
  }

  private fun thermostatDevice(eui64: String): ZigbeeDevice? {
    val state = _state.value
    if (!state.gatewayConnected || !state.networkUp || state.mode != ZigbeeMode.COORDINATOR ||
        endpoint == null || gatewayId == null || expertPending != null || autoBindActive != null ||
        state.pairingEndTimeMs?.let { it > System.currentTimeMillis() } == true ||
        state.devices.any { it.otaPendingVersion != null }) return null
    return state.devices.firstOrNull {
      it.eui64.equals(eui64, true) && it.isThermostat && !isDeviceRemovalBlocked(it) &&
        it.endpointId in 1..240 && hasControllableCluster(it, "0x0201")
    }
  }

  private val TRV_CHILD_LOCK_KEY = 0x10000
  private val TRV_EXTERNAL_TEMP_KEY = 0x1600D
  private val TRV_SENSOR_SELECT_KEY = 0x1600E
  private val TRV_CALIBRATION_STATUS_KEY = 0x16037
  private val TRV_NATIVE_HYSTERESIS_KEY = 0x16011
  private fun trvCluster(attribute: Int) = if (attribute >= 0x10000) "0xFC11" else "0x0201"
  private fun trvAttribute(attribute: Int) = relayHex(attribute and 0xFFFF)

  private fun trvLinks() = appContext?.getSharedPreferences("suplat_zigbee_trv_links_v1", Context.MODE_PRIVATE)

  internal fun trvSensorLink(eui: String, role: String): String? =
    trvLinks()?.getString("${eui.uppercase()}_$role", null)

  internal data class TrvHvacLinks(val master: String?, val source: String?, val pump: String? = null, val window: String? = null)

  internal fun trvHvacLinks(eui: String): TrvHvacLinks =
    TrvHvacLinks(trvSensorLink(eui, "master"), trvSensorLink(eui, "source"), trvSensorLink(eui, "pump"), trvSensorLink(eui, "window"))

  private fun masterLinks(): Map<String, String> = trvLinks()?.all.orEmpty()
    .mapNotNull { (key, value) ->
      if (key.endsWith("_master") && value is String) key.removeSuffix("_master") to value else null
    }.toMap()

  @Synchronized private fun forgetTrvHvacRelations(eui: String) {
    val prefs = trvLinks() ?: return
    val edit = prefs.edit()
    for ((key, value) in prefs.all) {
      if (listOf("_master", "_source", "_pump", "_window", "_window_saved").any { key.endsWith(it) } &&
          (key.startsWith("${eui}_") || value == eui)) {
        edit.remove(key)
        if (key.endsWith("_window")) {
          val owner = key.removeSuffix("_window")
          edit.remove("${owner}_window_since").remove("${owner}_window_pending")
        }
      }
    }
    // A removed source must not be controlled after re-pairing.
    coolingDemandByTrv.remove(eui)
    policyDecisions.remove(eui)
    policyConfirmed.remove(eui)
    policyAttempts.remove(eui)
    lastTrvFrameElapsed.remove(eui)
    edit.remove("${eui}_policy").remove("${eui}_hold").remove("${eui}_window_since").remove("${eui}_window_delay")
      .remove("${eui}_window_pending")
    edit.remove("${eui}_source_owned").remove("${eui}_subfunction")
      .remove("${eui}_cool_enabled").remove("${eui}_cool_setpoint").remove("${eui}_countdown").commit()
  }

  /** The gateway, not the Compose dialog or Cloud connection, owns the timer. */
  internal fun trvCountdown(eui: String): ZigbeeTrvCountdown? =
    ZigbeeTrvCountdown.decode(trvLinks()?.getString("${eui.uppercase()}_countdown", null))

  internal fun activeTrvCountdown(eui: String, now: Long = System.currentTimeMillis()): ZigbeeTrvCountdown? =
    trvCountdown(eui)?.takeIf { now >= ZigbeeTrvCountdown.MIN_CLOCK_MS && it.active(now) && it.subfunction == trvSubfunction(eui) &&
      trvHvacLinks(eui).master == null }

  @Synchronized private fun clearTrvCountdown(eui: String, expected: ZigbeeTrvCountdown? = null): Boolean {
    val prefs = trvLinks() ?: return false
    if (expected != null && trvCountdown(eui) != expected) return false
    val key = "${eui.uppercase()}_countdown"
    return !prefs.contains(key) || prefs.edit().remove(key).commit()
  }

  @Synchronized internal fun startTrvCountdown(eui: String, request: SuplaHvacProtocol.Request,
    durationSec: Int, senderId: Int = 0): Boolean {
    val now = System.currentTimeMillis()
    if (durationSec <= 0 || now < ZigbeeTrvCountdown.MIN_CLOCK_MS ||
        !canControlThermostat(eui) || trvHvacLinks(eui).master != null) return false
    val context = appContext ?: return false
    val prefs = trvLinks() ?: return false
    val device = thermostatDevice(eui) ?: return false
    val key = eui.uppercase()
    val sub = trvSubfunction(key)
    if ((sub == SuplaHvacProtocol.Subfunction.HEAT && request.cool != null) ||
        (sub == SuplaHvacProtocol.Subfunction.COOL && request.heat != null)) return false
    val temp = if (sub == SuplaHvacProtocol.Subfunction.HEAT) request.heat else request.cool
    val range = if (sub == SuplaHvacProtocol.Subfunction.COOL) ZigbeeThermostatRange.GEN2 else device.heatRange ?: return false
    val rounded = temp?.let { range.round(it) ?: return false }
    val previous = trvCountdown(key)?.takeIf { it.subfunction == sub }
    val cooling = if (sub == SuplaHvacProtocol.Subfunction.COOL) trvCoolingState(key, includeCountdown = false) else null
    val currentMode = if (cooling != null) (if (cooling.enabled) 4 else 0)
      else trvPolicyHold(key)?.mode ?: device.thermostatSystemMode
    val currentTemp = if (cooling != null) cooling.centi
      else trvPolicyHold(key)?.centi ?: device.thermostatSetpointCenti ?: device.thermostatLastSetpointCenti
    val targetMode = when (request.mode) {
      SuplaHvacMode.OFF -> 0
      sub.mode, SuplaHvacMode.CMD_SWITCH_TO_MANUAL, SuplaHvacMode.CMD_TURN_ON -> 4
      SuplaHvacMode.NOT_SET -> if (rounded != null) 4 else return false
      else -> return false
    }
    val targetTemp: Int? = if (targetMode == 0) null else (rounded
      ?: previous?.targetCenti
      ?: currentTemp?.let(range::round)
      ?: return false)
    // Do not start a new timer from unconfirmed or in-flight physical state:
    // there would be no reliable restore mode if the app were restarted.
    if (previous == null && (device.thermostatPending.keys.any { it == 0x0012 || it == 0x001C } ||
        (cooling == null && currentMode == null))) return false
    val resumeMode = previous?.resumeMode ?: if (ZigbeeTrvScheduleStore.active(context, key)) 1
      else currentMode?.takeIf { it == 0 || it == 4 } ?: return false
    val resumeTemp = if (previous != null) previous.resumeCenti else
      if (resumeMode == 4) (currentTemp?.let(range::round) ?: return false)
      else if (resumeMode == 0) currentTemp?.let(range::round) else null
    if (previous == null && resumeMode == 0 && sub == SuplaHvacProtocol.Subfunction.HEAT &&
        ZigbeeTrvScheduleStore.manualSetpoint(context, key) == null)
      resumeTemp?.let { ZigbeeTrvScheduleStore.rememberManualSetpoint(context, key, it) }
    val timer = ZigbeeTrvCountdown(now + durationSec.toLong() * 1000L, sub, targetMode,
      targetTemp, resumeMode, resumeTemp, senderId)
    if (!prefs.edit().putString("${key}_countdown", timer.encode()).commit()) return false
    // Discard only unsent HVAC writes, not child lock/thermometer operations.
    // The existing 2 s gateway loop also resumes an expired timer after a restart.
    val session = gatewaySession
    session?.context?.runOnContext {
      if (gatewaySession === session && trvCountdown(key) == timer) {
        updateDevice(key) { d -> d.copy(thermostatPending = d.thermostatPending.filter { (attr, request) -> request.sent || attr >= 0x10000 }) }
        tickTrvSchedules()
      }
    }
    return true
  }

  internal fun trvSubfunction(eui: String): SuplaHvacProtocol.Subfunction =
    SuplaHvacProtocol.Subfunction.from(trvLinks()?.getInt("${eui.uppercase()}_subfunction", 1) ?: 1)
      ?: SuplaHvacProtocol.Subfunction.HEAT

  internal data class CoolingState(val enabled: Boolean, val centi: Int,
    val scheduled: Boolean, val override: Boolean, val running: Boolean)

  private val coolingDemandByTrv = java.util.concurrent.ConcurrentHashMap<String, Boolean>()

  /** Logical cooling belongs to SUPLA, not to the heating-only Zigbee valve. */
  internal fun trvCoolingState(eui: String, followMaster: Boolean = true, includeCountdown: Boolean = true): CoolingState {
    val context = appContext
    val key = eui.uppercase()
    val prefs = trvLinks()
    val manual = prefs?.getInt("${key}_cool_setpoint", 2400) ?: 2400
    val scheduled = context?.let { ZigbeeTrvScheduleStore.active(it, key) } == true
    val override = context?.let { ZigbeeTrvScheduleStore.overrideSetpoint(it, key) }
    val target = if (scheduled && context != null)
      ZigbeeTrvScheduleStore.read(context, key).targetNow() else null
    var enabled = if (scheduled) target?.mode == 3 || override != null
      else prefs?.getBoolean("${key}_cool_enabled", false) == true
    var centi = override ?: target?.centi?.takeIf { target?.mode == 3 } ?: manual
    val countdown = if (includeCountdown) activeTrvCountdown(key) else null
    if (countdown != null) {
      enabled = countdown.targetMode == 4
      centi = countdown.targetCenti ?: centi
    }
    val master = trvHvacLinks(key).master
    if (followMaster && master != null) {
      val masterDevice = _state.value.devices.firstOrNull { it.eui64.equals(master, true) }
      val state = if (trvSubfunction(master) == SuplaHvacProtocol.Subfunction.COOL &&
        deviceAvailability(masterDevice) == true) trvCoolingState(master, false) else null
      enabled = state?.enabled == true
      centi = state?.centi ?: centi
    }
    val source = trvHvacLinks(key).source
    val relay = _state.value.devices.firstOrNull { it.eui64.equals(source, true) }
    val running = coolingDemandByTrv[key] == true &&
      (tabletRelayIndex(source)?.let { hvacHardware?.readHvacRelay(it) == true }
        ?: (deviceAvailability(relay) == true && relay?.confirmedOn == true &&
          relay?.hvacRelayReportAtMs?.let { System.currentTimeMillis() - it in 0L..600_000L } == true))
    return CoolingState(enabled, centi, scheduled && master == null && countdown == null,
      override != null && master == null && countdown == null, running)
  }

  @Synchronized internal fun setCoolingCommand(eui: String, request: SuplaHvacProtocol.Request): Boolean {
    if (trvSubfunction(eui) != SuplaHvacProtocol.Subfunction.COOL ||
        trvHvacLinks(eui).master != null || !canReadThermostat(eui) ||
        (request.mode == SuplaHvacMode.NOT_SET && request.heat != null && request.cool == null)) return false
    val context = appContext ?: return false
    val prefs = trvLinks() ?: return false
    val key = eui.uppercase()
    val current = trvCoolingState(key, includeCountdown = false)
    val centi = request.cool?.let { ZigbeeTrvHvacProtocol.roundedSetpoint(it) ?: return false }
    if (request.mode == SuplaHvacMode.CMD_WEEKLY_SCHEDULE) {
      if (centi != null || !ZigbeeTrvScheduleStore.read(context, key).hasCoolingProgram()) return false
      if (!clearTrvCountdown(key)) return false
      return ZigbeeTrvScheduleStore.setActive(context, key, true)
    }
    val enabled = when (request.mode) {
      SuplaHvacMode.OFF -> false
      SuplaHvacMode.COOL, SuplaHvacMode.CMD_TURN_ON, SuplaHvacMode.CMD_SWITCH_TO_MANUAL -> true
      SuplaHvacMode.NOT_SET -> if (centi != null) true else return false
      else -> return false
    }
    if (!clearTrvCountdown(key)) return false
    if (current.scheduled && request.mode == SuplaHvacMode.NOT_SET && centi != null && !trvSwitchesToManual(key))
      return ZigbeeTrvScheduleStore.setOverride(context, key, centi)
    if (current.scheduled && !ZigbeeTrvScheduleStore.setActive(context, key, false)) return false
    val edit = prefs.edit().putBoolean("${key}_cool_enabled", enabled)
    if (centi != null) edit.putInt("${key}_cool_setpoint", centi)
    if (!enabled) coolingDemandByTrv.remove(key)
    return edit.commit()
  }

  internal data class TrvThermometerLinks(
    val main: String?, val auxiliary: String?, val auxiliaryType: SuplaHvacThermometerType
  )

  @Synchronized internal fun trvThermometerLinks(eui: String): TrvThermometerLinks {
    val key = eui.uppercase()
    val values = trvLinks()?.all.orEmpty()
    val main = values["${key}_main"] as? String
    val auxiliary = values["${key}_temperature"] as? String
    // Existing installations stored only the EUI: preserve the old display
    // type on migration. NOT_SET is a valid new value, not a missing value.
    val type = (values["${key}_aux_type"] as? Int)?.let { SuplaHvacThermometerType.entries.getOrNull(it) }
      ?: if (auxiliary == null) SuplaHvacThermometerType.NOT_SET else SuplaHvacThermometerType.GENERIC_HEATER
    return TrvThermometerLinks(main, auxiliary, type)
  }

  @Synchronized internal fun setTrvThermometers(eui: String, main: String?, auxiliary: String?,
    type: SuplaHvacThermometerType, explicitMain: Boolean = true, hvacLinks: TrvHvacLinks? = null,
    subfunction: SuplaHvacProtocol.Subfunction? = null, policy: SuplaHvacLocalPolicy.Settings? = null): Boolean {
    val prefs = trvLinks() ?: return false
    val key = eui.uppercase()
    val target = _state.value.devices.firstOrNull { it.eui64.equals(eui, true) }
    if (main != null && target?.supportsExternalMainThermometer(subfunction ?: trvSubfunction(eui)) != true)
      return false
    if (auxiliary != null && auxiliary.equals(main ?: key, true)) return false
    val master = hvacLinks?.master?.uppercase()
    val source = hvacLinks?.source?.uppercase()
    val pump = hvacLinks?.pump?.uppercase()
    val windowBinding = if (hvacLinks != null)
      trvWindowBinding(key).fromCloud(hvacLinks.window?.uppercase()) else null
    val window = windowBinding?.active
    if (policy?.valid() == false) return false
    if (hvacLinks != null && (!ZigbeeTrvHvacProtocol.validMasterLink(key, master, masterLinks()) ||
        source == key || pump == key || window == key || (source != null && source == pump)))
      return false
    val edit = prefs.edit()
    if (subfunction != null && subfunction != trvSubfunction(key)) {
      val context = appContext ?: return false
      // Changing subfunction never starts a new output automatically.
      if (!ZigbeeTrvScheduleStore.setActive(context, key, false)) return false
      edit.putInt("${key}_subfunction", subfunction.wireValue).putBoolean("${key}_cool_enabled", false)
        .remove("${key}_countdown").remove("${key}_hold")
      coolingDemandByTrv.remove(key)
    }
    if (hvacLinks != null) {
      if (master == null) edit.remove("${key}_master")
      else edit.putString("${key}_master", master).remove("${key}_countdown")
      if (source == null) edit.remove("${key}_source") else edit.putString("${key}_source", source)
      if (pump == null) edit.remove("${key}_pump") else edit.putString("${key}_pump", pump)
      if (window != trvSensorLink(key, "window")) edit.remove("${key}_window_since")
      if (window == null) edit.remove("${key}_window") else edit.putString("${key}_window", window)
      val rememberedWindow = windowBinding?.remembered
      if (rememberedWindow == null) edit.remove("${key}_window_saved")
      else edit.putString("${key}_window_saved", rememberedWindow)
    }
    if (policy != null) edit.putString("${key}_policy", policy.encode())
    if (explicitMain) edit.putBoolean("${key}_main_local", main == null)
    if (main == null) edit.remove("${key}_main") else edit.putString("${key}_main", main.uppercase())
    if (auxiliary == null) edit.remove("${key}_temperature") else edit.putString("${key}_temperature", auxiliary.uppercase())
    edit.putInt("${key}_aux_type", (if (auxiliary == null) SuplaHvacThermometerType.NOT_SET else type).ordinal)
    return edit.commit()
  }

  @Synchronized internal fun setTrvAuxiliarySensor(eui: String, sensor: String?): Boolean {
    val current = trvThermometerLinks(eui)
    return setTrvThermometers(eui, current.main, sensor,
      ZigbeeTrvHvacProtocol.auxiliaryTypeForSensor(sensor != null, current.auxiliaryType),
      explicitMain = false)
  }

  private data class TrvRemoteFeed(val eui: String?, val lastSent: Long = 0L)
  private val trvRemoteFeeds = mutableMapOf<String, TrvRemoteFeed>()
  private val trvRemoteSelectAttempt = mutableMapOf<String, Long>()

  // Only an explicitly selected and fresh external sensor is fed to the valve.
  // Never simulate a reading. The Sonoff also falls back to its built-in sensor.
  private fun tickTrvRemoteThermometer(device: ZigbeeDevice, now: Long) {
    if (!device.isTrvGen2 && !device.supportsSonoffExternalThermometer) return
    val source = trvSensorLink(device.eui64, "main")
    val key = device.eui64.uppercase()
    val prior = trvRemoteFeeds[key]
    val select = device.thermostatSensorSelect ?: return
    if (device.reachable != true || thermostatDevice(device.eui64) == null) return
    if (source == null) {
      // Only switch to built-in on an explicit Cloud selection, not on discovery.
      if (trvLinks()?.getBoolean("${key}_main_local", false) == true && select != 0 &&
          prior?.lastSent?.let { now - it >= 60_000L } != false) {
        queueThermostatWrite(key, TRV_SENSOR_SELECT_KEY, 0x20, 0, 200L)
        trvRemoteFeeds[key] = TrvRemoteFeed(null, now)
      }
      return
    }
    val sensor = _state.value.devices.firstOrNull { it.eui64.equals(source, true) && it.isTrvTemperatureSensor }
    val centi = sensor?.temperatureCelsius?.takeIf { it.isFinite() && it in 0.0..99.9 }
      ?.let { (it * 10).roundToInt() * 10 }
    val fresh = centi != null && sensor != null && !isDeviceRemovalBlocked(sensor) && sensor.lastClimateReportAtMs?.let {
      System.currentTimeMillis() - it in 0L..900_000L
    } == true && sensor?.reachable == true
    if (!fresh) {
      if (select != 0 && prior?.lastSent?.let { now - it >= 60_000L } != false) {
        queueThermostatWrite(key, TRV_SENSOR_SELECT_KEY, 0x20, 0, 200L)
        trvRemoteFeeds[key] = TrvRemoteFeed(source, now)
      }
      return
    }
    val value = centi ?: return
    if (device.thermostatPending.keys.any { it == TRV_EXTERNAL_TEMP_KEY || it == TRV_SENSOR_SELECT_KEY }) return
    if (prior == null || prior.eui != source || device.thermostatExternalCenti != value ||
        now - prior.lastSent >= 300_000L) {
      if (prior != null && prior.eui == source && now - prior.lastSent < 60_000L) return
      queueThermostatWrite(key, TRV_EXTERNAL_TEMP_KEY, 0x29, value, 200L, force = true)
      trvRemoteFeeds[key] = TrvRemoteFeed(source, now)
      return
    }
    if (select != 1 && select != 3 && device.thermostatExternalCenti == value &&
        now - prior.lastSent >= 15_000L && now - (trvRemoteSelectAttempt[key] ?: 0L) >= 60_000L) {
      trvRemoteSelectAttempt[key] = now
      queueThermostatWrite(key, TRV_SENSOR_SELECT_KEY, 0x20, 1, 200L)
    }
  }

  fun setThermostatChildLock(eui64: String, locked: Boolean): Boolean {
    val device = thermostatDevice(eui64) ?: return false
    if (!device.isTrvGen2 || device.thermostatChildLock == null || !hasControllableCluster(device, "0xFC11")) return false
    return queueThermostatWrite(eui64, TRV_CHILD_LOCK_KEY, 0x10, if (locked) 1 else 0, 200L)
  }

  private fun canWriteTrvAutoWindow(device: ZigbeeDevice): Boolean =
    device.isTrvGen2 && device.thermostatAutoWindow.enabled != null &&
      deviceAvailability(device) == true && hasControllableCluster(device, "0xFC11") &&
      device.thermostatCalibrationUntilElapsedMs <= android.os.SystemClock.elapsedRealtime()

  fun setThermostatAutoWindow(eui64: String, enabled: Boolean): Boolean {
    val device = thermostatDevice(eui64) ?: return false
    val key = ZigbeeTrvAutoWindow.ATTRIBUTE_KEY
    if (!canWriteTrvAutoWindow(device) || key in device.thermostatPending) return false
    return queueThermostatWrite(eui64, key, ZigbeeTrvAutoWindow.ZCL_TYPE, ZigbeeTrvAutoWindow.encode(enabled), 200L)
  }

  internal fun setTrvNativeHysteresis(eui64: String, centi: Int): Boolean {
    val device = thermostatDevice(eui64) ?: return false
    if (!device.supportsSonoffHysteresis || centi !in 20..100 || centi % 20 != 0 || device.thermostatNativeHysteresis == null ||
        deviceAvailability(device) != true || device.thermostatPending.containsKey(TRV_NATIVE_HYSTERESIS_KEY) ||
        device.thermostatCalibrationUntilElapsedMs > android.os.SystemClock.elapsedRealtime()) return false
    return queueThermostatWrite(eui64, TRV_NATIVE_HYSTERESIS_KEY, 0x29, -centi, 200L)
  }

  fun setThermostatPid(eui64: String, enabled: Boolean): Boolean {
    val device = thermostatDevice(eui64) ?: return false
    val profile = device.thermostatPidProfile ?: return false
    if (deviceAvailability(device) != true || device.thermostatPidEnabled == null ||
        !hasControllableCluster(device, "0xFC11") ||
        device.thermostatPending.containsKey(profile.attributeKey) ||
        device.thermostatCalibrationUntilElapsedMs > android.os.SystemClock.elapsedRealtime()) return false
    return queueThermostatWrite(eui64, profile.attributeKey, profile.zclType, profile.encode(enabled), 200L)
  }

  /**
   * TRV-ZBT calibration is a one-shot action, not a persistent flag.
   * In the SONOFF TRV-ZBT Z2M definition, FC11/6036 BOOLEAN 0x00 starts
   * calibration (TRV-ZBL uses a different value); FC11/6037 reports the result.
   * Never retry the motor command automatically.
   */
  fun calibrateThermostat(eui64: String): Boolean {
    val session = gatewaySession ?: return false
    val device = thermostatDevice(eui64) ?: return false
    fun canCalibrate(target: ZigbeeDevice): Boolean =
      target.isTrvGen2 && canControlThermostat(target.eui64) && hasControllableCluster(target, "0xFC11") &&
        target.thermostatCalibrationStatus != null && target.thermostatPending.isEmpty() &&
        target.thermostatCalibrationUntilElapsedMs <= android.os.SystemClock.elapsedRealtime()
    if (!canCalibrate(device)) return false
    session.context.runOnContext {
      if (gatewaySession !== session) return@runOnContext
      val target = thermostatDevice(eui64) ?: return@runOnContext
      if (!canCalibrate(target)) return@runOnContext
      val waitMs = 60_000L
      val until = android.os.SystemClock.elapsedRealtime() + waitMs
      updateDevice(target.eui64) { it.copy(thermostatCalibrationStatus = null,
        thermostatCalibrationUntilElapsedMs = until) }
      publish(JsonArray()
        .add(JsonObject().put("command", "zcl global direction 0").put("postDelayMs", 30))
        .add(JsonObject().put("command", "zcl global write 0xFC11 0x6036 0x10 {00}").put("postDelayMs", 40))
        .add(JsonObject().put("command", "plugin device-table send {${target.eui64}} ${target.endpointId}").put("postDelayMs", 100)))
      // Query once after allowing the motor to finish. Do not treat delivery
      // or an old cached result as proof that calibration succeeded.
      SharedVertx.instance.setTimer(waitMs) {
        if (gatewaySession === session) {
          val check = thermostatDevice(eui64)
          if (check != null && check.thermostatCalibrationUntilElapsedMs == until) {
            val reads = JsonArray()
            appendThermostatRead(reads, check, TRV_CALIBRATION_STATUS_KEY)
            publish(reads)
          }
        }
      }
    }
    return true
  }

  fun trvSwitchesToManual(eui64: String): Boolean =
    appContext?.let { ZigbeeTrvScheduleStore.switchesToManual(it, eui64) } ?: true

  fun setTrvSwitchesToManual(eui64: String, enabled: Boolean): Boolean {
    val context = appContext ?: return false
    return ZigbeeTrvScheduleStore.setSwitchesToManual(context, eui64, enabled)
  }

  private fun appendThermostatRead(commands: JsonArray, device: ZigbeeDevice, attribute: Int) {
    commands.add(JsonObject().put("command", "zcl global direction 0").put("postDelayMs", 30))
      .add(JsonObject().put("command", "zcl global read ${trvCluster(attribute)} ${trvAttribute(attribute)}").put("postDelayMs", 40))
      .add(JsonObject().put("command", "plugin device-table send {${device.eui64}} ${device.endpointId}").put("postDelayMs", 300))
  }

  fun readTrvWindowSensor(eui64: String): Boolean {
    val state = _state.value
    if (!state.gatewayConnected || !state.networkUp || state.mode != ZigbeeMode.COORDINATOR ||
        endpoint == null || gatewayId == null || expertPending != null || autoBindActive != null ||
        state.pairingEndTimeMs?.let { it > System.currentTimeMillis() } == true ||
        state.devices.any { it.otaPendingVersion != null }) return false
    val device = state.devices.firstOrNull { it.eui64.equals(eui64, true) &&
      it.isTrvWindowSensor && !isDeviceRemovalBlocked(it) &&
      it.endpointId in 1..240 && hasControllableCluster(it, "0x0500") } ?: return false
    publish(JsonArray()
      .add(JsonObject().put("command", "zcl global direction 0").put("postDelayMs", 30))
      .add(JsonObject().put("command", "zcl global read 0x0500 0x0002").put("postDelayMs", 40))
      .add(JsonObject().put("command", "plugin device-table send {${device.eui64}} ${device.endpointId}").put("postDelayMs", 200)))
    return true
  }

  fun readThermostat(eui64: String): Boolean {
    val device = thermostatDevice(eui64) ?: return false
    val commands = JsonArray()
    for (attribute in listOf(0x0000, 0x0012, 0x001C, 0x0029)) appendThermostatRead(commands, device, attribute)
    if (device.isTrvGen2) appendThermostatRead(commands, device, TRV_CHILD_LOCK_KEY)
    else for (attribute in listOf(0x0003, 0x0004, 0x0015, 0x0016)) appendThermostatRead(commands, device, attribute)
    if (device.isTrvGen2 && hasControllableCluster(device, "0xFC11") &&
        device.thermostatCalibrationUntilElapsedMs <= android.os.SystemClock.elapsedRealtime()) {
      appendThermostatRead(commands, device, TRV_CALIBRATION_STATUS_KEY)
      if (canReadValveOpening(device) || device.thermostatValveOpeningPercent != null)
        appendThermostatRead(commands, device, ZigbeeThermostatValvePosition.ATTRIBUTE_KEY)
      device.thermostatPidProfile?.let { appendThermostatRead(commands, device, it.attributeKey) }
      appendThermostatRead(commands, device, TRV_NATIVE_HYSTERESIS_KEY)
      if (device.thermostatAutoWindow != ZigbeeTrvAutoWindowState.UNSUPPORTED &&
          deviceAvailability(device) == true &&
          ZigbeeTrvAutoWindow.ATTRIBUTE_KEY !in device.thermostatPending)
        appendThermostatRead(commands, device, ZigbeeTrvAutoWindow.ATTRIBUTE_KEY)
    }
    if (!device.isTrvGen2 && device.supportsSonoffHysteresis) {
      device.thermostatPidProfile?.let { appendThermostatRead(commands, device, it.attributeKey) }
      if (device.thermostatPidEnabled != true) appendThermostatRead(commands, device, TRV_NATIVE_HYSTERESIS_KEY)
      if (device.supportsSonoffExternalThermometer) {
        appendThermostatRead(commands, device, TRV_SENSOR_SELECT_KEY)
        if (trvSensorLink(device.eui64, "main") != null)
          appendThermostatRead(commands, device, TRV_EXTERNAL_TEMP_KEY)
      }
    }
    lastTrvHeatingReadAt[device.eui64.uppercase()] = System.currentTimeMillis()
    publishBackgroundReads(commands, urgent = true)
    return true
  }

  internal fun canReadThermostat(eui64: String): Boolean =
    thermostatDevice(eui64) != null && gatewaySession != null

  internal fun canControlThermostat(eui64: String): Boolean =
    trvHvacLinks(eui64).master == null &&
      thermostatDevice(eui64)?.let { deviceAvailability(it) != false && (it.isTrvGen2 || (it.supportsHeating && it.thermostatSystemMode != null && it.thermostatSetpointCenti != null && it.heatRange != null)) } == true && gatewaySession != null

  internal fun requestTrvHvac(eui64: String, mode: SuplaHvacMode, centi: Int? = null): Boolean {
    if (trvSubfunction(eui64) == SuplaHvacProtocol.Subfunction.COOL)
      return setCoolingCommand(eui64, SuplaHvacProtocol.Request(mode, null, centi))
    val device = thermostatDevice(eui64) ?: return false
    val active = device.thermostatScheduleActive
    val range = device.heatRange
    if (centi != null && range == null) return false
    val command = ZigbeeTrvHvacProtocol.command(mode, centi, if (active) 1 else trvResumeMode(eui64), range ?: ZigbeeThermostatRange.GEN2) ?: return false
    return setThermostatControl(eui64, command.mode, command.setpoint)
  }

  fun setThermostatTemperature(eui64: String, centi: Int): Boolean =
    requestTrvHvac(eui64, SuplaHvacMode.NOT_SET, centi)

  fun cancelUnsentThermostatTemperature(eui64: String) {
    val session = gatewaySession ?: return
    session.context.runOnContext {
      if (gatewaySession === session) updateDevice(eui64) {
        val request = it.thermostatPending[0x0012]
        if (request != null && !request.sent) it.copy(thermostatPending = it.thermostatPending - 0x0012)
        else it
      }
    }
  }

  fun setThermostatMode(eui64: String, mode: Int): Boolean =
    when (mode) {
      0 -> requestTrvHvac(eui64, SuplaHvacMode.OFF)
      1 -> requestTrvHvac(eui64, SuplaHvacMode.CMD_WEEKLY_SCHEDULE)
      4 -> requestTrvHvac(eui64, SuplaHvacMode.CMD_SWITCH_TO_MANUAL)
      else -> false
    }

  private data class TrvScheduleRun(val target: ZigbeeTrvSchedule.Target,
    val lastAttempt: Long = 0L, val confirmed: Boolean = false, val mismatchAt: Long = 0L)
  private val trvScheduleRuns = mutableMapOf<String, TrvScheduleRun>()
  private data class CountdownRun(val timer: ZigbeeTrvCountdown, val target: ZigbeeTrvSchedule.Target,
    val lastAttribute: Int = 0, val lastAttempt: Long = 0, val confirmed: Boolean = false, val mismatchAt: Long = 0)
  private val trvCountdownRuns = mutableMapOf<String, CountdownRun>()
  private var trvScheduleSession: GatewaySession? = null

  internal fun heatRange(eui64: String): ZigbeeThermostatRange? =
    _state.value.devices.firstOrNull { it.eui64.equals(eui64, true) }?.heatRange

  internal fun trvWeeklySchedule(eui64: String): ByteArray =
    appContext?.let { ZigbeeTrvScheduleStore.read(it, eui64).bytes } ?: ZigbeeTrvSchedule.empty().bytes

  // Persist first, then the independent Zigbee loop applies the new
  // schedule. A Cloud disconnect does not suspend an enabled schedule.
  internal fun trvScheduleDirty(eui64: String): Boolean =
    appContext?.let { ZigbeeTrvScheduleStore.dirty(it, eui64) } ?: false

  internal fun acknowledgeTrvSchedule(eui64: String, bytes: ByteArray) {
    appContext?.let { ZigbeeTrvScheduleStore.acknowledge(it, eui64, bytes) }
  }

  internal fun saveLocalTrvSchedule(eui64: String, expected: ByteArray, bytes: ByteArray): Boolean {
    val context = appContext ?: return false
    val schedule = ZigbeeTrvSchedule.parse(bytes) ?: return false
    val range = heatRange(eui64)
    if (!schedule.validFor(range)) return false
    return ZigbeeTrvScheduleStore.writeLocal(context, eui64, expected, schedule)
  }

  internal fun trvResumeMode(eui64: String): Int =
    appContext?.let { ZigbeeTrvScheduleStore.resumeMode(it, eui64) } ?: 4

  fun setThermostatPower(eui64: String, on: Boolean): Boolean =
    requestTrvHvac(eui64, if (on) SuplaHvacMode.CMD_TURN_ON else SuplaHvacMode.OFF)

  internal fun saveTrvWeeklySchedule(eui64: String, bytes: ByteArray): Boolean {
    val context = appContext ?: return false
    val schedule = ZigbeeTrvSchedule.parse(bytes) ?: return false
    val range = heatRange(eui64)
    if (!schedule.validFor(range)) return false
    return ZigbeeTrvScheduleStore.writeCloud(context, eui64, schedule)
  }

  private fun setTrvScheduleActive(device: ZigbeeDevice, active: Boolean): Boolean {
    val context = appContext ?: return false
    if (ZigbeeTrvScheduleStore.active(context, device.eui64) != active &&
        !ZigbeeTrvScheduleStore.setActive(context, device.eui64, active)) return false
    if (device.thermostatScheduleActive != active)
      updateDevice(device.eui64) { it.copy(thermostatScheduleActive = active, thermostatScheduleOverride = false) }
    trvScheduleRuns.remove(device.eui64.uppercase())
    return true
  }

  /** Cloud and local UI share manual and program state. Program is owned by
   * the tablet; never send Zigbee Auto, which would run a competing schedule.
   * Direct setpoint adjustment deliberately exits Program (SUPLA config).
   */
  @Synchronized fun setThermostatControl(eui64: String, mode: Int?, centi: Int?): Boolean {
    if (mode == null && centi == null) return false
    if (mode != null && mode !in listOf(0, 1, 4)) return false
    val context = appContext ?: return false
    if (!canControlThermostat(eui64) || trvSubfunction(eui64) == SuplaHvacProtocol.Subfunction.COOL) return false
    val device = thermostatDevice(eui64) ?: return false
    if (centi != null && device.heatRange?.round(centi) != centi) return false
    val session = gatewaySession ?: return false
    if (mode == 1 && (centi != null || !ZigbeeTrvScheduleStore.read(context, eui64).let { it.hasHeatingProgram() && it.validFor(device.heatRange) }))
      return false
    val timer = trvCountdown(eui64)
    val commandedTemp = centi ?: if (timer != null && mode == 4)
      (if (timer.resumeMode == 4) timer.resumeCenti else ZigbeeTrvScheduleStore.manualSetpoint(context, eui64))
      ?.let { device.heatRange?.round(it) } else null
    if (timer != null && !clearTrvCountdown(eui64)) return false
    session.context.runOnContext {
      if (gatewaySession !== session || trvHvacLinks(eui64).master != null ||
          trvSubfunction(eui64) == SuplaHvacProtocol.Subfunction.COOL || trvCountdown(eui64) != null) return@runOnContext
      val current = thermostatDevice(device.eui64) ?: return@runOnContext
      if (commandedTemp != null && current.heatRange?.contains(commandedTemp) != true) return@runOnContext
      val key = current.eui64
      if (timer != null)
        updateDevice(key) { d -> d.copy(thermostatPending = d.thermostatPending.filter { (attr, request) -> request.sent || attr >= 0x10000 }) }
      val active = ZigbeeTrvScheduleStore.active(context, key)
      val hold = trvPolicyHold(key)
      if (hold != null) {
        if (mode == 1) {
          if (setTrvScheduleActive(current, true)) {
            ZigbeeTrvScheduleStore.rememberResumeMode(context, key, 1)
            tickTrvSchedules()
          }
        } else if (active && mode == null && centi != null && !trvSwitchesToManual(key)) {
          ZigbeeTrvScheduleStore.setOverride(context, key, centi)
        } else {
          val wanted = commandedTemp ?: hold.centi ?: ZigbeeTrvScheduleStore.manualSetpoint(context, key)
          val requested = if (mode == 0) 0 else 4
          if ((requested == 0 || wanted != null) && saveTrvPolicyHold(key,
              hold.copy(mode = requested, centi = wanted))) {
            if (active) setTrvScheduleActive(current, false)
            if (requested == 4) wanted?.let { ZigbeeTrvScheduleStore.rememberManualSetpoint(context, key, it) }
          }
        }
        return@runOnContext
      }
      val currentMode = current.thermostatPending[0x001C]?.value ?: current.thermostatSystemMode ?: current.thermostatLastSystemMode
      val currentSetpoint = if (timer != null) timer.resumeCenti ?:
        ZigbeeTrvScheduleStore.manualSetpoint(context, key)
        else current.thermostatSetpointCenti ?: current.thermostatLastSetpointCenti
      if (mode == 0) {
        if (active) ZigbeeTrvScheduleStore.rememberResumeMode(context, key, 1)
        else if (currentMode == 4) {
          ZigbeeTrvScheduleStore.rememberResumeMode(context, key, 4)
          currentSetpoint?.let { ZigbeeTrvScheduleStore.rememberManualSetpoint(context, key, it) }
        }
        // A pending dial change must not reach a head just switched off.
        updateDevice(key) { d -> d.copy(thermostatPending = d.thermostatPending.filter { (attr, request) -> request.sent || attr >= 0x10000 }) }
      }
      if (mode == 1) {
        ZigbeeTrvScheduleStore.rememberResumeMode(context, key, 1)
        if (!active && currentMode == 4)
          currentSetpoint?.let { ZigbeeTrvScheduleStore.rememberManualSetpoint(context, key, it) }
        if (!setTrvScheduleActive(current, true)) return@runOnContext
        // Discard any old not-yet-sent UI request before starting the program.
        updateDevice(key) { d -> d.copy(thermostatPending = d.thermostatPending.filter { (attr, request) -> request.sent || attr >= 0x10000 }) }
        tickTrvSchedules()
        return@runOnContext
      }
      if (active && mode == null && centi != null && !trvSwitchesToManual(key)) {
        if (!ZigbeeTrvScheduleStore.setOverride(context, key, centi)) return@runOnContext
        updateDevice(key) { d -> d.copy(thermostatScheduleOverride = true,
          thermostatPending = d.thermostatPending.filter { (attr, request) -> request.sent || attr >= 0x10000 }) }
        trvScheduleRuns.remove(key.uppercase())
        queueThermostatWrite(key, 0x0012, 0x29, centi, 2000L)
        if (current.thermostatSystemMode != 4) queueThermostatWrite(key, 0x001C, 0x30, 4, 200L)
        return@runOnContext
      }
      if (active) {
        if (!setTrvScheduleActive(current, false)) return@runOnContext
        updateDevice(key) { d -> d.copy(thermostatPending = d.thermostatPending.filter { (attr, request) -> request.sent || attr >= 0x10000 }) }
      }
      // Selecting a setpoint (including 5°C) is heating, not OFF. Explicit OFF is mode 0 only.
      val requestedMode = mode ?: if (active || currentMode != 4 || current.thermostatSystemMode == null) 4 else null
      if (requestedMode == 4) ZigbeeTrvScheduleStore.rememberResumeMode(context, key, 4)
      val requestedTemp = commandedTemp ?: if ((active || currentMode == 0) && requestedMode == 4)
        ZigbeeTrvScheduleStore.manualSetpoint(context, key)?.let { current.heatRange?.round(it) } else null
      if (requestedTemp != null && requestedMode != 0)
        queueThermostatWrite(key, 0x0012, 0x29, requestedTemp, 2000L)
      if (requestedMode != null)
        queueThermostatWrite(key, 0x001C, 0x30, requestedMode, 200L)
    }
    return true
  }

  private val hvacFollowerAttempts = mutableMapOf<String, Long>()
  private val hvacSourceAttempts = mutableMapOf<String, Long>()
  private val coolingValveAttempts = mutableMapOf<String, Long>()
  private val sourceFirstSeenOff = mutableMapOf<String, Long>()
  private val sourceFirstSeenOn = mutableMapOf<String, Long>()

  private fun tickCoolingValve(device: ZigbeeDevice, now: Long) {
    val key = device.eui64.uppercase()
    if (device.thermostatSystemMode == 0 || device.thermostatPending.isNotEmpty() ||
        thermostatDevice(key) == null || deviceAvailability(device) != true) return
    if (coolingValveAttempts[key]?.let { now - it < 60_000L } == true) return
    coolingValveAttempts[key] = now
    // COOL is done by a separately selected source, never by opening a radiator.
    queueThermostatWrite(key, 0x001C, 0x30, 0, 200L)
  }

  // Only confirmed, recent state from the master is copied. The follower
  // retains its own temperature sensor and mechanical valve regulation.
  private fun tickTrvMaster(device: ZigbeeDevice, masterEui: String, now: Long) {
    if (device.reachable != true || thermostatDevice(device.eui64) == null) return
    val master = thermostatDevice(masterEui) ?: return
    if (trvSubfunction(masterEui) != SuplaHvacProtocol.Subfunction.HEAT) {
      tickCoolingValve(device, now)
      return
    }
    val wall = System.currentTimeMillis()
    if (deviceAvailability(master) != true || master.thermostatPending.isNotEmpty()) return
    val (mode, centi) = ZigbeeTrvHvacProtocol.masterTarget(master.thermostatSystemMode,
      master.thermostatSetpointCenti,
      master.hvacModeReportAtMs?.let { wall - it in 0L..600_000L } == true,
      master.hvacSetpointReportAtMs?.let { wall - it in 0L..600_000L } == true,
      range = device.heatRange ?: return) ?: return
    if (device.thermostatScheduleActive && !setTrvScheduleActive(device, false)) return
    if (device.thermostatPending.isNotEmpty()) return
    if (device.thermostatSystemMode == mode && (centi == null || device.thermostatSetpointCenti == centi)) return
    val key = device.eui64.uppercase()
    if (hvacFollowerAttempts[key]?.let { now - it < 60_000L } == true) return
    hvacFollowerAttempts[key] = now
    if (centi != null && centi != device.thermostatSetpointCenti)
      queueThermostatWrite(key, 0x0012, 0x29, centi, 2000L)
    if (device.thermostatSystemMode != mode)
      queueThermostatWrite(key, 0x001C, 0x30, mode, 200L)
  }

  // Aggregate actual (not requested) valve heating by the explicitly chosen
  // switch. Never switch on from an old reading, optimistic ON or unknown
  // temperature. A persisted ownership marker allows OFF retry after restart
  // or unlink, without switching off a relay that was already on manually.
  @Synchronized private fun tickTrvHeatSources(now: Long) {
    val prefs = trvLinks() ?: return
    val devices = _state.value.devices
    val wall = System.currentTimeMillis()
    val byEui = devices.associateBy { it.eui64.uppercase() }
    val demands = mutableMapOf<String, Boolean>()
    val functions = mutableMapOf<String, MutableSet<SuplaHvacProtocol.Subfunction>>()
    val pumpRelays = mutableSetOf<String>()
    val coolingRequests = mutableMapOf<String, String>()
    val minOn = mutableMapOf<String, Int>()
    val minOff = mutableMapOf<String, Int>()
    val hardStops = mutableSetOf<String>()
    for (device in devices.filter { it.supportsHeating }) {
      val links = trvHvacLinks(device.eui64)
      val source = links.source
      val pump = links.pump
      if (source == null && pump == null) continue
      val mainEui = trvSensorLink(device.eui64, "main")
      val main = if (mainEui == null) device else byEui[mainEui]
      val function = trvSubfunction(device.eui64)
      if (source != null) functions.getOrPut(source) { mutableSetOf() }.add(function)
      if (pump != null) pumpRelays.add(pump)
      val temperature = policyTemperature(main, wall)
      val key = device.eui64.uppercase()
      val settings = trvPolicy(key)
      val decision = policyDecisions[key] ?: SuplaHvacLocalPolicy.Decision.NORMAL
      val allowed = !SuplaHvacLocalPolicy.blocksOutput(decision)
      val errorDemand = decision == SuplaHvacLocalPolicy.Decision.SENSOR_ERROR_ON &&
        policyConfirmed[key] == decision
      val safetyDemand = decision == SuplaHvacLocalPolicy.Decision.PROTECTION ||
        decision == SuplaHvacLocalPolicy.Decision.AUX_DEMAND || errorDemand
      val physicalReady = thermostatDevice(key) != null && deviceAvailability(device) == true &&
        device.hvacModeReportAtMs?.let { wall - it in 0L..600_000L } == true &&
        device.thermostatPending.isEmpty() && (temperature != null || errorDemand)
      val logicalEnabled = if (function == SuplaHvacProtocol.Subfunction.COOL) trvCoolingState(key).enabled
        else device.thermostatSystemMode in listOf(1, 4)
      val demand = if (function == SuplaHvacProtocol.Subfunction.COOL) {
        val cooling = trvCoolingState(key)
        val requested = source != null && allowed && physicalReady && device.thermostatSystemMode == 0 &&
          (safetyDemand || (cooling.enabled && SuplaHvacLocalPolicy.coolingDemand(
            temperature, cooling.centi, coolingDemandByTrv[key] == true, settings)))
        if (requested && source != null) coolingRequests[key] = source
        requested
      } else allowed && physicalReady && (safetyDemand || trvCountdown(key)?.target(wall)?.mode != 0) &&
        device.thermostatSystemMode in listOf(1, 4) && device.thermostatHeating == true &&
        device.thermostatHeatingReadAtMs?.let { wall - it in 0L..600_000L } == true
      for (relay in listOfNotNull(source, pump).distinct()) {
        demands[relay] = demands[relay] == true || demand
        minOn[relay] = maxOf(minOn[relay] ?: 0, settings.minOn)
        minOff[relay] = maxOf(minOff[relay] ?: 0, settings.minOff)
        if (!allowed || !physicalReady || (!logicalEnabled && !safetyDemand)) hardStops.add(relay)
      }
    }
    // A single untyped relay cannot safely be both a heater and a cooler
    // or simultaneously serve as a source and as a separate circulation pump.
    val conflict = functions.filterValues { it.size > 1 }.keys + functions.keys.intersect(pumpRelays)
    for (source in conflict) demands[source] = false
    hardStops.addAll(conflict)
    coolingDemandByTrv.keys.retainAll(coolingRequests.filterValues { it !in conflict }.keys)
    for ((key, source) in coolingRequests) if (source !in conflict) coolingDemandByTrv[key] = true
    val owned = prefs.all.mapNotNull { (key, value) ->
      if (key.endsWith("_source_owned") && value is Long) key.removeSuffix("_source_owned") to value else null
    }.toMap()
    for (key in demands.keys + owned.keys) {
      val relay = byEui[key]
      val index = tabletRelayIndex(key)
      val gpio = if (index != null) hvacHardware?.readHvacRelay(index) else null
      val zigbeeReady = relay != null && relay.kind == "actuator" && !monitorSettings(relay).batteryPowered &&
        relay.canToggle && hasControllableCluster(relay, "0x0006") &&
        !hasControllableCluster(relay, "0x0300") && deviceAvailability(relay) == true
      if ((index != null && gpio == null) || (index == null && !zigbeeReady)) {
        sourceFirstSeenOff.remove(key)
        sourceFirstSeenOn.remove(key)
        if (index != null && key in owned) hvacHardware?.setHvacRelay(index, false)
        continue
      }
      val confirmedOn = if (index != null) gpio else relay?.confirmedOn
      val reportAt = if (index != null) wall else relay?.hvacRelayReportAtMs
      fun switch(on: Boolean): Boolean =
        if (index != null) hvacHardware?.setHvacRelay(index, on) == true else setDeviceOn(key, on)
      val retryDelay = if (key in hardStops && demands[key] != true) 5000L else 60_000L
      val retryAllowed = hvacSourceAttempts[key]?.let { now - it >= retryDelay } != false
      val coolingSource = functions[key]?.contains(SuplaHvacProtocol.Subfunction.COOL) == true
      // Require five minutes of observed OFF before starting a cooling
      // source, including after a tablet or gateway restart.
      val fresh = reportAt?.let { wall - it in 0L..600_000L } == true
      if (confirmedOn == false && fresh) sourceFirstSeenOff.putIfAbsent(key, now)
      else sourceFirstSeenOff.remove(key)
      if (confirmedOn == true && fresh) sourceFirstSeenOn.putIfAbsent(key, now)
      else sourceFirstSeenOn.remove(key)
      val offTime = maxOf(if (coolingSource) 300_000L else 0L, (minOff[key] ?: 0) * 1000L)
      val canStart = offTime == 0L || sourceFirstSeenOff[key]?.let { now - it >= offTime } == true
      val onTime = (minOn[key] ?: 0) * 1000L
      val canStop = key in hardStops || key !in demands || onTime == 0L || !fresh ||
        sourceFirstSeenOn[key]?.let { now - it >= onTime } == true
      val action = ZigbeeTrvHvacProtocol.sourceAction(demands[key] == true, owned[key],
        confirmedOn, reportAt, wall, retryAllowed)
      if (action == ZigbeeTrvHvacProtocol.SourceAction.ON && !canStart) continue
      if (action == ZigbeeTrvHvacProtocol.SourceAction.OFF && !canStop) continue
      when (action) {
        ZigbeeTrvHvacProtocol.SourceAction.NONE -> Unit
        ZigbeeTrvHvacProtocol.SourceAction.RELEASE -> prefs.edit().remove("${key}_source_owned").commit()
        ZigbeeTrvHvacProtocol.SourceAction.ON -> {
          if (!prefs.edit().putLong("${key}_source_owned", wall).commit()) continue
          hvacSourceAttempts[key] = now
          sourceFirstSeenOff.remove(key)
          if (!switch(true) && key !in owned && index == null)
            prefs.edit().remove("${key}_source_owned").commit()
          // With GPIO, retain ownership even if the readback failed; the
          // command may have reached hardware, so an OFF retry is necessary.
        }
        ZigbeeTrvHvacProtocol.SourceAction.OFF -> {
          hvacSourceAttempts[key] = now
          switch(false)
        }
      }
    }
  }

  /** Returns true while a timer owns the heating valve, including an expired
   * timer waiting for the original manual/off state to be confirmed. */
  @Synchronized private fun tickTrvCountdown(device: ZigbeeDevice, timer: ZigbeeTrvCountdown,
    now: Long): Boolean {
    val context = appContext ?: return true
    val key = device.eui64.uppercase()
    if (trvCountdown(key) != timer) return false
    val active = timer.active(System.currentTimeMillis())
    if (!active && timer.resumeMode == 1) {
      // The weekly schedule was suspended, not replaced. Use the current
      // quarter on return, even after an offline interval.
      if (!ZigbeeTrvScheduleStore.active(context, key) && !setTrvScheduleActive(device, true)) return true
      if (!clearTrvCountdown(key)) return true
      trvCountdownRuns.remove(key)
      trvScheduleRuns.remove(key)
      return false
    }
    if (device.thermostatScheduleActive || device.thermostatScheduleOverride)
      updateDevice(key) { it.copy(thermostatScheduleActive = false, thermostatScheduleOverride = false) }
    trvScheduleRuns.remove(key)
    if (device.reachable != true || thermostatDevice(key) == null) return true
    if (device.thermostatPending.keys.any { it == 0x0012 || it == 0x001C }) return true
    val target = timer.target(System.currentTimeMillis())
    if (target.centi != null && device.heatRange?.contains(target.centi) != true) return true
    if (target.mode == 1) return true // expiry at the boundary; next tick restores the schedule
    val run = trvCountdownRuns[key]?.takeIf { it.timer == timer && it.target == target }
      ?: CountdownRun(timer, target)
    val observed = device.thermostatSystemMode == target.mode &&
      (target.centi == null || device.thermostatSetpointCenti == target.centi)
    if (observed) {
      if (!active) {
        if (clearTrvCountdown(key)) trvCountdownRuns.remove(key)
      } else trvCountdownRuns[key] = run.copy(confirmed = true, mismatchAt = 0)
      return true
    }
    if (active && run.confirmed && device.thermostatSystemMode != null &&
        (target.centi == null || device.thermostatSetpointCenti != null)) {
      // Physical adjustment cancels a confirmed timer rather than fighting the occupant.
      if (run.mismatchAt == 0L) trvCountdownRuns[key] = run.copy(mismatchAt = now)
      else if (now - run.mismatchAt >= 5000L && setTrvScheduleActive(device, false)) {
        if (clearTrvCountdown(key)) trvCountdownRuns.remove(key)
      }
      return true
    }
    // Set temperature first, then enable heat; throttle retries independently
    // for the two attributes. Do not lose the restore record on radio failure.
    val attr = if (target.centi != null && device.thermostatSetpointCenti != target.centi) 0x0012 else 0x001C
    if (run.lastAttribute == attr && run.lastAttempt != 0L && now - run.lastAttempt < 60_000L) return true
    val value = if (attr == 0x0012) target.centi ?: return true else target.mode
    if (queueThermostatWrite(key, attr, if (attr == 0x0012) 0x29 else 0x30, value, 200L))
      trvCountdownRuns[key] = run.copy(lastAttribute = attr, lastAttempt = now)
    return true
  }

  @Volatile private var hvacHardware: ZigbeeHvacHardware? = null
  internal fun attachHvacHardware(hardware: ZigbeeHvacHardware) { hvacHardware = hardware }

  private fun tabletRelayIndex(key: String?): Int? = when (key) {
    "TABLET_RELAY_1" -> 1
    "TABLET_RELAY_2" -> 2
    else -> null
  }

  /** Even if Zigbee is unavailable, tablet GPIO can be switched OFF for
   * outputs we own. Never take ownership of an already manually ON relay. */
  @Synchronized private fun stopOwnedTabletRelays() {
    val prefs = trvLinks() ?: return
    val hardware = hvacHardware ?: return
    for (index in 1..2) {
      val key = "TABLET_RELAY_${index}_source_owned"
      if (prefs.contains(key) && hardware.setHvacRelay(index, false))
        prefs.edit().remove(key).commit()
    }
  }

  internal fun trvPolicy(eui: String): SuplaHvacLocalPolicy.Settings =
    SuplaHvacLocalPolicy.decode(trvLinks()?.getString("${eui.uppercase()}_policy", null))

  internal fun trvWindowDelay(eui: String): Int =
    trvLinks()?.getInt("${eui.uppercase()}_window_delay", SuplaHvacLocalPolicy.DEFAULT_WINDOW_DELAY) ?: SuplaHvacLocalPolicy.DEFAULT_WINDOW_DELAY

  @Synchronized internal fun setTrvWindowDelay(eui: String, seconds: Int): Boolean =
    seconds in 0..600 && trvLinks()?.edit()?.putInt("${eui.uppercase()}_window_delay", seconds)?.commit() == true

  @Synchronized internal fun trvWindowBinding(eui: String): ZigbeeTrvHvacProtocol.WindowBinding {
    val key = eui.uppercase()
    val values = trvLinks()?.all.orEmpty()
    val active = values["${key}_window"] as? String
    return ZigbeeTrvHvacProtocol.WindowBinding(active,
      if (active == null) values["${key}_window_saved"] as? String else null,
      values["${key}_window_pending"] == true)
  }

  @Synchronized internal fun trvWindowSelection(eui: String): ZigbeeTrvHvacProtocol.WindowSelection {
    val binding = trvWindowBinding(eui)
    return ZigbeeTrvHvacProtocol.WindowSelection(binding.active, binding.pending)
  }

  @Synchronized internal fun acknowledgeTrvWindowSensor(eui: String, confirmed: String?) {
    val key = eui.uppercase()
    val binding = trvWindowBinding(key)
    if (binding.acknowledge(confirmed) != binding)
      trvLinks()?.edit()?.remove("${key}_window_pending")?.commit()
  }

  /** Use the existing acknowledged Cloud relation (active link only).
   * Disabling keeps its EUI in the local retained slot; no separate REST call. */
  @Synchronized private fun saveTrvWindowBinding(key: String,
    old: ZigbeeTrvHvacProtocol.WindowBinding, next: ZigbeeTrvHvacProtocol.WindowBinding): Boolean {
    if (old == next) return true
    val prefs = trvLinks() ?: return false
    val edit = prefs.edit()
    if (old.active != next.active) edit.remove("${key}_window_since")
    if (next.active == null) edit.remove("${key}_window") else edit.putString("${key}_window", next.active)
    if (next.remembered == null) edit.remove("${key}_window_saved")
    else edit.putString("${key}_window_saved", next.remembered)
    if (next.pending) edit.putBoolean("${key}_window_pending", true) else edit.remove("${key}_window_pending")
    // If already open when (re-)enabled, start a new delay now, not at an
    // opening that occurred while the reaction was disabled.
    if (old.active != next.active && next.active != null) {
      val sensor = _state.value.devices.firstOrNull { it.eui64.equals(next.active, true) && it.isTrvWindowSensor }
      val reading = contactReading(sensor)
      val now = System.currentTimeMillis()
      if (reading?.open == true && reading.receivedAtMs != null && deviceAvailability(sensor) == true &&
          now >= 1735689600000L) edit.putLong("${key}_window_since", now)
    }
    return edit.commit()
  }

  @Synchronized internal fun setTrvWindowSensor(eui: String, sensor: String?): Boolean {
    val key = eui.uppercase()
    val old = trvWindowBinding(key)
    val selected = sensor?.uppercase()
    if (selected == key) return false
    return saveTrvWindowBinding(key, old, old.selected(selected))
  }

  @Synchronized internal fun setTrvWindowEnabled(eui: String, enabled: Boolean): Boolean {
    val key = eui.uppercase()
    val old = trvWindowBinding(key)
    if (old.assigned == null) return false
    return saveTrvWindowBinding(key, old, old.toggled(enabled))
  }

  /** Capture BOTH transitions, even if close/reopen occurs between two HVAC
   * ticks. Repeated open reports preserve the original deadline. */
  @Synchronized private fun recordTrvWindowContact(eui: String, open: Boolean, now: Long) {
    val prefs = trvLinks() ?: return
    if (open && now < 1735689600000L) return
    val edit = prefs.edit()
    var changed = false
    for ((field, value) in prefs.all) {
      if (!field.endsWith("_window") || value !is String || !value.equals(eui, true)) continue
      val startField = "${field}_since"
      val previous = prefs.getLong(startField, 0)
      val next = SuplaHvacLocalPolicy.windowStarted(previous, open, now)
      if (previous == next) continue
      if (next == 0L) edit.remove(startField) else edit.putLong(startField, next)
      changed = true
    }
    if (changed && !edit.commit()) Log.w(TAG, "Nie zapisano czasu reakcji czujnika okna $eui")
  }

  /** Read-only snapshot for the dial; does not poll Zigbee or mutate the timer. */
  @Synchronized internal fun trvWindowProgress(eui: String, now: Long): SuplaHvacLocalPolicy.WindowProgress {
    val key = eui.uppercase()
    val binding = trvWindowBinding(key)
    val sensor = _state.value.devices.firstOrNull { it.eui64.equals(binding.assigned, true) && it.isTrvWindowSensor }
    val reading = contactReading(sensor)?.takeIf { it.receivedAtMs != null }
    return SuplaHvacLocalPolicy.windowProgress(binding.enabled, reading?.open,
      trvLinks()?.getLong("${key}_window_since", 0L) ?: 0L, now, trvWindowDelay(key),
      policyDecisions[key], trvPolicyStatus(key), trvPolicyHold(key)?.decision == SuplaHvacLocalPolicy.Decision.WINDOW)
  }

  internal fun trvPolicyHold(eui: String): SuplaHvacLocalPolicy.Hold? =
    SuplaHvacLocalPolicy.Hold.decode(trvLinks()?.getString("${eui.uppercase()}_hold", null))

  internal fun trvHeldTarget(eui: String): ZigbeeTrvSchedule.Target? {
    val hold = trvPolicyHold(eui) ?: return null
    val context = appContext
    val wall = System.currentTimeMillis()
    val timer = trvCountdown(eui)
    val master = trvHvacLinks(eui).master
    if (master != null) {
      val device = _state.value.devices.firstOrNull { it.eui64.equals(master, true) }
      if (device != null) return ZigbeeTrvSchedule.Target(device.thermostatSystemMode ?: hold.mode,
        device.thermostatSetpointCenti ?: hold.centi)
    }
    if (timer != null && timer.target(wall).mode != 1) return timer.target(wall)
    if (context != null && (ZigbeeTrvScheduleStore.active(context, eui) || timer?.target(wall)?.mode == 1))
      return ZigbeeTrvScheduleStore.overrideSetpoint(context, eui)?.let { ZigbeeTrvSchedule.Target(4, it) }
        ?: ZigbeeTrvScheduleStore.read(context, eui).targetNow().let {
          if (it.mode == 3) ZigbeeTrvSchedule.Target(0) else it
        }
    return ZigbeeTrvSchedule.Target(hold.mode, hold.centi)
  }

  private fun saveTrvPolicyHold(key: String, hold: SuplaHvacLocalPolicy.Hold?): Boolean {
    val prefs = trvLinks() ?: return false
    val edit = prefs.edit()
    if (hold == null) edit.remove("${key}_hold") else edit.putString("${key}_hold", hold.encode())
    return edit.commit()
  }

  private val policyDecisions = java.util.concurrent.ConcurrentHashMap<String, SuplaHvacLocalPolicy.Decision>()
  private val policyConfirmed = java.util.concurrent.ConcurrentHashMap<String, SuplaHvacLocalPolicy.Decision>()
  private val policyAttempts = mutableMapOf<String, SuplaHvacLocalPolicy.WriteAttempt>()
  // A monotonic timestamp from actual incoming radio traffic, not a periodic
  // devices snapshot, restored Last Seen, or outgoing APS delivery status.
  private val lastTrvFrameElapsed = java.util.concurrent.ConcurrentHashMap<String, Long>()
  private val policyWindowReads = mutableMapOf<String, Long>()
  internal fun trvPolicyStatus(eui: String): SuplaHvacLocalPolicy.Decision =
    policyConfirmed[eui.uppercase()] ?: SuplaHvacLocalPolicy.Decision.NORMAL

  private fun policyTemperature(device: ZigbeeDevice?, wall: Long): Int? =
    if (device != null && deviceAvailability(device) == true &&
      ZigbeeClimatePolicy.isFresh(device.lastClimateReportAtMs, wall))
      ZigbeeClimatePolicy.temperature(device.temperatureCelsius)?.let { (it * 100).roundToInt() }
    else null

  private fun policyAuxiliaryType(eui: String): Boolean {
    val links = trvThermometerLinks(eui)
    return links.auxiliary != null && links.auxiliaryType.ordinal in 2..5
  }

  /** Start the delay at a confirmed opening, persist it across restarts and
   * never interpret a missing report as a closed window. */
  @Synchronized private fun policyWindowOpen(key: String, wall: Long, elapsed: Long): Boolean {
    val prefs = trvLinks() ?: return false
    val field = "${key}_window_since"
    val sensorEui = trvSensorLink(key, "window") ?: return false
    val sensor = _state.value.devices.firstOrNull { it.eui64.equals(sensorEui, true) && it.isTrvWindowSensor }
    val start = prefs.getLong(field, 0)
    val reading = contactReading(sensor)
    val reported = reading?.receivedAtMs != null
    if (!reported && policyWindowReads[sensorEui]?.let { elapsed - it < 300_000L } != true) {
      policyWindowReads[sensorEui] = elapsed
      readTrvWindowSensor(sensorEui)
    }
    if (reported && reading?.open == false) {
      if (start != 0L) prefs.edit().remove(field).commit()
      return false
    }
    val heldByWindow = trvPolicyHold(key)?.decision == SuplaHvacLocalPolicy.Decision.WINDOW
    if (start > 0) return SuplaHvacLocalPolicy.windowBlocks(start, wall, trvWindowDelay(key),
      reading?.open?.takeIf { reported }, heldByWindow)
    if (reported && reading?.open == true) {
      if (!prefs.edit().putLong(field, wall).commit()) return true
      return SuplaHvacLocalPolicy.windowBlocks(wall, wall, trvWindowDelay(key), true, heldByWindow)
    }
    // A cached open state is not a new, confirmed event. A persisted hold
    // stays in force until an actual close is received.
    return heldByWindow
  }

  private fun evaluateTrvPolicy(device: ZigbeeDevice, wall: Long, elapsed: Long): SuplaHvacLocalPolicy.Decision {
    val key = device.eui64.uppercase()
    val settings = trvPolicy(key)
    val cooling = trvSubfunction(key) == SuplaHvacProtocol.Subfunction.COOL
    val links = trvThermometerLinks(key)
    val auxiliary = policyAuxiliaryType(key)
    val linkedWindow = trvSensorLink(key, "window") != null
    val hold = trvPolicyHold(key)
    // Apply error handling also when no other SUPLA policy is configured.
    // Wait for a real mode and first measurement before judging an ordinary
    // native thermostat; don't manufacture an OFF hold during discovery.
    val active = cooling || settings.protection || (auxiliary && settings.auxiliaryLimits) ||
      linkedWindow || links.main != null || hold != null ||
      (device.thermostatSystemMode != null && (device.lastClimateReportAtMs != null || settings.outputOnError))
    if (!active) return SuplaHvacLocalPolicy.Decision.NORMAL
    val devices = _state.value.devices
    fun sensor(eui: String?): ZigbeeDevice? =
      if (eui == null || eui.equals(key, true)) device else devices.firstOrNull { it.eui64.equals(eui, true) }
    val enabled = if (cooling) trvCoolingState(key).enabled else {
      val context = appContext
      val timer = trvCountdown(key)
      val schedule = context != null && ZigbeeTrvScheduleStore.active(context, key)
      when {
        timer != null -> timer.target(wall).mode == 4
        schedule && context != null -> ZigbeeTrvScheduleStore.overrideSetpoint(context, key) != null ||
          ZigbeeTrvScheduleStore.read(context, key).targetNow().mode == 4
        hold != null -> hold.mode == 4
        else -> device.thermostatSystemMode in listOf(1, 4)
      }
    }
    val decision = SuplaHvacLocalPolicy.decision(settings, cooling, enabled,
      policyTemperature(sensor(links.main), wall), policyTemperature(sensor(links.auxiliary), wall),
      policyWindowOpen(key, wall, elapsed), auxiliary,
      policyDecisions[key] ?: hold?.decision ?: SuplaHvacLocalPolicy.Decision.NORMAL)
    if (decision == SuplaHvacLocalPolicy.Decision.SENSOR_ERROR_ON && !cooling) {
      // Only resume heating at a proven setpoint. If an external native
      // thermometer failed, wait until the valve confirms internal sensing.
      val saved = if (hold != null) hold.centi else device.thermostatSetpointCenti
      if (SuplaHvacLocalPolicy.errorHeatTarget(device.heatRange, saved) == null ||
          (links.main != null && device.thermostatSensorSelect != 0))
        return SuplaHvacLocalPolicy.Decision.SENSOR_ERROR
    }
    return decision
  }

  /** Override only mode/setpoint, never fabricate a sensor reading. Native
   * protection is still independent of the bridge. Persist restore first, then
   * wait for actual Zigbee reports before issuing the next step. */
  @Synchronized private fun tickHeatingPolicy(device: ZigbeeDevice, decision: SuplaHvacLocalPolicy.Decision,
    elapsed: Long): Boolean {
    val key = device.eui64.uppercase()
    val context = appContext ?: return false
    val normal = SuplaHvacLocalPolicy.Decision.NORMAL
    var hold = trvPolicyHold(key)
    if (decision == normal && hold == null) {
      policyConfirmed.remove(key)
      policyAttempts.remove(key)
      return false
    }
    if (decision != normal && hold?.decision != decision) {
      val confirmedMode = device.thermostatSystemMode
      val confirmedTemp = if (SuplaHvacLocalPolicy.sensorError(decision))
        SuplaHvacLocalPolicy.errorHeatTarget(device.heatRange, device.thermostatSetpointCenti)
      else device.thermostatSetpointCenti?.let { device.heatRange?.round(it) }
      val restore = hold ?: SuplaHvacLocalPolicy.Hold(
        if (confirmedMode in listOf(1, 4) && confirmedTemp != null) 4 else 0, confirmedTemp, decision)
      hold = restore.copy(decision = decision)
      // No automatic heat if the original state could not be persisted.
      if (!saveTrvPolicyHold(key, hold)) return true
      updateDevice(key) { d -> d.copy(thermostatPending = d.thermostatPending.filter { (attr, request) -> request.sent || attr >= 0x10000 }) }
      trvScheduleRuns.remove(key)
      trvCountdownRuns.remove(key)
      hvacFollowerAttempts.remove(key)
      policyAttempts.remove(key)
    }
    if (hold == null) return false
    if (decision == normal && (trvHvacLinks(key).master != null ||
        ZigbeeTrvScheduleStore.active(context, key) || trvCountdown(key) != null)) {
      if (device.thermostatPending.keys.any { it == 0x0012 || it == 0x001C }) return true
      if (!saveTrvPolicyHold(key, null)) return true
      policyConfirmed.remove(key)
      policyAttempts.remove(key)
      trvScheduleRuns.remove(key)
      trvCountdownRuns.remove(key)
      hvacFollowerAttempts.remove(key)
      return false
    }
    if (thermostatDevice(key) == null || deviceAvailability(device) != true ||
        device.thermostatCalibrationUntilElapsedMs > elapsed ||
        device.thermostatPending.keys.any { it == 0x0012 || it == 0x001C }) return true
    val mode = when {
      decision == normal -> hold.mode
      SuplaHvacLocalPolicy.blocksOutput(decision) -> 0
      else -> 4
    }
    val range = device.heatRange
    val centi = when (decision) {
      normal -> hold.centi
      SuplaHvacLocalPolicy.Decision.PROTECTION ->
        range?.let { ((trvPolicy(key).freeze + 99) / 50 * 50).coerceIn(it.min, it.max) } ?: return true
      SuplaHvacLocalPolicy.Decision.AUX_DEMAND -> range?.max ?: return true
      SuplaHvacLocalPolicy.Decision.SENSOR_ERROR_ON ->
        SuplaHvacLocalPolicy.errorHeatTarget(range, hold.centi) ?: return true
      else -> null
    }
    if (centi != null && range?.contains(centi) != true) return true
    val writes = SuplaHvacLocalPolicy.heatingWrites(decision, hold.decision, mode, centi,
      device.thermostatSystemMode, device.thermostatSetpointCenti)
    if (writes.isEmpty()) {
      if (decision == normal) {
        if (saveTrvPolicyHold(key, null)) {
          policyConfirmed.remove(key)
          policyAttempts.remove(key)
          if (hold.decision == SuplaHvacLocalPolicy.Decision.WINDOW)
            Log.d(TAG, "TRV $key window policy: NORMAL confirmed mode=${device.thermostatSystemMode}, setpoint=${device.thermostatSetpointCenti}")
        }
      } else {
        policyConfirmed[key] = decision
        // A confirmed intervention is finished; a subsequent physical change
        // is a new correction, not a retry of the previous successful write.
        policyAttempts.remove(key)
      }
      return true
    }
    policyConfirmed.remove(key)
    val paired = writes.size == 2
    val write = writes.first()
    val attr = if (paired) SuplaHvacLocalPolicy.WINDOW_RESTORE_PAIR else write.attribute
    val value = write.value
    val attempt = policyAttempts[key]
    val windowWakeRetry = decision == SuplaHvacLocalPolicy.Decision.WINDOW ||
      (decision == normal && hold.decision == SuplaHvacLocalPolicy.Decision.WINDOW)
    if (attempt?.delays(attr, value, elapsed, windowWakeRetry, lastTrvFrameElapsed[key]) == true) return true
    // After two unconfirmed paired writes, fall back to the already supported
    // individual setpoint command. Retain the same retry key/backoff so an
    // unsupported multi-attribute write cannot create a fast retry loop.
    val usePair = paired && !(attempt?.sameTarget(attr, value) == true && (attempt?.count ?: 0) >= 2)
    val queued = if (usePair) queueTrvWindowRestore(key, hold, value)
      else queueThermostatWrite(key, write.attribute, if (write.attribute == 0x0012) 0x29 else 0x30, value, 200L,
        policyWrite = true, expectedPolicy = decision to hold)
    if (queued) {
      policyAttempts[key] = attempt?.next(attr, value, elapsed) ?: SuplaHvacLocalPolicy.WriteAttempt(attr, value, elapsed)
      if (windowWakeRetry) {
        val fields = (if (usePair) writes else listOf(write)).joinToString { "${trvAttribute(it.attribute)}=${it.value}" }
        Log.d(TAG, "TRV $key window policy: ${decision.name}, $fields, restore=${hold.mode}/${hold.centi}, retry=${attempt?.sameTarget(attr, value) == true}")
      }
    }
    return true
  }

  // This method runs on the gateway context from tickHeatingPolicy. Send one
  // standard write request, then verify both attributes; no speculative state.
  private fun queueTrvWindowRestore(key: String, hold: SuplaHvacLocalPolicy.Hold, centi: Int): Boolean {
    val session = gatewaySession ?: return false
    val device = thermostatDevice(key) ?: return false
    if (device.heatRange?.contains(centi) != true || trvPolicyHold(key) != hold || hold.mode != 4 || hold.centi != centi ||
        trvSubfunction(key) != SuplaHvacProtocol.Subfunction.HEAT ||
        deviceAvailability(device) != true ||
        device.thermostatPending.keys.any { it == 0x0012 || it == 0x001C } ||
        evaluateTrvPolicy(device, System.currentTimeMillis(), android.os.SystemClock.elapsedRealtime()) !=
          SuplaHvacLocalPolicy.Decision.NORMAL) return false
    val token = android.os.SystemClock.elapsedRealtimeNanos()
    val seq = (token and 255L).toInt()
    val frame = SuplaHvacLocalPolicy.windowRestoreFrame(seq, centi)
    val writes = mapOf(0x0012 to ThermostatRequest(centi, token, sent = true),
      0x001C to ThermostatRequest(4, token, sent = true))
    updateDevice(key) { it.copy(thermostatPending = it.thermostatPending + writes, thermostatWriteStatus = null) }
    publish(JsonArray()
      .add(JsonObject().put("command", "zcl global direction 0").put("postDelayMs", 30))
      .add(JsonObject().put("command", "raw 0x0201 {$frame}").put("postDelayMs", 40))
      .add(JsonObject().put("command", "plugin device-table send {${device.eui64}} ${device.endpointId}").put("postDelayMs", 100)))
    SharedVertx.instance.setTimer(2500L) {
      session.context.runOnContext {
        if (gatewaySession !== session) return@runOnContext
        val current = thermostatDevice(key) ?: return@runOnContext
        val reads = JsonArray()
        for (attr in writes.keys) {
          if (current.thermostatPending[attr]?.token == token) appendThermostatRead(reads, current, attr)
        }
        if (reads.size() > 0) publish(reads)
      }
    }
    SharedVertx.instance.setTimer(15_000L) {
      session.context.runOnContext {
        if (gatewaySession !== session) return@runOnContext
        for (attr in writes.keys) finishThermostatRequest(key, attr, token, "Brak potwierdzenia – oczekiwanie na wznowienie.")
      }
    }
    return true
  }

  private fun tickTrvSchedules() {
    val context = appContext ?: return
    if (gatewaySession == null || !_state.value.gatewayConnected || !_state.value.networkUp ||
        _state.value.mode != ZigbeeMode.COORDINATOR || gatewayMaintenance) {
      stopOwnedTabletRelays()
      return
    }
    if (trvScheduleSession !== gatewaySession) {
      trvScheduleSession = gatewaySession
      trvScheduleRuns.clear()
      trvCountdownRuns.clear()
      trvRemoteFeeds.clear()
      trvRemoteSelectAttempt.clear()
      coolingDemandByTrv.clear()
      sourceFirstSeenOff.clear()
      sourceFirstSeenOn.clear()
      policyDecisions.clear()
      policyConfirmed.clear()
      policyAttempts.clear()
      lastTrvFrameElapsed.clear()
      policyWindowReads.clear()
    }
    // Never use an unsynchronised factory-reset clock to change heating.
    if (System.currentTimeMillis() < 1735689600000L) {
      stopOwnedTabletRelays()
      return
    }
    val now = android.os.SystemClock.elapsedRealtime()
    for (device in _state.value.devices.filter { it.supportsHeating }) {
      if (!device.isTrvGen2 && (device.heatRange == null || device.thermostatSystemMode == null || device.thermostatSetpointCenti == null)) continue
      val eui = device.eui64
      val key = eui.uppercase()
      val timer = trvCountdown(eui)
      val decision = evaluateTrvPolicy(device, System.currentTimeMillis(), now)
      val previousDecision = policyDecisions.put(key, decision)
      if (previousDecision != null && previousDecision != decision) policyAttempts.remove(key)
      if (trvSubfunction(eui) == SuplaHvacProtocol.Subfunction.COOL) {
        if (timer != null && !timer.active(System.currentTimeMillis())) clearTrvCountdown(key, timer)
        tickCoolingValve(device, now)
        if (device.thermostatSystemMode == 0) policyConfirmed[key] = decision
        else policyConfirmed.remove(key)
        trvScheduleRuns.remove(key)
        continue
      }
      tickTrvRemoteThermometer(device, now)
      if (tickHeatingPolicy(device, decision, now)) continue
      val master = trvHvacLinks(eui).master
      if (master != null) {
        // Do not run the follower's independent schedule in parallel.
        if (ZigbeeTrvScheduleStore.active(context, eui)) setTrvScheduleActive(device, false)
        trvScheduleRuns.remove(key)
        tickTrvMaster(device, master, now)
        continue
      }
      if (timer != null && timer.subfunction == SuplaHvacProtocol.Subfunction.HEAT &&
          tickTrvCountdown(device, timer, now)) continue
      trvCountdownRuns.remove(key)
      val active = ZigbeeTrvScheduleStore.active(context, eui)
      val override = ZigbeeTrvScheduleStore.overrideSetpoint(context, eui)
      val switchToManual = trvSwitchesToManual(eui)
      if (device.thermostatScheduleActive != active || device.thermostatScheduleOverride != (override != null) ||
          device.thermostatSwitchToManual != switchToManual)
        updateDevice(eui) { it.copy(thermostatScheduleActive = active, thermostatScheduleOverride = override != null,
          thermostatSwitchToManual = switchToManual) }
      if (!active) {
        trvScheduleRuns.remove(key)
        if (device.reachable == true && device.thermostatSystemMode == 4 && device.thermostatPending.isEmpty()) {
          ZigbeeTrvScheduleStore.rememberResumeMode(context, eui, 4)
          device.thermostatSetpointCenti?.let { ZigbeeTrvScheduleStore.rememberManualSetpoint(context, eui, it) }
        }
        continue
      }
      if (device.reachable != true || thermostatDevice(eui) == null) {
        trvScheduleRuns.remove(key)
        continue
      }
      val target = (override?.let { ZigbeeTrvSchedule.Target(4, it) }
        ?: ZigbeeTrvScheduleStore.read(context, eui).targetNow()).let {
        if (it.mode == 3) ZigbeeTrvSchedule.Target(0) else it
      }
      if (target.centi != null && device.heatRange?.contains(target.centi) != true) continue
      val run = trvScheduleRuns[key]?.takeIf { it.target == target } ?: TrvScheduleRun(target)
      if (device.thermostatPending.isNotEmpty()) {
        trvScheduleRuns[key] = run
        continue
      }
      val observed = device.thermostatSystemMode == target.mode &&
        (target.centi == null || device.thermostatSetpointCenti == target.centi)
      if (observed) {
        trvScheduleRuns[key] = run.copy(confirmed = true, mismatchAt = 0)
        continue
      }
      if (run.confirmed && device.thermostatSystemMode != null && device.thermostatSetpointCenti != null) {
        // Once the program was actually confirmed, honour a physical knob
        // change instead of fighting the occupant. Ignore brief stale reports.
        if (run.mismatchAt == 0L) trvScheduleRuns[key] = run.copy(mismatchAt = now)
        else if (now - run.mismatchAt >= 5000L) {
          val actual = device.thermostatSetpointCenti
          if (!trvSwitchesToManual(eui) && target.mode == 4 && device.thermostatSystemMode == 4 && actual != null) {
            if (ZigbeeTrvScheduleStore.setOverride(context, eui, actual)) {
              updateDevice(eui) { it.copy(thermostatScheduleOverride = true) }
              trvScheduleRuns.remove(key)
            }
          } else setTrvScheduleActive(device, false)
        }
        continue
      }
      // Never flood a sleepy or failed device, and do not queue old quarters
      // when the tablet or the gateway was offline.
      if (run.lastAttempt != 0L && now - run.lastAttempt < 60_000L) continue
      if (target.centi != null && device.thermostatSetpointCenti != target.centi)
        queueThermostatWrite(eui, 0x0012, 0x29, target.centi, 2000L)
      if (device.thermostatSystemMode != target.mode &&
          trvSubfunction(eui) == SuplaHvacProtocol.Subfunction.HEAT)
        queueThermostatWrite(eui, 0x001C, 0x30, target.mode, 200L)
      trvScheduleRuns[key] = run.copy(lastAttempt = now)
    }
    tickTrvHeatSources(now)
  }

  private fun queueThermostatWrite(eui64: String, attribute: Int, type: Int, value: Int, debounceMs: Long,
    force: Boolean = false, policyWrite: Boolean = false,
    expectedPolicy: Pair<SuplaHvacLocalPolicy.Decision, SuplaHvacLocalPolicy.Hold>? = null): Boolean {
    val session = gatewaySession ?: return false
    val device = thermostatDevice(eui64) ?: return false
    if (attribute >= 0x10000 && !device.isTrvGen2 &&
        !(attribute == TRV_NATIVE_HYSTERESIS_KEY && device.supportsSonoffHysteresis) &&
        !(device.supportsSonoffExternalThermometer && device.thermostatSensorSelect != null &&
          ((attribute == TRV_SENSOR_SELECT_KEY && type == 0x20 && value in 0..1) ||
            (attribute == TRV_EXTERNAL_TEMP_KEY && type == 0x29 && value in 0..9990))) &&
        !(device.supportsSonoffHysteresis && device.thermostatPidProfile?.let {
          attribute == it.attributeKey && type == it.zclType && it.decode(value) != null
        } == true)) return false
    if (attribute == 0x0012 && device.heatRange?.contains(value) != true) return false
    val token = android.os.SystemClock.elapsedRealtimeNanos()
    // All requests and incoming reports are serialized on the gateway context.
    // Only the newest unsent value for each attribute reaches the wire.
    session.context.runOnContext {
      if (gatewaySession !== session) return@runOnContext
      val current = thermostatDevice(device.eui64) ?: return@runOnContext
      val guarded = attribute == 0x0012 || attribute == 0x001C
      if (!policyWrite && guarded && trvSubfunction(device.eui64) == SuplaHvacProtocol.Subfunction.HEAT &&
          trvPolicyHold(device.eui64) != null) return@runOnContext
      val previous = current.thermostatPending[attribute]
      val observed = when (attribute) {
        0x0012 -> current.thermostatSetpointCenti
        TRV_CHILD_LOCK_KEY -> current.thermostatChildLock?.let { if (it) 1 else 0 }
        ZigbeeTrvAutoWindow.ATTRIBUTE_KEY -> current.thermostatAutoWindow.enabled?.let(ZigbeeTrvAutoWindow::encode)
        TRV_EXTERNAL_TEMP_KEY -> current.thermostatExternalCenti
        TRV_SENSOR_SELECT_KEY -> current.thermostatSensorSelect
        TRV_NATIVE_HYSTERESIS_KEY -> current.thermostatNativeHysteresis?.let { -it }
        else -> if (attribute == current.thermostatPidProfile?.attributeKey) current.thermostatPidMode
          else current.thermostatSystemMode
      }
      if (previous?.value == value || (!force && previous == null && observed == value)) return@runOnContext
      val request = ThermostatRequest(value, token)
      updateDevice(device.eui64) { it.copy(thermostatPending = it.thermostatPending + (attribute to request),
        thermostatWriteStatus = null) }
      SharedVertx.instance.setTimer(debounceMs) {
        if (gatewaySession !== session) return@setTimer
        val latest = _state.value.devices.firstOrNull { it.eui64.equals(device.eui64, true) }
        if (latest?.thermostatPending?.get(attribute)?.token != token) return@setTimer
        if (policyWrite && (trvPolicyHold(device.eui64) == null ||
            trvSubfunction(device.eui64) != SuplaHvacProtocol.Subfunction.HEAT)) {
          finishThermostatRequest(device.eui64, attribute, token, "Zmieniono konfigurację HVAC")
          return@setTimer
        }
        if (!policyWrite && guarded && trvSubfunction(device.eui64) == SuplaHvacProtocol.Subfunction.HEAT &&
            trvPolicyHold(device.eui64) != null) {
          finishThermostatRequest(device.eui64, attribute, token, "Ogrzewanie wstrzymane przez zabezpieczenie")
          return@setTimer
        }
        if (trvSubfunction(device.eui64) == SuplaHvacProtocol.Subfunction.COOL &&
            (attribute == 0x0012 || (attribute == 0x001C && value != 0))) {
          finishThermostatRequest(device.eui64, attribute, token, "Zmieniono podfunkcję HVAC")
          return@setTimer
        }
        val target = thermostatDevice(device.eui64)
        if (target == null) {
          finishThermostatRequest(device.eui64, attribute, token, "Nie wysłano polecenia")
          return@setTimer
        }
        if (attribute == 0x0012 && target.heatRange?.contains(value) != true) {
          finishThermostatRequest(device.eui64, attribute, token, "Nastawa poza zakresem urządzenia")
          return@setTimer
        }
        // A window can close/reopen during the debounce. Recheck the latest
        // physical contact and safety policy before sending an old write.
        if (expectedPolicy != null && (trvPolicyHold(device.eui64) != expectedPolicy.second ||
            evaluateTrvPolicy(target, System.currentTimeMillis(), android.os.SystemClock.elapsedRealtime()) != expectedPolicy.first)) {
          finishThermostatRequest(device.eui64, attribute, token, "Zmieniono stan czujnika lub nastawę HVAC")
          return@setTimer
        }
        if (attribute == ZigbeeTrvAutoWindow.ATTRIBUTE_KEY && !canWriteTrvAutoWindow(target)) {
          finishThermostatRequest(device.eui64, attribute, token, "Nie wysłano ustawienia automatycznego wykrywania okna.")
          return@setTimer
        }
        if (attribute == device.thermostatPidProfile?.attributeKey &&
            (target.thermostatPidProfile != device.thermostatPidProfile ||
              target.thermostatPidEnabled == null || deviceAvailability(target) != true ||
              !hasControllableCluster(target, "0xFC11") ||
              target.thermostatCalibrationUntilElapsedMs > android.os.SystemClock.elapsedRealtime())) {
          finishThermostatRequest(device.eui64, attribute, token, "Nie wysłano polecenia PID")
          return@setTimer
        }
        val bytes = (value and 0xFF).toString(16).padStart(2, '0') +
          if (type == 0x29) ((value shr 8) and 0xFF).toString(16).padStart(2, '0') else ""
        updateDevice(device.eui64) { it.copy(thermostatPending = it.thermostatPending +
          (attribute to request.copy(sent = true))) }
        // Only write. Verification is separate and never holds the command queue.
        publish(JsonArray()
          .add(JsonObject().put("command", "zcl global direction 0").put("postDelayMs", 30))
          .add(JsonObject().put("command", "zcl global write ${trvCluster(attribute)} ${trvAttribute(attribute)} ${relayHex(type)} {${bytes.uppercase()}}").put("postDelayMs", 40))
          .add(JsonObject().put("command", "plugin device-table send {${target.eui64}} ${target.endpointId}").put("postDelayMs", 100)))
        // Read only if this exact request is still pending. Never repeat a write.
        SharedVertx.instance.setTimer(2500L) {
          if (gatewaySession === session) {
            val check = thermostatDevice(device.eui64)
            if (check != null && check.thermostatPending[attribute]?.token == token) {
              val reads = JsonArray()
              appendThermostatRead(reads, check, attribute)
              publish(reads)
            }
          }
        }
        SharedVertx.instance.setTimer(15_000L) {
          if (gatewaySession === session)
            finishThermostatRequest(device.eui64, attribute, token, "Brak potwierdzenia – pokazano ostatni odczyt.")
        }
      }
    }
    return true
  }

  private fun finishThermostatRequest(eui64: String, attribute: Int, token: Long, status: String) {
    updateDevice(eui64) {
      if (it.thermostatPending[attribute]?.token == token)
        it.copy(thermostatPending = it.thermostatPending - attribute, thermostatWriteStatus = status)
      else it
    }
  }

  private fun isSonoffMiniR2(device: ZigbeeDevice): Boolean =
    device.manufacturerName.equals("SONOFF", true) && device.modelId.equals("ZBMINIR2", true)

  private fun isSonoffEnergyPlug(device: ZigbeeDevice): Boolean =
    ZigbeeS60Metering.supports(device.manufacturerName, device.modelId)

  private val plugAttributes = listOf(0x7004, 0x7005, 0x7006, 0x7009, 0x700A, 0x700B)
  private val lastPlugRead = mutableMapOf<String, Long>()
  private val meterPollAt = java.util.concurrent.ConcurrentHashMap<String, Long>()

  /** Independent of SUPLA Cloud: probe at most one device per timer tick. */
  private fun pollLocalZigbeeMeters() {
    val state = _state.value
    if (!state.gatewayConnected || !state.networkUp || state.mode != ZigbeeMode.COORDINATOR ||
      state.pairingEndTimeMs != null || autoBindActive != null || expertPending != null) return
    val now = android.os.SystemClock.elapsedRealtime()
    val live = state.devices.map { it.eui64 }.toSet()
    meterPollAt.keys.retainAll(live)
    val device = state.devices.filter { ZigbeeMetering.canProbe(it) && !isDeviceRemovalBlocked(it) && it.reachable != false &&
      it.otaPendingVersion == null && !it.modelId.isNullOrBlank() && !it.manufacturerName.isNullOrBlank() }
      .minByOrNull { meterPollAt[it.eui64] ?: Long.MIN_VALUE } ?: return
    if (meterPollAt[device.eui64]?.let { now - it < 60_000L } == true) return
    meterPollAt[device.eui64] = now
    readCloudPlugMeasurements(device.eui64, onDemand = false)
  }
  fun readPlugMeasurements(eui64: String, force: Boolean = true) {
    val device = plugSettingDevice(eui64) ?: return
    val key = device.eui64.uppercase()
    val now = android.os.SystemClock.elapsedRealtime()
    if (!force && now - (lastPlugRead[key] ?: 0L) < 60_000L) return
    lastPlugRead[key] = now
    readCloudPlugMeasurements(device.eui64, onDemand = true)
  }

  /** Cloud polling is independent of the local measurements dialog.
   * It reads only the three instantaneous values and the actual total counter.
   * Do not interrupt pairing, an expert operation, auto-bind or OTA.
   */
  internal fun readCloudPlugMeasurements(eui64: String, onDemand: Boolean = true): Boolean {
    val current = _state.value
    val device = current.devices.firstOrNull { it.eui64.equals(eui64, true) && ZigbeeMetering.canProbe(it) &&
      !isDeviceRemovalBlocked(it) && it.endpointId in 1..240 && it.reachable != false && it.modelId?.isNotBlank() == true &&
      !it.manufacturerName.isNullOrBlank() } ?: return false
    if (!current.gatewayConnected || !current.networkUp || current.mode != ZigbeeMode.COORDINATOR || expertPending != null ||
        autoBindActive != null || inchingPending != null ||
        current.pairingEndTimeMs?.let { it > System.currentTimeMillis() } == true ||
        current.devices.any { it.otaPendingVersion != null }) return false
    val commands = JsonArray()
    fun read(cluster: Int, attribute: Int) {
      commands.add(JsonObject().put("command", "zcl global direction 0").put("postDelayMs", 30))
        .add(JsonObject().put("command", "zcl global read ${relayHex(cluster)} ${relayHex(attribute)}").put("postDelayMs", 40))
        .add(JsonObject().put("command", "plugin device-table send {${device.eui64}} ${device.endpointId}").put("postDelayMs", 250))
    }
    val now = android.os.SystemClock.elapsedRealtime()
    if (onDemand) meterPollAt[device.eui64] = now
    val valueInterval = if (onDemand) 10_000L else 60_000L
    fun fresh(attr: Int, interval: Long) =
      device.plugMeasurementTimes[attr]?.let { now - it in 0L until interval } == true
    fun measurement(cluster: Int, attr: Int, interval: Long = valueInterval) {
      if (!fresh(attr, interval)) read(cluster, attr)
    }
    fun scale(cluster: Int, attr: Int) {
      if (device.plugMetering[attr] == null || !fresh(attr, 86_400_000L)) read(cluster, attr)
    }
    val privateSonoff = ZigbeeMetering.privateSonoff(device)
    if (privateSonoff) {
      for (attr in ZigbeeS60Metering.instantaneousAttributes) measurement(0xFC11, attr)
      if (onDemand) for (attr in listOf(0x7009, 0x700A, 0x700B)) measurement(0xFC11, attr, 60_000L)
    }
    // A verified native measurement method is sufficient. Avoid sending a
    // second set of instantaneous queries through the standard cluster.
    if (ZigbeeMetering.standardElectrical(device)) {
      val nativeForStandard = mapOf(
        ZigbeeMetering.VOLTAGE to ZigbeeS60Metering.VOLTAGE,
        ZigbeeMetering.CURRENT to ZigbeeS60Metering.CURRENT,
        ZigbeeMetering.POWER to ZigbeeS60Metering.POWER)
      val needStandard = ZigbeeMetering.electricalValues.filter { attr ->
        !privateSonoff || nativeForStandard[attr]?.let { fresh(it, 180_000L) } != true
      }
      needStandard.forEach { measurement(0x0B04, it) }
      if (needStandard.isNotEmpty())
        ZigbeeMetering.electricalScales.forEach { scale(0x0B04, it) }
    }
    if (ZigbeeMetering.standardMetering(device)) {
      measurement(0x0702, ZigbeeS60Metering.TOTAL, 60_000L)
      if (!ZigbeeMetering.standardElectrical(device) &&
          (!privateSonoff || !fresh(ZigbeeS60Metering.POWER, 180_000L)))
        measurement(0x0702, ZigbeeMetering.DEMAND)
      if (!privateSonoff) scale(0x0702, ZigbeeMetering.UNIT)
      scale(0x0702, ZigbeeS60Metering.MULTIPLIER)
      scale(0x0702, ZigbeeS60Metering.DIVISOR)
    }
    if (commands.size() == 0) return true
    publishBackgroundReads(commands, urgent = onDemand)
    return true
  }

  enum class PlugSetting(val cluster: Int, val attribute: Int, val type: Int, val values: List<Int>) {
    POWER_ON(0x0006, 0x4003, 0x30, listOf(0, 1, 2, 255)),
    LED(0xFC11, 0x0001, 0x10, listOf(0, 1)),
    OUTLET_PROTECT(0xFC11, 0x7007, 0x20, listOf(0, 1))
  }

  private fun plugSettingDevice(eui64: String): ZigbeeDevice? =
    _state.value.devices.firstOrNull { it.eui64.equals(eui64, true) &&
      isSonoffEnergyPlug(it) && !isDeviceRemovalBlocked(it) && it.canToggle && it.endpointId in 1..240 && it.reachable != false &&
      _state.value.gatewayConnected && _state.value.networkUp && it.otaPendingVersion == null }

  // S60 private CHAR_STR 0x7003: length, group=4, data length, three masks,
  // then enabled thresholds in current/voltage/power order (milli-units, LE).
  private val pendingPlugThresholds = mutableMapOf<String, Map<Int, Long>>()
  private fun decodePlugThresholds(raw: String?): Map<Int, Long>? {
    val hex = raw?.trim()?.removePrefix("0x")?.removePrefix("0X")?.replace(" ", "") ?: return null
    if (hex.length !in 12..60 || hex.length % 2 != 0 || !hex.matches(Regex("[0-9a-fA-F]+"))) return null
    val b = hex.chunked(2).map { it.toInt(16) }
    if (b[0] != b.size - 1 || b[1] != 4 || b[2] != b.size - 3 || b.subList(3, 6).any { it !in 0..3 }) return null
    var offset = 6
    val result = mutableMapOf<Int, Long>()
    for (group in 0..2) for (bit in 0..1) {
      if (b[3 + group] and (1 shl bit) == 0) continue
      if (offset + 4 > b.size) return null
      var value = 0L
      for (i in 0..3) value = value or (b[offset + i].toLong() shl (8 * i))
      result[group * 2 + bit] = value
      offset += 4
    }
    return result.takeIf { offset == b.size }
  }

  fun readPlugThresholds(eui64: String) {
    val device = plugSettingDevice(eui64) ?: return
    pendingPlugThresholds.remove(device.eui64.uppercase())
    updateDevice(eui64) { it.copy(plugThresholds = null, plugThresholdStatus = "Oczekiwanie na odczyt") }
    publish(JsonArray()
      .add(JsonObject().put("command", "zcl global direction 0").put("postDelayMs", 30))
      .add(JsonObject().put("command", "zcl global read 0xFC11 0x7003").put("postDelayMs", 40))
      .add(JsonObject().put("command", "plugin device-table send {${device.eui64}} ${device.endpointId}").put("postDelayMs", 250)))
  }

  fun writePlugThresholds(eui64: String, current: Long, power: Long, voltage: Long?): Boolean {
    val device = plugSettingDevice(eui64) ?: return false
    val previous = device.plugThresholds ?: return false
    val limits = ZigbeeS60ThresholdLimits.forModel(device.modelId) ?: return false
    if (!limits.accepts(current, power, voltage)) return false
    val requested = previous.toMutableMap()
    requested[0] = current
    requested[4] = power
    if (voltage == null) requested.remove(2) else requested[2] = voltage
    // Do not discard existing lower limits or write contradictory ranges.
    for (group in 0..2) {
      val high = requested[group * 2]
      val low = requested[group * 2 + 1]
      if (low != null && high != null && low >= high) return false
    }
    val bytes = mutableListOf(0, 4, 0, 0, 0, 0)
    for (group in 0..2) for (bit in 0..1) {
      val value = requested[group * 2 + bit] ?: continue
      bytes[3 + group] = bytes[3 + group] or (1 shl bit)
      for (i in 0..3) bytes.add(((value shr (8 * i)) and 255L).toInt())
    }
    bytes[0] = bytes.size - 1
    bytes[2] = bytes.size - 3
    val payload = bytes.joinToString(" ") { it.toString(16).padStart(2, '0').uppercase() }
    pendingPlugThresholds[device.eui64.uppercase()] = requested.toMap()
    updateDevice(eui64) { it.copy(plugThresholds = null, plugThresholdStatus = "Oczekiwanie na potwierdzenie zapisu") }
    publish(JsonArray()
      .add(JsonObject().put("command", "zcl global direction 0").put("postDelayMs", 30))
      .add(JsonObject().put("command", "zcl global write 0xFC11 0x7003 0x42 {$payload}").put("postDelayMs", 40))
      .add(JsonObject().put("command", "plugin device-table send {${device.eui64}} ${device.endpointId}").put("postDelayMs", 400))
      .add(JsonObject().put("command", "zcl global direction 0").put("postDelayMs", 30))
      .add(JsonObject().put("command", "zcl global read 0xFC11 0x7003").put("postDelayMs", 40))
      .add(JsonObject().put("command", "plugin device-table send {${device.eui64}} ${device.endpointId}").put("postDelayMs", 250)))
    return true
  }

  data class PlugInching(val enabled: Boolean, val turnOn: Boolean, val halfSeconds: Int)

  fun lastPlugInching(eui64: String): PlugInching? {
    val prefs = appContext?.getSharedPreferences("zigbee_s60_inching_v1", Context.MODE_PRIVATE) ?: return null
    val key = eui64.uppercase()
    val time = prefs.getInt("${key}_time", -1)
    if (time !in 1..7199) return null
    return PlugInching(prefs.getBoolean("${key}_enabled", false),
      prefs.getBoolean("${key}_turnOn", false), time)
  }

  private var plugInchingSequence = (System.nanoTime() and 255L).toInt()
  private data class InchingPending(val eui: String, val ep: Int, val token: Long)
  @Volatile private var inchingPending: InchingPending? = null
  private val _plugInchingStatus = MutableStateFlow<Map<String, String>>(emptyMap())
  val plugInchingStatus = _plugInchingStatus.asStateFlow()

  private fun setInchingStatus(eui: String, status: String) {
    _plugInchingStatus.value = _plugInchingStatus.value + (eui.uppercase() to status)
    Log.i("ZigbeeInching", status)
    appendLog("-- Inching: $status --")
  }

  private fun receivePlugInching(root: JsonObject, eui: String, cluster: Int) {
    val p = inchingPending ?: return
    if (cluster != 0xFC11 || !p.eui.equals(eui, true) ||
        ZigbeeDeviceEngine.decodeZcl(root)?.endpoint != p.ep) return
    val cmd = root.getString("commandId").orEmpty()
    val raw = root.getString("commandData").orEmpty()
    Log.i("ZigbeeInching", "RX $cmd data=$raw status=${root.getValue("status")}")
    appendLog("-- Inching RX: $cmd data=$raw status=${root.getValue("status")} --")
    if (root.getBoolean("clusterSpecific", false) || !cmd.equals("0x0B", true)) return
    val hex = raw.removePrefix("0x").removePrefix("0X").replace(" ", "")
    if (hex.length != 4 || !hex.startsWith("01", true)) return
    val status = hex.substring(2).toIntOrNull(16) ?: return
    inchingPending = null
    setInchingStatus(eui, if (status == 0) "Urządzenie potwierdziło polecenie ZCL. Sprawdź działanie timera."
      else "Urządzenie odrzuciło polecenie: ZCL 0x" + status.toString(16).uppercase().padStart(2, '0'))
  }


  fun sendPlugInching(eui64: String, config: PlugInching): Boolean {
    // S60 and ZBMINIR2 share protocolData, but metering remains S60-only.
    val device = plugSettingDevice(eui64) ?: relaySettingDevice(eui64) ?: return false
    // Keep the existing per-EUI64 preference namespace for S60 compatibility.
    val prefs = appContext?.getSharedPreferences("zigbee_s60_inching_v1", Context.MODE_PRIVATE) ?: return false
    if (config.halfSeconds !in 1..7199 || endpoint == null || gatewayId == null ||
        _state.value.mode != ZigbeeMode.COORDINATOR || expertPending != null || autoBindActive != null || inchingPending != null) return false
    // SONOFF private protocolData command, manufacturer 0x1286, channel 1.
    val data = mutableListOf(0x01, 0x17, 0x07, 0x80,
      (if (config.enabled) 0x80 else 0) or (if (config.turnOn) 1 else 0),
      0, config.halfSeconds and 255, (config.halfSeconds shr 8) and 255, 0, 0)
    data.add(data.fold(0) { checksum, value -> checksum xor value })
    plugInchingSequence = (plugInchingSequence + 1) and 255
    val frame = (listOf(0x05, 0x86, 0x12, plugInchingSequence, 0x01) + data)
      .joinToString(" ") { it.toString(16).padStart(2, '0').uppercase() }
    val token = System.nanoTime()
    inchingPending = InchingPending(device.eui64, device.endpointId, token)
    setInchingStatus(eui64, "Oczekiwanie na odpowiedź urządzenia (10 s)")
    Log.i("ZigbeeInching", "TX FC11: $frame endpoint=${device.endpointId}")
    publish(JsonArray()
      .add(JsonObject().put("command", "zcl global direction 0").put("postDelayMs", 100))
      .add(JsonObject().put("command", "raw 0xFC11 {$frame}").put("postDelayMs", 100))
      .add(JsonObject().put("command", "plugin device-table send {${device.eui64}} ${device.endpointId}").put("postDelayMs", 250)))
    SharedVertx.instance.setTimer(10_000L) {
      if (inchingPending?.token == token) {
        inchingPending = null
        setInchingStatus(eui64, "Brak odpowiedzi ZCL. Sprawdź timer i log ZigbeeInching.")
      }
    }
    val key = device.eui64.uppercase()
    prefs.edit().putBoolean("${key}_enabled", config.enabled)
      .putBoolean("${key}_turnOn", config.turnOn).putInt("${key}_time", config.halfSeconds).apply()
    return true
  }

  fun readPlugSettings(eui64: String) {
    val device = plugSettingDevice(eui64) ?: return
    updateDevice(eui64) { it.copy(plugSettings = emptyMap()) }
    val commands = JsonArray()
    for (setting in PlugSetting.entries) {
      commands.add(JsonObject().put("command", "zcl global direction 0").put("postDelayMs", 30))
        .add(JsonObject().put("command", "zcl global read ${relayHex(setting.cluster)} ${relayHex(setting.attribute)}").put("postDelayMs", 40))
        .add(JsonObject().put("command", "plugin device-table send {${device.eui64}} ${device.endpointId}").put("postDelayMs", 250))
    }
    publish(commands)
  }

  fun writePlugSetting(eui64: String, setting: PlugSetting, value: Int) {
    val device = plugSettingDevice(eui64) ?: return
    if (value !in setting.values || device.plugSettings[setting.name] !in setting.values) return
    val bytes = value.toString(16).uppercase().padStart(2, '0')
    val address = "${relayHex(setting.cluster)} ${relayHex(setting.attribute)}"
    updateDevice(eui64) { it.copy(plugSettings = it.plugSettings - setting.name) }
    publish(JsonArray()
      .add(JsonObject().put("command", "zcl global direction 0").put("postDelayMs", 30))
      .add(JsonObject().put("command", "zcl global write $address ${relayHex(setting.type)} {$bytes}").put("postDelayMs", 40))
      .add(JsonObject().put("command", "plugin device-table send {${device.eui64}} ${device.endpointId}").put("postDelayMs", 400))
      .add(JsonObject().put("command", "zcl global direction 0").put("postDelayMs", 30))
      .add(JsonObject().put("command", "zcl global read $address").put("postDelayMs", 40))
      .add(JsonObject().put("command", "plugin device-table send {${device.eui64}} ${device.endpointId}").put("postDelayMs", 100)))
  }

  enum class ZigbeeRelaySetting(val cluster: Int, val attribute: Int, val type: Int, val values: List<Int>) {
    POWER_ON(0x0006, 0x4003, 0x30, listOf(0, 1, 2, 255)),
    TRIGGER(0xFC11, 0x0016, 0x20, listOf(0, 1, 2, 130)),
    LED(0xFC11, 0x0001, 0x10, listOf(0, 1)),
    TURBO(0xFC11, 0x0012, 0x29, listOf(9, 20)),
    DETACH(0xFC11, 0x0017, 0x10, listOf(0, 1))
  }

  private fun relaySettingDevice(eui64: String): ZigbeeDevice? =
    _state.value.devices.firstOrNull { it.eui64.equals(eui64, true) &&
      isSonoffMiniR2(it) && !isDeviceRemovalBlocked(it) && it.canToggle && it.endpointId in 1..240 && it.reachable != false &&
      _state.value.gatewayConnected && _state.value.networkUp && it.otaPendingVersion == null }

  private fun relayHex(value: Int): String = "0x" + value.toString(16).uppercase().padStart(4, '0')

  fun readRelaySettings(eui64: String) {
    val device = relaySettingDevice(eui64) ?: return
    updateDevice(eui64) { it.copy(relaySettings = emptyMap()) }
    val commands = JsonArray()
    for (setting in ZigbeeRelaySetting.entries) {
      commands.add(JsonObject().put("command", "zcl global direction 0").put("postDelayMs", 30))
        .add(JsonObject().put("command", "zcl global read ${relayHex(setting.cluster)} ${relayHex(setting.attribute)}").put("postDelayMs", 40))
        .add(JsonObject().put("command", "plugin device-table send {${device.eui64}} ${device.endpointId}").put("postDelayMs", 250))
    }
    publish(commands)
  }

  fun writeRelaySetting(eui64: String, setting: ZigbeeRelaySetting, value: Int) {
    val device = relaySettingDevice(eui64) ?: return
    if (value !in setting.values || device.relaySettings[setting.name] !in setting.values) return
    val bytes = value.toString(16).uppercase().padStart(2, '0') + if (setting.type == 0x29) "00" else ""
    val address = "${relayHex(setting.cluster)} ${relayHex(setting.attribute)}"
    updateDevice(eui64) { it.copy(relaySettings = it.relaySettings - setting.name) }
    val commands = JsonArray()
      .add(JsonObject().put("command", "zcl global direction 0").put("postDelayMs", 30))
      .add(JsonObject().put("command", "zcl global write $address ${relayHex(setting.type)} {$bytes}").put("postDelayMs", 40))
      .add(JsonObject().put("command", "plugin device-table send {${device.eui64}} ${device.endpointId}").put("postDelayMs", 400))
      .add(JsonObject().put("command", "zcl global direction 0").put("postDelayMs", 30))
      .add(JsonObject().put("command", "zcl global read $address").put("postDelayMs", 40))
      .add(JsonObject().put("command", "plugin device-table send {${device.eui64}} ${device.endpointId}").put("postDelayMs", 100))
    publish(commands)
  }

  private fun sendZclToEndpoint(device: ZigbeeDevice, command: String) {
    publish(JsonArray()
      .add(JsonObject().put("command", command).put("postDelayMs", 30))
      .add(JsonObject().put("command",
        "plugin device-table send {${device.eui64}} ${device.endpointId}").put("postDelayMs", 100)))
  }

  /** Universal ZCL LevelControl, 0..100% -> 1..254, keeping On/Off separate. */
  fun setDeviceBrightness(eui64: String, percent: Int): Boolean {
    val device = commandableLight(eui64, "0x0008") ?: return false
    val safe = percent.coerceIn(1, 100)
    val raw = (safe * 254 + 50) / 100
    // Restore the original, previously functional LevelControl With OnOff
    // command. It also brings the light on when level rises above zero.
    val command = if (usesEwelinkHs(device))
      "zcl level-control o-mv-to-level 0x${raw.toString(16).uppercase()} 0x0A"
    else "zcl level-control o-mv-to-level $raw 10"
    sendZclToEndpoint(device, command)
    updateDevice(device.eui64) { it.copy(brightnessPercent = safe, on = true) }
    appendLog("-- Zigbee ${device.eui64}: jasność $safe% / ep ${device.endpointId} --")
    return true
  }

  /**
   * Universal ColorControl MoveToColor (XY). Conversion from sRGB using
   * linear-light D65 XYZ works for XY-capable Zigbee lamps without model rules.
   */
  fun setDeviceColor(eui64: String, hueDegrees: Float, saturationPercent: Float, rgbBrightness: Int = 100): Boolean {
    val device = commandableLight(eui64, "0x0300") ?: return false
    if (usesEwelinkHs(device)) return setDeviceHueSaturation(eui64, hueDegrees, saturationPercent, rgbBrightness)
    val capabilities = device.colorCapabilities
    // Follow Z2S device driver mapping first: profiles tagged _XY use XY
    // even when ColorCapabilities also advertises Hue/Saturation.
    // For unclassified lights, prefer XY when supported (Z2S approach).
    val z2sUsesXy = device.z2sDriver?.contains("_XY", ignoreCase = true) == true
    val hasXy = capabilities != null && (capabilities and 0x0008 != 0)
    val hasHs = capabilities != null && (capabilities and 0x0001 != 0)
    if (!z2sUsesXy && !hasXy && (hasHs || capabilities == null)) {
      return setDeviceHueSaturation(eui64, hueDegrees, saturationPercent)
    }
    val hsv = floatArrayOf(hueDegrees.coerceIn(0f, 360f),
      saturationPercent.coerceIn(0f, 100f) / 100f, 1f)
    val rgb = android.graphics.Color.HSVToColor(hsv)
    fun linear(channel: Int): Double {
      val v = channel / 255.0
      return if (v <= 0.04045) v / 12.92 else Math.pow((v + 0.055) / 1.055, 2.4)
    }
    val red = linear(android.graphics.Color.red(rgb))
    val green = linear(android.graphics.Color.green(rgb))
    val blue = linear(android.graphics.Color.blue(rgb))
    val x = red * 0.4124564 + green * 0.3575761 + blue * 0.1804375
    val y = red * 0.2126729 + green * 0.7151522 + blue * 0.0721750
    val z = red * 0.0193339 + green * 0.1191920 + blue * 0.9503041
    val total = x + y + z
    if (total <= 0.0) return false
    // Match Z2S/ESP exactly: truncate to uint16 in 0..65535 first,
    // then Arduino map(uint16, 0, 65535, 0, 0xFEFF).
    val x16 = ((x / total) * 65535.0).toInt().coerceIn(0, 65535)
    val y16 = ((y / total) * 65535.0).toInt().coerceIn(0, 65535)
    val zigbeeX = (x16.toLong() * 0xFEFF / 65535).toInt()
    val zigbeeY = (y16.toLong() * 0xFEFF / 65535).toInt()
    val levelPercent = rgbBrightness.coerceIn(1, 100)
    val rawLevel = (levelPercent * 254 + 50) / 100
    pendingRgbReadback[device.eui64.uppercase()] = Triple(zigbeeX, zigbeeY, rgb)
    // Z2S turns the light on before MoveToColor and then sets level.
    // Use individual EFR32 CLI transmissions in their original order.
    val commands = JsonArray()
    if (!device.on) {
      commands.add(JsonObject().put("command", "zcl on-off on").put("postDelayMs", 30))
        .add(JsonObject().put("command",
          "plugin device-table send {${device.eui64}} ${device.endpointId}").put("postDelayMs", 150))
    }
    commands.add(JsonObject().put("command",
        "zcl color-control movetocolor $zigbeeX $zigbeeY 1 0 0").put("postDelayMs", 30))
      .add(JsonObject().put("command",
        "plugin device-table send {${device.eui64}} ${device.endpointId}").put("postDelayMs", 150))
      // Same MoveToLevel command as Z2S; do not touch working standalone
      // ON/OFF or dimmer controls.
      .add(JsonObject().put("command",
        "zcl level-control mv-to-level $rawLevel 1").put("postDelayMs", 30))
      .add(JsonObject().put("command",
        "plugin device-table send {${device.eui64}} ${device.endpointId}").put("postDelayMs", 200))
      // Read actual XY and ColorMode after the command. Do not silently
      // claim RGB success just because MQTT publish succeeded.
      .add(JsonObject().put("command", "zcl global direction 0").put("postDelayMs", 30))
      .add(JsonObject().put("command", "zcl global read 0x0300 0x0003").put("postDelayMs", 30))
      .add(JsonObject().put("command",
        "plugin device-table send {${device.eui64}} ${device.endpointId}").put("postDelayMs", 100))
      .add(JsonObject().put("command", "zcl global direction 0").put("postDelayMs", 30))
      .add(JsonObject().put("command", "zcl global read 0x0300 0x0004").put("postDelayMs", 30))
      .add(JsonObject().put("command",
        "plugin device-table send {${device.eui64}} ${device.endpointId}").put("postDelayMs", 100))
      .add(JsonObject().put("command", "zcl global direction 0").put("postDelayMs", 30))
      .add(JsonObject().put("command", "zcl global read 0x0300 0x0008").put("postDelayMs", 30))
      .add(JsonObject().put("command",
        "plugin device-table send {${device.eui64}} ${device.endpointId}").put("postDelayMs", 100))
    publish(commands)
    appendLog("-- Zigbee ${device.eui64}: żądanie RGB XY $zigbeeX/$zigbeeY, jasność $levelPercent%; oczekuję odczytu XY --")
    return true
  }

  private fun checkRgbReadback(eui64: String) {
    val key = eui64.uppercase()
    val expected = pendingRgbReadback[key] ?: return
    val current = _state.value.devices.firstOrNull { it.eui64.equals(eui64, true) } ?: return
    val measuredX = current.colorX ?: return
    val measuredY = current.colorY ?: return
    if (kotlin.math.abs(measuredX - expected.first) <= 300 &&
        kotlin.math.abs(measuredY - expected.second) <= 300) {
      pendingRgbReadback.remove(key)
      saveConfirmedAttribute(eui64, "xy_rgb", expected.third)
      updateDevice(eui64) { it.copy(selectedRgb = expected.third, rgbMode = true) }
      appendLog("-- RGB XY potwierdzony odczytem żarówki: X=$measuredX Y=$measuredY --")
    } else {
      appendLog("-- RGB XY odczyt: X=$measuredX Y=$measuredY (żądano ${expected.first}/${expected.second}) --")
    }
  }

  /**
   * Shell-only one-shot RGB CLI compatibility test. No brightness, white-mode
   * command, cloud change or pairing action. Uses the existing MQTT endpoint.
   */
  fun testRgbCliThreeArgs(eui64: String): Boolean {
    val device = commandableLight(eui64, "0x0300") ?: return false
    val commands = JsonArray()
      .add(JsonObject().put("command",
        "zcl color-control movetocolor 41778 21541 1").put("postDelayMs", 30))
      .add(JsonObject().put("command",
        "plugin device-table send {${device.eui64}} ${device.endpointId}").put("postDelayMs", 1500))
    for (attr in listOf("0x0008", "0x0003", "0x0004")) {
      commands.add(JsonObject().put("command", "zcl global direction 0").put("postDelayMs", 30))
        .add(JsonObject().put("command", "zcl global read 0x0300 $attr").put("postDelayMs", 30))
        .add(JsonObject().put("command",
          "plugin device-table send {${device.eui64}} ${device.endpointId}").put("postDelayMs", 300))
    }
    appendLog("-- TEST RGB ADB: 3-parametrowe MoveToColor, potem odczyt ColorMode/X/Y --")
    publish(commands)
    return true
  }

  private fun hsvColor(hue: Int, saturation: Int): Int =
    android.graphics.Color.HSVToColor(floatArrayOf(
      hue.coerceIn(0, 254) * 360f / 254f,
      saturation.coerceIn(0, 254) / 254f, 1f))

  /**
   * HS is verified on CK-BL702-AL-01 with hexadecimal CLI arguments.
   * Keep the original generic XY path untouched for other Zigbee lamps.
   */
  fun setDeviceHueSaturation(eui64: String, hueDegrees: Float, saturationPercent: Float,
    rgbBrightness: Int = 100, readback: Boolean = true): Boolean {
    val device = commandableLight(eui64, "0x0300") ?: return false
    val hue = ((hueDegrees.coerceIn(0f, 360f) / 360f) * 254f).toInt().coerceIn(0, 254)
    val saturation = ((saturationPercent.coerceIn(0f, 100f) / 100f) * 254f).toInt().coerceIn(0, 254)
    val isEwelink = usesEwelinkHs(device)
    if (!isEwelink) {
      // Preserve the previous generic HS behavior for other devices.
      sendZclToEndpoint(device,
        "zcl color-control movetohueandsat $hue $saturation 10 0 0")
      updateDevice(device.eui64) {
        it.copy(selectedRgb = hsvColor(hue, saturation), rgbMode = true)
      }
      return true
    }
    val hexHue = "0x" + hue.toString(16).uppercase().padStart(2, '0')
    val hexSat = "0x" + saturation.toString(16).uppercase().padStart(2, '0')
    val hsCommand = if (isEwelink)
      "zcl color-control movetohueandsat $hexHue $hexSat 0x01 0x00 0x00"
    else "zcl color-control movetohueandsat $hue $saturation 10 0 0"
    val commands = JsonArray()
    if (isEwelink && !device.on) {
      commands.add(JsonObject().put("command", "zcl on-off on").put("postDelayMs", 30))
        .add(JsonObject().put("command",
          "plugin device-table send {${device.eui64}} ${device.endpointId}").put("postDelayMs", 150))
    }
    commands.add(JsonObject().put("command", hsCommand).put("postDelayMs", 30))
      .add(JsonObject().put("command",
        "plugin device-table send {${device.eui64}} ${device.endpointId}").put("postDelayMs", 150))
    val target = rgbBrightness.coerceIn(1, 100)
    if (device.brightnessPercent != target) {
      val raw = (target * 254 + 50) / 100
      val levelCommand = if (isEwelink)
        "zcl level-control o-mv-to-level 0x${raw.toString(16).uppercase()} 0x01"
      else "zcl level-control o-mv-to-level $raw 10"
      commands.add(JsonObject().put("command", levelCommand).put("postDelayMs", 30))
        .add(JsonObject().put("command",
          "plugin device-table send {${device.eui64}} ${device.endpointId}").put("postDelayMs", 150))
    }
    // Cloud wheel updates are rate-limited by SuplaDeviceController.
    // Re-reading three attributes on every wheel tick saturates the EFR32
    // command queue and makes the lamp replay old hues seconds later.
    if (readback) {
      for (attr in listOf("0x0008", "0x0000", "0x0001")) {
        commands.add(JsonObject().put("command", "zcl global direction 0").put("postDelayMs", 30))
          .add(JsonObject().put("command", "zcl global read 0x0300 $attr").put("postDelayMs", 30))
          .add(JsonObject().put("command",
            "plugin device-table send {${device.eui64}} ${device.endpointId}").put("postDelayMs", 100))
      }
    }
    publish(commands)
    updateDevice(device.eui64) {
      it.copy(selectedRgb = hsvColor(hue, saturation), colorHue = hue,
        colorSaturation = saturation, rgbMode = true, on = true,
        brightnessPercent = target)
    }
    appendLog("-- Zigbee ${device.eui64}: HS $hexHue/$hexSat, jasność $target%; odczyt stanu do Cloud --")
    return true
  }

  /** Cloud RGB wheel: keep the verified eWeLink HS command, omit per-tick readbacks. */
  fun setDeviceColorFromCloud(eui64: String, hueDegrees: Float,
    saturationPercent: Float, rgbBrightness: Int): Boolean {
    val device = commandableLight(eui64, "0x0300") ?: return false
    return if (usesEwelinkHs(device))
      setDeviceHueSaturation(eui64, hueDegrees, saturationPercent, rgbBrightness, readback = false)
    else setDeviceColor(eui64, hueDegrees, saturationPercent, rgbBrightness)
  }

  /** Read supported Color Control modes and current mode without model-specific assumptions. */
  fun inspectDeviceColorCapabilities(eui64: String) {
    val device = commandableLight(eui64, "0x0300") ?: return
    publish(JsonArray()
      .add(JsonObject().put("command", "zcl global direction 0").put("postDelayMs", 30))
      .add(JsonObject().put("command", "zcl global read 0x0300 0x400A").put("postDelayMs", 30))
      .add(JsonObject().put("command", "plugin device-table send {${device.eui64}} ${device.endpointId}").put("postDelayMs", 100))
      .add(JsonObject().put("command", "zcl global direction 0").put("postDelayMs", 30))
      .add(JsonObject().put("command", "zcl global read 0x0300 0x0008").put("postDelayMs", 30))
      .add(JsonObject().put("command", "plugin device-table send {${device.eui64}} ${device.endpointId}").put("postDelayMs", 100)))
  }

  /** Color temperature is expressed by Zigbee in reciprocal megakelvin (mired). */
  fun setDeviceColorTemperature(eui64: String, kelvin: Int): Boolean {
    val device = commandableLight(eui64, "0x0300") ?: return false
    val safe = kelvin.coerceIn(2000, 6500)
    val mired = (1_000_000 + safe / 2) / safe
    val command = if (usesEwelinkHs(device))
      "zcl color-control movetocolortemp 0x${mired.toString(16).uppercase()} 0x0A 0x00 0x00"
    else "zcl color-control movetocolortemp $mired 10 0 0"
    sendZclToEndpoint(device, command)
    updateDevice(device.eui64) { it.copy(colorTemperatureMired = mired, rgbMode = false) }
    appendLog("-- Zigbee ${device.eui64}: temperatura barwowa $safe K ep ${device.endpointId} --")
    return true
  }

  private fun completeDeviceRemoval(key: String) {
    val device = _state.value.devices.firstOrNull { it.eui64.equals(key, true) } ?: return
    forgetIdentity(device.eui64)
    _state.update { it.copy(devices = it.devices.filterNot { d -> d.eui64.equals(key, true) }) }
    missingSnapshots.remove(key)
    updateRemoval(key, null)
    appendLog("-- usunięcie Zigbee $key potwierdzone przez tablicę bramki --")
  }

  @Synchronized
  fun deleteDevice(eui64: String, force: Boolean = false): Boolean {
    val key = eui64.uppercase()
    val current = _state.value
    val device = current.devices.firstOrNull { it.eui64.equals(key, true) } ?: return false
    val session = gatewaySession
    if (!key.matches(Regex("[0-9A-F]{16}")) || gatewayMaintenance || session == null ||
        current.mode != ZigbeeMode.COORDINATOR || !current.gatewayConnected || !current.networkUp ||
        current.pairingEndTimeMs != null || _removals.value[key]?.pending == true ||
        appContext?.let { ZigbeeOtaCatalog.pending(it, key) } != null) return false
    val token = removalSequence.incrementAndGet()
    updateRemoval(key, RemovalStatus(true, token, "Usuwanie…"))
    actionEvents.removeIf { it.eui64.equals(key, true) }
    missingSnapshots.remove(key)
    val command = if (force) "stage11 remove-force $key" else "zdo leaveeui64 {$key} 0 0"
    publish(JsonArray().add(JsonObject().put("command", command).put("postDelayMs", 100)))
    val timeout = if (force) 10_000L else if (monitorSettings(device).batteryPowered) 60_000L else 10_000L
    // Refresh asynchronously; no waiting on the MQTT socket or UI thread.
    for (delay in listOf(1_000L, 4_000L, timeout - 1_000L).distinct()) SharedVertx.instance.setTimer(delay) {
      if (gatewaySession === session && _removals.value[key]?.token == token &&
          _removals.value[key]?.pending == true) requestChipStatusRefresh()
    }
    SharedVertx.instance.setTimer(timeout) {
      _removals.update { entries ->
        val status = entries[key]
        if (status != null && status.token == token && status.pending)
          entries + (key to status.copy(pending = false, message = "Brak potwierdzenia"))
        else entries
      }
    }
    return true
  }

  private fun addOrKeepDevice(
    eui64: String, modelId: String?,
    manufacturerName: String?, clusterSummary: String,
    nodeId: String?, endpointId: Int, reportedTableState: Int? = null
  ) {
    // Infrastructure nodes are never surfaced as coordinator-owned devices.
    if (_state.value.mode == ZigbeeMode.ROUTER) return
    if (eui64.equals(gatewayId, ignoreCase = true)) return

    val current = _state.value.devices
    val existing = current.firstOrNull { it.eui64.equals(eui64, ignoreCase = true) }
    val tableState = ZigbeeTableState.observe(existing?.deviceTableState, reportedTableState)
    val reachable = when {
      ZigbeeTableState.blocksCommunication(tableState) -> false
      ZigbeeTableState.blocksCommunication(existing?.deviceTableState) -> null
      else -> existing?.reachable
    }
    val (cachedFirmwareBuild, cachedFirmwareVersion) = savedFirmware(eui64)
    val (cachedModel, cachedManufacturer) = cachedIdentity(eui64)
    val model = modelId ?: existing?.modelId ?: cachedModel
    val manufacturer = manufacturerName ?: existing?.manufacturerName ?: cachedManufacturer
    // Keep endpoint-specific clusters, even if the gateway reports a Green Power
    // or other auxiliary endpoint after the main endpoint.
    val endpointClusters = (existing?.endpointClusters ?: emptyMap()).toMutableMap()
    if (existing != null && existing.clusterSummary.isNotBlank()) {
      endpointClusters.putIfAbsent(existing.endpointId, existing.clusterSummary)
    }
    if (clusterSummary.isNotBlank()) endpointClusters[endpointId] = clusterSummary
    val catalogEntry = if (!model.isNullOrBlank() && !manufacturer.isNullOrBlank())
      appContext?.let { Z2sDeviceCatalog.find(it, model, manufacturer) } else null
    val features = if (model != null && manufacturer != null) appContext?.let {
      Z2mDeviceCatalog.features(it, model, manufacturer)
    }.orEmpty() else emptySet()
    val knownActuator = classifyDriver(catalogEntry?.driver, features) == "actuator"
    // Prefer a controllable endpoint with server-side On/Off, otherwise any
    // application endpoint. Auxiliary Zigbee endpoints (e.g. 242) must not
    // replace a previously discovered application endpoint.
    val primaryEndpoint = endpointClusters.keys
      .filter { it in 1..240 }
      .sortedWith(compareByDescending<Int> { ep ->
        DeviceCapabilityEngine.hasServerCluster(endpointClusters[ep].orEmpty(), "0x0201")
      }.thenByDescending { ep ->
        runCatching { supportsLocalOnOff(JsonArray(endpointClusters[ep]), knownActuator) }.getOrDefault(false)
      }.thenBy { it })
      .firstOrNull() ?: existing?.endpointId ?: endpointId
    val primaryClusters = endpointClusters[primaryEndpoint]
      ?: existing?.clusterSummary.orEmpty()
    val onOffClusterPresent = runCatching {
      supportsLocalOnOff(JsonArray(primaryClusters), knownActuator)
    }.getOrDefault(false)
    val kind = classifyDriver(catalogEntry?.driver, features).let {
      if (it == "unknown" && (primaryClusters.contains("0x0402", true) ||
          primaryClusters.contains("0x0405", true))) "sensor"
      else if (it == "unknown" && hasClientOnOff(runCatching {
          JsonArray(primaryClusters)
        }.getOrDefault(JsonArray()))) "remote" else it
    }
    // Do not infer a remotely controllable actuator from 0x0006 alone:
    // a button/switch can also advertise On/Off.
    val canToggle = onOffClusterPresent && kind == "actuator"
    val (cachedBattery, cachedSignal) = lastMeasurements(eui64)
    val (cachedTemperature, cachedHumidity, cachedClimateAt) = savedClimate(eui64)
    val (cachedTrvSetpoint, cachedTrvMode) = savedTrvState(eui64)
    val cachedOn = confirmedAttribute(eui64, "on")?.let { it == 1 }
    val cachedHue = confirmedAttribute(eui64, "hue")
    val cachedSat = confirmedAttribute(eui64, "sat")
    val cachedColorMode = confirmedAttribute(eui64, "color_mode")
    val cachedRgb = when (cachedColorMode) {
      0 -> if (cachedHue != null && cachedSat != null) hsvColor(cachedHue, cachedSat) else null
      1 -> confirmedAttribute(eui64, "xy_rgb")
      else -> null
    }
    val updated = ZigbeeDevice(
      eui64 = existing?.eui64 ?: eui64,
      on = if (canToggle) existing?.on ?: cachedOn ?: false else false,
      confirmedOn = if (canToggle) existing?.confirmedOn ?: cachedOn else null,
      hvacRelayReportAtMs = existing?.hvacRelayReportAtMs,
      hvacModeReportAtMs = existing?.hvacModeReportAtMs,
      hvacSetpointReportAtMs = existing?.hvacSetpointReportAtMs,
      canToggle = canToggle,
      brightnessPercent = existing?.brightnessPercent ?: confirmedAttribute(eui64, "level"),
      colorTemperatureMired = existing?.colorTemperatureMired ?: confirmedAttribute(eui64, "mired"),
      colorX = existing?.colorX,
      colorY = existing?.colorY,
      colorHue = existing?.colorHue ?: cachedHue,
      colorSaturation = existing?.colorSaturation ?: cachedSat,
      colorCapabilities = existing?.colorCapabilities,
      selectedRgb = existing?.selectedRgb ?: cachedRgb,
      rgbMode = existing?.rgbMode ?: (cachedColorMode != null && cachedColorMode != 2),
      reachable = reachable,
      deviceTableState = tableState,
      firmwareBuildId = existing?.firmwareBuildId ?: cachedFirmwareBuild,
      firmwareFileVersion = existing?.firmwareFileVersion ?: cachedFirmwareVersion,
      otaUpgradeCluster = existing?.otaUpgradeCluster ?: (cachedFirmwareVersion != null),
      otaManufacturerCode = existing?.otaManufacturerCode,
      otaImageType = existing?.otaImageType,
      otaQueryFileVersion = existing?.otaQueryFileVersion,
      otaQueryStatus = existing?.otaQueryStatus ?: "Nie przechwycono kompletnego zapytania OTA",
      otaPendingVersion = existing?.otaPendingVersion ?: appContext
        ?.let { ZigbeeOtaCatalog.pending(it, eui64)?.fileVersion },
      otaCleanupStatus = existing?.otaCleanupStatus,
      otaSuccessVersion = appContext?.getSharedPreferences("zigbee_ota_completion_v1", Context.MODE_PRIVATE)
        ?.getString("${eui64.uppercase()}_success", null),
      otaPreviousVersion = appContext?.getSharedPreferences("zigbee_ota_completion_v1", Context.MODE_PRIVATE)
        ?.getString("${eui64.uppercase()}_previous", null),
      otaRequestedOffset = existing?.otaRequestedOffset,
      otaBytesSent = existing?.otaBytesSent,
      otaLastBlockAtMs = existing?.otaLastBlockAtMs,
      otaLastOffsetAtMs = existing?.otaLastOffsetAtMs,
      otaUpgradeEndAtMs = existing?.otaUpgradeEndAtMs,
      otaRateBytesPerSecond = existing?.otaRateBytesPerSecond,
      otaImageSize = existing?.otaImageSize ?: appContext
        ?.let { ZigbeeOtaCatalog.stagedImageSize(it, eui64) },
      firmwareCheckStatus = existing?.firmwareCheckStatus ?: "Nie sprawdzono",
      lastSeenAtMs = existing?.lastSeenAtMs ?: appContext
        ?.getSharedPreferences(ZIGBEE_MONITOR_PREFS, Context.MODE_PRIVATE)
        ?.getLong("${eui64.uppercase()}_seen", 0L)?.takeIf { it > 0L },
      modelId = model,
      manufacturerName = manufacturer,
      z2sDriver = catalogEntry?.driver,
      z2mFeatures = features,
      z2sEnergyProfile = if (model != null && manufacturer != null) appContext?.let {
        Z2sDeviceCatalog.profile(it, model, manufacturer)?.energyProfile
      } else null,
      kind = kind,
      clusterSummary = primaryClusters,
      nodeId = nodeId ?: existing?.nodeId,
      endpointId = primaryEndpoint,
      endpointClusters = endpointClusters.toMap(),
      tileChannelStates = existing?.tileChannelStates.orEmpty().filterKeys { it in endpointClusters },
      diagnosticEvents = existing?.diagnosticEvents.orEmpty(),
      identityReadStatus = existing?.identityReadStatus ?: "Nie rozpoczęto",
      lastZigbeeSignal = existing?.lastZigbeeSignal,
      zigbeeSignalCount = existing?.zigbeeSignalCount ?: 0,
      batteryPercent = existing?.batteryPercent ?: cachedBattery,
      signalPercent = existing?.signalPercent ?: cachedSignal,
      temperatureCelsius = existing?.temperatureCelsius ?: cachedTemperature,
      humidityPercent = existing?.humidityPercent ?: cachedHumidity,
      lastHumidityReportAtMs = existing?.lastHumidityReportAtMs ?: appContext
        ?.getSharedPreferences("zigbee_climate_measurements_v1", Context.MODE_PRIVATE)
        ?.getLong("${eui64.uppercase()}_humidity_at", 0L)?.takeIf { it > 0L },
      contactOpen = _contactReadings.value[eui64.uppercase()]?.open
        ?: existing?.contactOpen ?: confirmedAttribute(eui64, "contact")?.let { it == 1 },
      hvacContactReportAtMs = _contactReadings.value[eui64.uppercase()]?.receivedAtMs ?: existing?.hvacContactReportAtMs,
      thermostatSetpointCenti = existing?.thermostatSetpointCenti,
      thermostatSystemMode = existing?.thermostatSystemMode,
      thermostatLastSetpointCenti = existing?.thermostatLastSetpointCenti ?: cachedTrvSetpoint,
      thermostatLastSystemMode = existing?.thermostatLastSystemMode ?: cachedTrvMode,
      thermostatScheduleActive = appContext?.let { ZigbeeTrvScheduleStore.active(it, eui64) } ?: false,
      thermostatScheduleOverride = appContext?.let { ZigbeeTrvScheduleStore.overrideSetpoint(it, eui64) != null } ?: false,
      thermostatChildLock = existing?.thermostatChildLock,
      thermostatCalibrationStatus = existing?.thermostatCalibrationStatus,
      thermostatCalibrationUntilElapsedMs = existing?.thermostatCalibrationUntilElapsedMs ?: 0L,
      thermostatPidMode = existing?.thermostatPidMode,
      thermostatNativeHysteresis = existing?.thermostatNativeHysteresis,
      thermostatAutoWindow = existing?.thermostatAutoWindow ?: ZigbeeTrvAutoWindowState.UNKNOWN,
      thermostatAbsoluteMin = existing?.takeIf { it.endpointId == primaryEndpoint }?.thermostatAbsoluteMin,
      thermostatAbsoluteMax = existing?.takeIf { it.endpointId == primaryEndpoint }?.thermostatAbsoluteMax,
      thermostatConfiguredMin = existing?.takeIf { it.endpointId == primaryEndpoint }?.thermostatConfiguredMin,
      thermostatConfiguredMax = existing?.takeIf { it.endpointId == primaryEndpoint }?.thermostatConfiguredMax,
      thermostatSensorSelect = existing?.thermostatSensorSelect,
      thermostatExternalCenti = existing?.thermostatExternalCenti,
      thermostatSwitchToManual = trvSwitchesToManual(eui64),
      thermostatHeating = existing?.thermostatHeating,
      thermostatHeatingReadAtMs = existing?.thermostatHeatingReadAtMs,
      thermostatValveOpeningPercent = existing?.takeIf { it.endpointId == primaryEndpoint }?.thermostatValveOpeningPercent,
      thermostatWriteStatus = existing?.thermostatWriteStatus,
      thermostatPending = existing?.thermostatPending.orEmpty(),
      lastClimateReportAtMs = existing?.lastClimateReportAtMs ?: cachedClimateAt,
      relaySettings = existing?.relaySettings.orEmpty(),
      plugMeasurements = existing?.plugMeasurements.orEmpty(),
      plugMetering = existing?.plugMetering.orEmpty(),
      plugMeasurementTimes = existing?.plugMeasurementTimes.orEmpty(),
      plugSettings = existing?.plugSettings.orEmpty(),
      plugThresholds = existing?.plugThresholds,
      plugThresholdStatus = existing?.plugThresholdStatus ?: "Nie odczytano progów"
    ).let(::withCapabilityPlan)
    saveIdentity(updated)
    if (existing != null) {
      _state.value = _state.value.copy(devices = current.map {
        if (it.eui64.equals(eui64, ignoreCase = true)) updated else it
      })
      return
    }
    if (current.size >= MAX_DEVICES) {
      appendLog("-- osiągnięto limit $MAX_DEVICES urządzeń, pomijam $eui64 --")
      return
    }
    _state.value = _state.value.copy(devices = current + updated)
    appendLog("-- urządzenie $eui64: " +
      (catalogEntry?.driver ?: "nierozpoznane, sterowanie ON/OFF zablokowane") + " --")
  }

  private fun updateDevice(eui64: String, transform: (ZigbeeDevice) -> ZigbeeDevice) {
    _state.value = _state.value.copy(
      devices = _state.value.devices.map {
        if (it.eui64.equals(eui64, true)) transform(it) else it
      }
    )
  }

  // Auto commissioning uses the same validated ZDO/ZCL response path as Expert.
  // Never run against existing devices, on reconnect, or on guessed power sources.
  private data class AutoReport(val ep: Int, val cluster: Int, val attr: Int, val type: Int,
    val min: Int, val max: Int, val delta: String)
  private data class AutoBindJob(val eui: String, val deadline: Long,
    var phase: String = "power", var retries: Int = 0,
    var powerEp: Int = 0, var binds: List<Pair<Int, Int>> = emptyList(),
    var reports: List<AutoReport> = emptyList(), var index: Int = 0,
    var token: Long = 0, var gateway: String = "", var node: String = "",
    var issues: Int = 0, var expectedBindings: Int = 0, var verifiedBindings: Int = 0,
    var verifiedReports: Int = 0)
  private val autoBindQueue = java.util.ArrayDeque<String>()
  @Volatile private var autoBindActive: AutoBindJob? = null

  private fun showAutoBind(eui: String, stage: String, detail: String = "",
    finished: Boolean = false, successful: Boolean = false) {
    val current = _state.value
    val progress = AutoBindProgress(eui, stage, detail, finished, successful)
    _state.value = current.copy(autoBindProgress =
      (current.autoBindProgress.filterNot { it.eui.equals(eui, true) } + progress).takeLast(MAX_DEVICES))
  }

  fun dismissAutoBindProgress(eui: String) {
    val current = _state.value
    _state.value = current.copy(autoBindProgress = current.autoBindProgress.filterNot {
      it.finished && it.eui.equals(eui, true)
    })
  }

  private fun queueAutoBind(eui: String) {
    if (!eui.matches(Regex("[0-9a-fA-F]{16}"))) return
    if (autoBindActive?.eui.equals(eui, true) || autoBindQueue.any { it.equals(eui, true) }) return
    autoBindQueue.addLast(eui)
    showAutoBind(eui, "Oczekiwanie na rozpoznanie endpointów")
    SharedVertx.instance.setTimer(15_000L) { startNextAutoBind() }
  }

  private fun startNextAutoBind() {
    if (autoBindActive != null || autoBindQueue.isEmpty()) return
    val current = _state.value
    if (!current.gatewayConnected || !current.networkUp || current.mode != ZigbeeMode.COORDINATOR) {
      autoBindQueue.forEach { showAutoBind(it, "Przerwano", "Bramka niedostępna", finished = true) }
      autoBindQueue.clear()
      return
    }
    if (expertPending != null || current.devices.any { it.otaPendingVersion != null } ||
      current.pairingEndTimeMs?.let { it > System.currentTimeMillis() } == true) {
      SharedVertx.instance.setTimer(5_000L) { startNextAutoBind() }
      return
    }
    val eui = autoBindQueue.removeFirst()
    val device = current.devices.firstOrNull { it.eui64.equals(eui, true) }
    if (device == null || device.nodeId == null || gatewayId == null) {
      showAutoBind(eui, "Przerwano", "Brak adresu urządzenia lub bramki", finished = true)
      SharedVertx.instance.setTimer(1000L) { startNextAutoBind() }
      return
    }
    val job = AutoBindJob(eui, System.currentTimeMillis() + 600_000L,
      gateway = gatewayId.orEmpty(), node = device.nodeId.orEmpty())
    autoBindActive = job
    autoBindStep(job)
  }

  private fun autoBindFinish(job: AutoBindJob, reason: String) {
    if (autoBindActive !== job) return
    val success = reason == "Zakończono konfigurację" && job.issues == 0 &&
      job.verifiedBindings > 0 && job.verifiedBindings == job.expectedBindings &&
      job.verifiedReports > 0
    val stage = when {
      success -> "Konfiguracja zakończona pomyślnie"
      reason.startsWith("Pominięto") -> "Pominięto automatyczną konfigurację"
      reason == "Zakończono konfigurację" -> "Konfiguracja częściowa"
      else -> "Konfiguracja nieukończona"
    }
    showAutoBind(job.eui, stage,
      "$reason · Bind: ${job.verifiedBindings}/${job.expectedBindings} · Raporty: ${job.verifiedReports} · Problemy: ${job.issues}",
      finished = true, successful = success)
    deviceEvent(job.eui, "Auto Bind: $reason")
    appendLog("-- Auto Bind ${job.eui}: $reason --")
    autoBindActive = null
    SharedVertx.instance.setTimer(1000L) { startNextAutoBind() }
  }

  private fun autoBindStep(job: AutoBindJob) {
    if (autoBindActive !== job) return
    val current = _state.value
    val device = current.devices.firstOrNull { it.eui64.equals(job.eui, true) }
    if (device == null || !current.gatewayConnected || !current.networkUp ||
      current.mode != ZigbeeMode.COORDINATOR || gatewayId != job.gateway || device.nodeId != job.node ||
      current.devices.any { it.otaPendingVersion != null } || System.currentTimeMillis() > job.deadline) {
      autoBindFinish(job, "Przerwano: zmiana stanu sieci lub limit czasu")
      return
    }
    if (expertPending != null) {
      SharedVertx.instance.setTimer(1000L) { autoBindStep(job) }
      return
    }
    val eui = job.eui
    val stage = when (job.phase) {
      "power" -> "Odczyt rodzaju zasilania"
      "table" -> "Odczyt tablicy Bind"
      "bind" -> "Dodawanie brakujących powiązań"
      "verifyTable" -> "Weryfikacja tablicy Bind"
      "reportRead" -> "Odczyt konfiguracji raportowania"
      "reportWrite" -> "Zapis i kontrola raportowania"
      else -> "Konfiguracja"
    }
    showAutoBind(eui, stage, when (job.phase) {
      "power" -> "Basic Cluster"
      "bind" -> "${job.index.coerceAtMost(job.binds.size)}/${job.binds.size}"
      "reportRead", "reportWrite" -> "Bind: ${job.verifiedBindings}/${job.expectedBindings} · Atrybut ${(job.index + 1).coerceAtMost(job.reports.size)}/${job.reports.size}"
      else -> "Zasilanie sieciowe potwierdzone"
    })
    when (job.phase) {
      "power" -> {
        job.powerEp = device.endpointId
        expertExecute(eui, job.powerEp, 0, 7, 0x30, 0, 0, "", "read", "", 1, automatic = true)
      }
      "table", "verifyTable" -> readBindingTable(eui, automatic = true)
      "bind" -> {
        val target = job.binds.getOrNull(job.index)
        if (target == null) {
          job.phase = "verifyTable"; job.index = 0; autoBindStep(job); return
        }
        expertExecute(eui, target.first, target.second, 0, 0, 0, 0, "", "bind", job.gateway, 1, automatic = true)
      }
      "reportRead", "reportWrite" -> {
        val target = job.reports.getOrNull(job.index)
        if (target == null) { autoBindFinish(job, "Zakończono konfigurację"); return }
        expertExecute(eui, target.ep, target.cluster, target.attr, target.type, target.min, target.max,
          target.delta, job.phase, "", 1, automatic = true)
      }
      else -> { autoBindFinish(job, "Nieznany etap"); return }
    }
    val pending = expertPending
    if (pending == null || !pending.eui.equals(eui, true)) {
      autoBindFinish(job, "Nie udało się rozpocząć operacji")
      return
    }
    job.token = pending.token
    autoBindWait(job)
  }

  private fun autoBindWait(job: AutoBindJob) {
    SharedVertx.instance.setTimer(500L) {
      if (autoBindActive !== job) return@setTimer
      val pending = expertPending
      if (pending != null) {
        if (!pending.eui.equals(job.eui, true)) {
          autoBindFinish(job, "Inna operacja Expert"); return@setTimer
        }
        if (System.currentTimeMillis() > job.deadline) {
          autoBindFinish(job, "Przekroczono limit czasu"); return@setTimer
        }
        autoBindWait(job)
        return@setTimer
      }
      autoBindCompleteStep(job)
    }
  }

  private fun autoBindCompleteStep(job: AutoBindJob) {
    val result = _expertResult.value
    val raw = _expertRaw.value?.lineSequence()?.lastOrNull().orEmpty()
    val bytes = raw.chunked(2).mapNotNull { it.toIntOrNull(16) }
    fun retryOrStop() {
      if (job.retries++ == 0) {
        SharedVertx.instance.setTimer(1500L) { autoBindStep(job) }
      } else autoBindFinish(job, result)
    }
    when (job.phase) {
      "power" -> {
        if (!result.startsWith("Odczyt zakończony pomyślnie") ||
          bytes.size != 5 || bytes.take(4) != listOf(7, 0, 0, 0x30)) {
          retryOrStop(); return
        }
        // Basic.PowerSource: 1=single phase mains, 2=three phase mains.
        // Bit 7 indicates a backup supply; do not infer mains from device kind.
        if ((bytes[4] and 0x7f) !in listOf(1, 2)) {
          autoBindFinish(job, "Pominięto: zasilanie inne niż sieciowe"); return
        }
        job.phase = "table"
      }
      "table", "verifyTable" -> {
        val snapshot = _bindingSnapshot.value
        if (snapshot == null || !snapshot.eui.equals(job.eui, true) ||
          !snapshot.status.startsWith("Tablica powiązań:")) {
          retryOrStop(); return
        }
        // An unknown entry format must not be interpreted as a missing binding.
        val existing = mutableSetOf<Pair<Int, Int>>()
        for (entry in snapshot.entries) {
          val obj = runCatching { JsonObject(entry) }.getOrNull()
          if (obj == null) { autoBindFinish(job, "Nieznany format wpisu Bind"); return }
          fun num(vararg keys: String): Int? = keys.firstNotNullOfOrNull { zdoNumber(obj.getValue(it)) }
          fun addr(vararg keys: String): String? = keys.firstNotNullOfOrNull { obj.getValue(it)?.toString() }
            ?.removePrefix("0x")?.removePrefix("0X")
          val ep = num("sourceEndpoint", "srcEndpoint", "srcEp", "sourceEp", "endpoint")
          val cluster = num("clusterId", "cluster", "clusterID")
          val mode = num("destinationAddressMode", "destAddrMode", "dstAddrMode", "addressMode", "destMode", "dstMode")
          if (ep == null || cluster == null) { autoBindFinish(job, "Nieznany format wpisu Bind"); return }
          if (mode == 1) continue
          val dest = addr("destinationEui64", "destEui64", "dstEui64", "destinationAddress", "destAddress", "dstAddress", "destination", "dest", "dst")
          val destEp = num("destinationEndpoint", "destEndpoint", "dstEndpoint", "destEp", "dstEp")
          if (dest == null || destEp == null || !dest.matches(Regex("[0-9a-fA-F]{16}"))) {
            autoBindFinish(job, "Nieznany adres docelowy Bind"); return
          }
          if (dest.equals(job.gateway, true) && destEp == 1) existing.add(ep to cluster)
        }
        if (job.phase == "table") {
          val device = _state.value.devices.firstOrNull { it.eui64.equals(job.eui, true) }
            ?: run { autoBindFinish(job, "Urządzenie usunięte"); return }
          val profile = appContext?.let { context ->
            Z2sDeviceCatalog.profile(context, device.modelId.orEmpty(), device.manufacturerName.orEmpty())
          }
          val reports = mutableListOf<AutoReport>()
          for ((ep, summary) in device.endpointClusters.toSortedMap()) {
            if (ep !in 1..240) continue
            val clusters = runCatching { JsonArray(summary) }.getOrNull() ?: continue
            val server = (0 until clusters.size()).mapNotNull { i ->
              val c = clusters.getJsonObject(i)
              if (c?.getString("clusterType").equals("In", true)) zdoNumber(c?.getValue("clusterId")) else null
            }.toSet()
            fun report(c: Int, a: Int, t: Int, min: Int, max: Int, delta: String) {
              if (c in server) reports.add(AutoReport(ep, c, a, t, min, max, delta))
            }
            report(6, 0, 0x10, 0, 300, "")
            report(8, 0, 0x20, 1, 300, "01")
            report(0x0300, 0, 0x20, 1, 300, "01")
            report(0x0300, 1, 0x20, 1, 300, "01")
            if (device.colorCapabilities?.let { (it and 0x08) != 0 } == true ||
                device.colorX != null || device.colorY != null) {
              report(0x0300, 3, 0x21, 1, 300, "40 00")
              report(0x0300, 4, 0x21, 1, 300, "40 00")
            }
            report(0x0300, 7, 0x21, 1, 300, "01 00")
            report(0x0300, 8, 0x30, 0, 300, "")
            report(0x0201, 0, 0x29, 10, 300, "0A 00")
            report(0x0201, 0x0012, 0x29, 1, 300, "0A 00")
            report(0x0201, 0x0011, 0x29, 1, 300, "0A 00")
            report(0x0201, 0x001C, 0x30, 0, 300, "")
            report(0x0402, 0, 0x29, 10, 300, "0A 00")
            report(0x0405, 0, 0x21, 10, 300, "64 00")
            report(0x0B04, 0x0505, 0x21, 10, 300, "01 00")
            report(0x0B04, 0x0508, 0x21, 10, 300, "01 00")
            report(0x0B04, 0x050B, 0x29, 10, 300, "01 00")
            report(0x0702, ZigbeeS60Metering.TOTAL, 0x25, 10, 300, "01 00 00 00 00 00")
            if (isSonoffEnergyPlug(device)) {
              report(0xFC11, 0x7004, 0x23, 10, 300, "02 00 00 00")
              report(0xFC11, 0x7005, 0x23, 10, 300, "E8 03 00 00")
              report(0xFC11, 0x7006, 0x23, 10, 300, "01 00 00 00")
              for (attribute in listOf(0x7009, 0x700A, 0x700B))
                report(0xFC11, attribute, 0x23, 60, 3600, "32 00 00 00")
            }
            // Apply upstream reporting parameters only to verified, supported
            // cluster/attribute/type triples already in our standard codec list.
            for (entry in profile?.reportsFor(ep).orEmpty().mapNotNull(Z2sProfileParser::standard)) {
              val index = reports.indexOfFirst { it.ep == ep && it.cluster == entry.cluster &&
                it.attr == entry.attribute && it.type == entry.type }
              if (index >= 0) reports[index] = reports[index].copy(min = entry.min, max = entry.max, delta = entry.delta)
            }
          }
          job.reports = reports
          job.expectedBindings = reports.map { it.ep to it.cluster }.distinct().size
          job.binds = reports.map { it.ep to it.cluster }.distinct().filterNot { it in existing }
          if (reports.isEmpty()) { autoBindFinish(job, "Brak obsługiwanych klastrów"); return }
          job.phase = "bind"; job.index = 0
        } else {
          job.reports = job.reports.filter { (it.ep to it.cluster) in existing }
          job.verifiedBindings = job.reports.map { it.ep to it.cluster }.distinct().size
          job.issues += job.expectedBindings - job.verifiedBindings
          job.phase = "reportRead"; job.index = 0
          if (job.reports.isEmpty()) { autoBindFinish(job, "Brak zweryfikowanych powiązań"); return }
        }
      }
      "bind" -> {
        // A timeout may mean the write succeeded; verify the table rather than
        // repeating a potentially successful write.
        if (!result.startsWith("Bind: potwierdzony")) {
          deviceEvent(job.eui, "Auto Bind: $result")
        }
        job.index++
      }
      "reportRead" -> {
        val target = job.reports.getOrNull(job.index) ?: return
        if (result.startsWith("Odczyt konfiguracji raportowania: OK") && bytes.size >= 9) {
          val maximum = bytes[7] or (bytes[8] shl 8)
          // Preserve existing enabled reporting, regardless of its interval.
          if (maximum != 65535) { job.verifiedReports++; job.index++; job.phase = "reportRead" }
          else job.phase = "reportWrite"
        } else if (result.contains("ZCL 0x8B")) job.phase = "reportWrite"
        else {
          job.issues++
          deviceEvent(job.eui, "Auto raportowanie ep ${target.ep}: $result")
          job.index++
        }
      }
      "reportWrite" -> {
        val target = job.reports.getOrNull(job.index) ?: return
        val verified = result.startsWith("Zapis potwierdzony; czasy zgodne z odczytem") &&
          bytes.size >= 9 && bytes[4] == target.type
        if (verified) job.verifiedReports++ else job.issues++
        deviceEvent(job.eui, "Auto raportowanie: $result")
        job.index++
        job.phase = "reportRead"
      }
    }
    job.retries = 0
    SharedVertx.instance.setTimer(750L) { autoBindStep(job) }
  }

  // Expert operations use the existing MQTT transport.
  private data class ExpertPending(val token: Long, val eui: String, val ep: Int,
    val cluster: Int, val response: Int, val attribute: Int, val requested: String? = null,
    val verifying: Boolean = false, val automatic: Boolean = false)
  @Volatile private var expertPending: ExpertPending? = null
  data class BindingSnapshot(val eui: String, val status: String, val entries: List<String> = emptyList(),
    val raw: String? = null)
  private val _bindingSnapshot = MutableStateFlow<BindingSnapshot?>(null)
  val bindingSnapshot = _bindingSnapshot.asStateFlow()
  private var bindingStartIndex = 0
  private fun zdoNumber(value: Any?): Int? = when (value) {
    is Number -> value.toInt()
    is String -> if (value.startsWith("0x", true)) value.substring(2).toIntOrNull(16) else value.toIntOrNull()
    else -> null
  }

  fun readBindingTable(eui: String, automatic: Boolean = false) {
    if (!automatic && autoBindActive != null) return
    val device = _state.value.devices.firstOrNull { it.eui64.equals(eui, true) }
    val node = device?.nodeId?.removePrefix("0x")?.removePrefix("0X")?.toIntOrNull(16)
    if (device == null || node == null || node !in 0..0xFFF7 || !_state.value.gatewayConnected ||
        !_state.value.networkUp || _state.value.mode != ZigbeeMode.COORDINATOR ||
        device.otaPendingVersion != null || endpoint == null || gatewayId == null) {
      _expertResult.value = "Bramka lub urządzenie niegotowe"
      return
    }
    if (expertPending != null) {
      _expertResult.value = "Poprzednia operacja jeszcze trwa"
      return
    }
    _expertRaw.value = null
    bindingStartIndex = 0
    _bindingSnapshot.value = BindingSnapshot(eui, "Oczekiwanie na tablicę powiązań")
    requestBindingPage(eui, node, 0)
  }

  private fun requestBindingPage(eui: String, node: Int, index: Int) {
    val token = System.nanoTime()
    expertPending = ExpertPending(token, eui, 0, 0, -4, 0)
    bindingStartIndex = index
    _expertResult.value = "Odczyt tablicy powiązań (indeks $index)"
    publishCommand("zdo mgmt-bind 0x${node.toString(16)} 0x${index.toString(16)}", 100)
    SharedVertx.instance.setTimer(30_000L) {
      if (expertPending?.token == token) {
        expertPending = null
        _expertResult.value = "Brak odpowiedzi tablicy powiązań (30 s)"
        _bindingSnapshot.value = _bindingSnapshot.value?.copy(status = _expertResult.value)
      }
    }
  }

  private fun expertReceiveZdo(root: JsonObject, type: String): Boolean {
    val expected = when {
      type.equals("bindResponse", true) -> -2
      type.equals("unbindResponse", true) -> -3
      type.equals("bindTableResponse", true) -> -4
      else -> return false
    }
    val pending = expertPending ?: return true
    if (pending.response != expected) return true
    val sender = (root.getString("eui64") ?: root.getJsonObject("deviceEndpoint")?.getString("eui64"))
      ?.removePrefix("0x")?.removePrefix("0X")
    // Do not match on endpoint: the OEM ZDO response endpoint is not a ZCL endpoint.
    if (!pending.eui.equals(sender, true)) return true
    val status = zdoNumber(root.getValue("status"))
    expertPending = null
    if (status != 0) {
      val reason = when (status) {
        0x82 -> "Nieprawidłowy endpoint"
        0x84 -> "Nieobsługiwane żądanie"
        0x8B -> "Brak wpisu powiązania"
        0x8C -> "Tablica pełna"
        else -> "Niepotwierdzona operacja"
      }
      _expertResult.value = "$reason (ZDO ${status?.let { "0x" + it.toString(16).uppercase() } ?: "brak statusu"})"
      if (expected == -4) _bindingSnapshot.value = _bindingSnapshot.value?.copy(status = _expertResult.value, raw = root.encodePrettily())
      return true
    }
    if (expected != -4) {
      val op = if (expected == -2) "Bind" else "Unbind"
      _expertResult.value = "$op: potwierdzony przez urządzenie (ZDO 0x00)"
      _bindingSnapshot.value = BindingSnapshot(pending.eui, "$op potwierdzony; ponownie odczytaj tablicę")
      return true
    }
    val table = listOf("bindTable", "bindingTable", "entries", "bindings").firstNotNullOfOrNull { key ->
      root.getValue(key) as? JsonArray
    }
    val old = _bindingSnapshot.value
    if (table == null) {
      _expertResult.value = "Odebrano odpowiedź ZDO; nieznany format tablicy"
      _bindingSnapshot.value = BindingSnapshot(pending.eui, _expertResult.value, old?.entries.orEmpty(), root.encodePrettily())
      return true
    }
    val page = (0 until table.size()).map { i ->
      val item = table.getValue(i)
      if (item is JsonObject) item.encodePrettily() else item.toString()
    }
    val total = listOf("totalEntries", "bindingTableEntries", "bindTableEntries", "total").firstNotNullOfOrNull { zdoNumber(root.getValue(it)) }
    val start = zdoNumber(root.getValue("startIndex"))
    val all = old?.entries.orEmpty() + page
    val next = bindingStartIndex + page.size
    val node = _state.value.devices.firstOrNull { it.eui64.equals(pending.eui, true) }?.nodeId
      ?.removePrefix("0x")?.removePrefix("0X")?.toIntOrNull(16)
    if (total != null && start == bindingStartIndex && next < total && page.isNotEmpty() && next in 1..255 && node != null) {
      _bindingSnapshot.value = BindingSnapshot(pending.eui, "Odczyt kolejnej strony", all, root.encodePrettily())
      requestBindingPage(pending.eui, node, next)
    } else {
      _expertResult.value = if (total != null && start == bindingStartIndex && next == total)
        "Tablica powiązań: $total wpisów" else "Odebrano ${all.size} wpisów; pełność tablicy niepotwierdzona"
      _bindingSnapshot.value = BindingSnapshot(pending.eui, _expertResult.value, all, root.encodePrettily())
    }
    return true
  }

  private val _expertResult = MutableStateFlow("Nie wykonano operacji")
  val expertResult = _expertResult.asStateFlow()
  private val _expertRaw = MutableStateFlow<String?>(null)
  val expertRaw = _expertRaw.asStateFlow()
  data class ExpertReporting(val token: Long, val eui: String, val ep: Int, val cluster: Int,
    val attribute: Int, val type: Int, val minimum: Int, val maximum: Int, val delta: String)
  private val _expertReporting = MutableStateFlow<ExpertReporting?>(null)
  val expertReporting = _expertReporting.asStateFlow()

  fun expertExecute(eui: String, ep: Int, cluster: Int, attribute: Int, type: Int,
    min: Int, max: Int, payload: String, operation: String, destination: String, destEp: Int,
    automatic: Boolean = false) {
    if (!automatic && autoBindActive != null) return
    val current = _state.value
    val device = current.devices.firstOrNull { it.eui64.equals(eui, true) }
    if (device == null || !current.gatewayConnected || !current.networkUp ||
      current.mode != ZigbeeMode.COORDINATOR || device.otaPendingVersion != null || isDeviceRemovalBlocked(device) ||
      endpoint == null || gatewayId == null) {
      _expertResult.value = "Bramka lub urządzenie niegotowe"
      return
    }
    if (expertPending != null) {
      _expertResult.value = "Poprzednia operacja jeszcze trwa"
      return
    }
    val bytes = payload.replace(" ", "")
    if (ep !in 1..240 || cluster !in 0..65535 || attribute !in 0..65535 ||
      type !in 0..255 || bytes.length > 160 || bytes.length % 2 != 0 ||
      !bytes.matches(Regex("[0-9a-fA-F]*")) || !eui.matches(Regex("[0-9a-fA-F]{16}"))) {
      _expertResult.value = "Nieprawidłowe parametry lub dane HEX"
      return
    }
    val c = "0x" + cluster.toString(16)
    val a = "0x" + attribute.toString(16)
    val t = "0x" + type.toString(16)
    val octets = bytes.chunked(2).joinToString(" ")
    val commands = JsonArray()
    fun add(command: String) { commands.add(JsonObject().put("command", command).put("postDelayMs", 100)) }
    val response = when (operation) {
      "read" -> 1
      "write" -> 4
      "reportRead" -> 9
      "reportWrite" -> 7
      "raw" -> -1
      "bind" -> -2
      "unbind" -> -3
      else -> return
    }
    if (operation == "bind" || operation == "unbind") {
      val dest = destination.ifBlank { gatewayId.orEmpty() }
      val node = device.nodeId?.removePrefix("0x")?.removePrefix("0X")?.toIntOrNull(16)
      if (node == null || node !in 0..0xFFF7 || destEp !in 1..240 ||
        !dest.matches(Regex("[0-9a-fA-F]{16}"))) {
        _expertResult.value = "Brak adresu urządzenia lub nieprawidłowy adres docelowy"
        return
      }
      // OEM EFR32 CLI resolves the source IEEE address internally.
      if (operation == "bind") add("zdo bind {$eui} $ep $destEp $c {$eui} {$dest}")
      else add("zdo unbind $ep $destEp $c {$eui} {$dest}")
    } else {
      add("zcl global direction 0")
      when (operation) {
        "read" -> add("zcl global read $c $a")
        "write" -> {
          if (bytes.isEmpty()) { _expertResult.value = "Podaj wartość HEX"; return }
          add("zcl global write $c $a $t {$octets}")
        }
        "reportRead" -> add("zcl global read-config-report $c $a 0")
        "reportWrite" -> {
          if (min !in 0..65535 || max !in 0..65535 ||
            (max != 0 && max != 65535 && min > max)) {
            _expertResult.value = "Nieprawidłowy zakres czasów"; return
          }
          add("zcl global send-me-a-report $c $a $t 0x${min.toString(16)} 0x${max.toString(16)} {${octets.ifEmpty { "00" }}}")
        }
        "raw" -> {
          if (bytes.length < 6) { _expertResult.value = "Podaj pełną ramkę ZCL HEX"; return }
          add("raw $c {$octets}")
        }
      }
      add("plugin device-table send {$eui} $ep")
    }
    val token = System.nanoTime()
    _expertRaw.value = null
    val requested = when (operation) {
      "write" -> expertValue(eui, cluster, attribute, type, bytes.chunked(2).map { it.toInt(16) })
      "reportWrite" -> "Minimum: $min s\nMaksimum: $max s"
      else -> null
    }
    if (!automatic) _expertReporting.value = null
    expertPending = ExpertPending(token, eui, ep, cluster, response, attribute, requested, automatic = automatic)
    _expertResult.value = "Wysłano żądanie; oczekiwanie na odpowiedź urządzenia"
    publish(commands)
    SharedVertx.instance.setTimer(30_000L) {
      if (expertPending?.token == token) {
        expertPending = null
        _expertResult.value = "Brak potwierdzenia urządzenia (30 s)"
      }
    }
  }

  private fun expertLabel(eui: String, cluster: Int, attribute: Int): String {
    val model = _state.value.devices.firstOrNull { it.eui64.equals(eui, true) }?.modelId
    return when {
      model.equals("ZBMINIR2", true) && cluster == 0xFC11 && attribute == 0x0012 -> "Tryb Turbo"
      attribute == 0 && cluster == 0x0006 -> "Stan ON/OFF"
      attribute == 0 && cluster == 0x0008 -> "Jasność"
      attribute == 0 && cluster == 0x0402 -> "Temperatura"
      attribute == 0 && cluster == 0x0405 -> "Wilgotność"
      cluster == 1 && attribute == 0x21 -> "Poziom baterii"
      cluster == 1 && attribute == 0x20 -> "Napięcie baterii"
      else -> "Atrybut Zigbee"
    }
  }

  private fun expertValue(eui: String, cluster: Int, attribute: Int, type: Int, bytes: List<Int>): String {
    val raw = bytes.joinToString("") { it.toString(16).padStart(2, '0').uppercase() }
    val width = when (type) {
      0x10, 0x30 -> 1
      0x31 -> 2
      in 0x18..0x1F -> type - 0x17
      in 0x20..0x27 -> type - 0x1F
      in 0x28..0x2F -> type - 0x27
      else -> 0
    }
    if (width == 0 || bytes.size != width) return "HEX: $raw (typ nieodkodowany lub niepełne dane)"
    if (type == 0x10) return when (bytes[0]) { 0 -> "Wyłączony / nie"; 1 -> "Włączony / tak"; else -> "Nieznana wartość logiczna: $raw" }
    val unsigned = bytes.foldIndexed(0UL) { i, acc, v -> acc or (v.toULong() shl (8 * i)) }
    val signed = if (type in 0x28..0x2F && width < 8 && bytes.last() >= 128)
      (unsigned or (ULong.MAX_VALUE shl (width * 8))).toLong() else unsigned.toLong()
    val label = expertLabel(eui, cluster, attribute)
    if (label == "Tryb Turbo" && type == 0x29) return when (signed) {
      20L -> "20 dBm (włączony)"
      9L -> "9 dBm (wyłączony)"
      else -> "$signed dBm"
    }
    if (cluster == 0x0402 && attribute == 0 && type == 0x29)
      return if (signed == -32768L) "Wartość niedostępna" else "${signed / 100.0} °C"
    if (cluster == 0x0405 && attribute == 0 && type == 0x21)
      return if (unsigned > 10000UL) "Wartość niedostępna" else "${unsigned.toDouble() / 100} %"
    if (cluster == 1 && attribute == 0x21 && type == 0x20)
      return if (unsigned > 200UL) "Wartość niedostępna" else "${unsigned.toDouble() / 2} %"
    if (cluster == 1 && attribute == 0x20 && type == 0x20)
      return if (unsigned == 255UL) "Wartość niedostępna" else "${unsigned.toDouble() / 10} V"
    return if (type in 0x28..0x2F) signed.toString() else unsigned.toString()
  }

  private fun expertReceive(root: JsonObject, eui: String, cluster: Int) {
    val p = expertPending ?: return
    val ep = root.getJsonObject("deviceEndpoint")?.getInteger("endpoint") ?: return
    if (!p.eui.equals(eui, true) || p.ep != ep || p.cluster != cluster ||
      root.getBoolean("clusterSpecific", false)) return
    val command = root.getString("commandId")?.removePrefix("0x")?.toIntOrNull(16) ?: return
    if (command != p.response || p.response < 0) return
    val raw = root.getString("commandData")?.removePrefix("0x") ?: return
    val b = raw.chunked(2).map { it.toIntOrNull(16) ?: return }
    fun attr(i: Int) = if (b.size > i + 1) b[i] or (b[i+1] shl 8) else -1
    val status = when (command) {
      1 -> if (attr(0) == p.attribute) b.getOrNull(2) else null
      4, 7 -> if (b.size == 1 || (command == 4 && attr(1) == p.attribute) ||
        (command == 7 && attr(2) == p.attribute)) b.firstOrNull() else null
      9 -> if (attr(2) == p.attribute && b.getOrNull(1) == 0) b.firstOrNull() else null
      else -> null
    } ?: return
    expertPending = null
    _expertRaw.value = if (p.verifying) listOfNotNull(_expertRaw.value, raw).joinToString("\n") else raw
    val label = expertLabel(p.eui, p.cluster, p.attribute)
    val details = "$label\nEndpoint: $ep · Klaster: 0x${p.cluster.toString(16).uppercase().padStart(4, '0')} · Atrybut: 0x${p.attribute.toString(16).uppercase().padStart(4, '0')}"
    if (status == 0 && command in listOf(4, 7)) {
      val next = if (command == 4) 1 else 9
      val token = System.nanoTime()
      expertPending = p.copy(token = token, response = next, verifying = true)
      _expertResult.value = "Zapis potwierdzony przez urządzenie; trwa odczyt kontrolny\n$details"
      val c = "0x" + p.cluster.toString(16)
      val a = "0x" + p.attribute.toString(16)
      val request = if (next == 1) "zcl global read $c $a" else "zcl global read-config-report $c $a 0"
      publish(JsonArray().add(JsonObject().put("command", "zcl global direction 0").put("postDelayMs", 100))
        .add(JsonObject().put("command", request).put("postDelayMs", 100))
        .add(JsonObject().put("command", "plugin device-table send {${p.eui}} ${p.ep}").put("postDelayMs", 100)))
      SharedVertx.instance.setTimer(30_000L) {
        if (expertPending?.token == token) {
          expertPending = null
          _expertResult.value = "Zapis potwierdzony; brak odpowiedzi odczytu kontrolnego (30 s)\n$details"
        }
      }
      return
    }
    _expertResult.value = when {
      status != 0 -> {
        val reason = when (status) {
          0x81 -> "Nieobsługiwane polecenie"
          0x85 -> "Nieprawidłowe pole"
          0x86 -> "Nieobsługiwany atrybut"
          0x87 -> "Nieprawidłowa wartość"
          0x8C -> "Atrybut nie obsługuje raportowania"
          0x8D -> "Nieprawidłowy typ danych"
          0x8B -> "Nie znaleziono konfiguracji"
          else -> "Urządzenie odrzuciło operację"
        }
        (if (p.verifying) "Zapis potwierdzony; odczyt kontrolny nieudany: " else "") + "$reason (ZCL 0x${status.toString(16).uppercase()})\n$details"
      }
      command == 7 -> "Zapis konfiguracji raportowania: potwierdzony przez urządzenie."
      command == 9 && b.size >= 9 -> {
        val min = attr(5)
        val max = attr(7)
        val delta = b.drop(9).joinToString("") { it.toString(16).padStart(2, '0').uppercase() }
        if (!p.automatic) _expertReporting.value =
          ExpertReporting(p.token, p.eui, p.ep, p.cluster, p.attribute, b[4], min, max, delta)
        val actual = "Minimum: $min s\nMaksimum: $max s"
        val headline = if (!p.verifying) "Odczyt konfiguracji raportowania: OK" else if (p.requested == actual) "Zapis potwierdzony; czasy zgodne z odczytem" else "Zapis potwierdzony; czasy odczytane różnią się od żądania"
        "$headline\n$details\n$actual\nTyp ZCL: 0x${b[4].toString(16).uppercase()}" +
          if (delta.isNotEmpty()) {
            val decimal = ZigbeeExpertCatalog.decodeReportDelta(delta, b[4].toString(16).uppercase().padStart(2, '0'))
            if (decimal != null) "\nMinimalna zmiana (delta): $decimal" else "\nDelta HEX: $delta"
          } else ""
      }
      command == 9 -> "Odpowiedź raportowania niepełna: HEX $raw"
      command == 4 -> "Zapis atrybutu: potwierdzony przez urządzenie."
      command == 1 && b.size >= 4 -> {
        val value = expertValue(p.eui, p.cluster, p.attribute, b[3], b.drop(4))
        val headline = if (!p.verifying) "Odczyt zakończony pomyślnie" else if (p.requested == value) "Zapis potwierdzony; wartość zgodna z odczytem" else "Zapis potwierdzony; sprawdź odczytaną wartość"
        "$headline\n$details\nWartość: $value\nTyp ZCL: 0x${b[3].toString(16).uppercase()}"
      }
      else -> "Odpowiedź ZCL: OK; HEX: $raw"
    }
  }

  private fun publishCommand(command: String, postDelayMs: Int) {
    val commands = JsonArray().add(JsonObject().put("command", command).put("postDelayMs", postDelayMs))
    publish(commands)
  }

  /**
   * Only independent direction/read/send triples can be paced in the background.
   * Keep each triple atomic because the gateway has a shared ZCL frame buffer.
   * Control, writes, expert operations and OTA keep their existing direct path.
   */
  private fun publishBackgroundReads(
    commands: JsonArray, allowOfflineFirst: Boolean = false, urgent: Boolean = false,
    onFirstSent: (() -> Unit)? = null
  ) {
    val session = gatewaySession ?: return
    if (commands.size() == 0 || commands.size() % 3 != 0) return
    val triples = mutableListOf<Pair<String, BackgroundRead>>()
    val destination = Regex("plugin device-table send \\{([0-9A-Fa-f]{16})\\} ([0-9]{1,3})")
    val read = Regex("zcl global read 0x[0-9A-Fa-f]{1,4} 0x[0-9A-Fa-f]{1,4}", RegexOption.IGNORE_CASE)
    val now = android.os.SystemClock.elapsedRealtime()
    for (i in 0 until commands.size() step 3) {
      val direction = commands.getJsonObject(i) ?: return
      val operation = commands.getJsonObject(i + 1) ?: return
      val send = commands.getJsonObject(i + 2) ?: return
      val dir = direction.getString("command") ?: return
      val op = operation.getString("command") ?: return
      val target = send.getString("command") ?: return
      val match = destination.matchEntire(target) ?: return
      val ep = match.groupValues[2].toIntOrNull() ?: return
      if (dir !in setOf("zcl global direction 0", "zcl global direction 1") ||
          !read.matches(op) || ep !in 1..240) return
      val eui = match.groupValues[1].uppercase()
      val key = "$dir|$op|$target".uppercase()
      triples.add(key to BackgroundRead(eui, JsonArray().add(direction.copy()).add(operation.copy()).add(send.copy()),
        now, i == 0 && allowOfflineFirst, urgent, if (i == 0) onFirstSent else null))
    }
    session.context.runOnContext {
      if (gatewaySession !== session) return@runOnContext
      for ((key, task) in triples) {
        val existing = session.backgroundReads[key]
        if (existing != null) {
          // A reachability probe may duplicate a queued attribute read.
          // Preserve its original age but attach the actual-send callback.
          session.backgroundReads[key] = existing.copy(
            allowOffline = existing.allowOffline || task.allowOffline,
            urgent = existing.urgent || task.urgent,
            onSent = existing.onSent ?: task.onSent)
        } else {
          if (task.urgent && session.backgroundReads.size >= BACKGROUND_READ_QUEUE_LIMIT) {
            session.backgroundReads.entries.lastOrNull { !it.value.urgent }?.key?.let {
              session.backgroundReads.remove(it)
            }
          }
          if (session.backgroundReads.size < BACKGROUND_READ_QUEUE_LIMIT)
            session.backgroundReads[key] = task
        }
      }
    }
  }

  private fun drainBackgroundRead(session: GatewaySession) {
    val state = _state.value
    val now = android.os.SystemClock.elapsedRealtime()
    if (!state.gatewayConnected || !state.networkUp || state.mode != ZigbeeMode.COORDINATOR ||
        gatewayMaintenance || state.pairingEndTimeMs != null || expertPending != null ||
        autoBindActive != null || inchingPending != null ||
        state.devices.any { it.otaPendingVersion != null }) return
    val iterator = session.backgroundReads.entries.iterator()
    while (iterator.hasNext()) {
      val task = iterator.next().value
      val device = state.devices.firstOrNull { it.eui64.equals(task.eui, true) }
      if (now - task.queuedAt >= BACKGROUND_READ_EXPIRY_MS || device == null ||
          isDeviceRemovalBlocked(device) || (!task.allowOffline && device.reachable == false)) iterator.remove()
    }
    if (now < session.backgroundPausedUntil || now < session.nextBackgroundReadAt) return
    val eligible = session.backgroundReads.entries.filter { now >= (session.backgroundTargetPause[it.value.eui] ?: 0L) }
    val next = eligible.firstOrNull { it.value.urgent } ?: eligible.firstOrNull() ?: return
    val task = next.value
    session.backgroundReads.remove(next.key)
    task.onSent?.invoke()
    session.nextBackgroundReadAt = now + if (task.urgent) 2_000L else 5_000L
    sendCommandBatch(session, task.commands)
  }

  private fun publish(commands: JsonArray) {
    val session = gatewaySession
    if (session == null) {
      Log.w(TAG, "Cannot publish, no connected endpoint yet: $commands")
      appendLog("-- BŁĄD: brak połączenia z modułem, komenda nie wysłana: $commands --")
      return
    }
    sendCommandBatch(session, commands, foreground = true)
  }

  private fun sendCommandBatch(session: GatewaySession, commands: JsonArray, foreground: Boolean = false) {
    val body = JsonObject().put("commands", commands).encode()
    val topic = "gw/${session.id}/commands"
    Log.i(TAG, "Publishing to $topic: $body")
    sendGatewayMessage(session, topic, body, foreground)
  }

  /**
   * Requests a state/settings republish via the router's own publishstate
   * mechanism (found via decompilation, handled by
   * handlePublishStateMessage()) - confirmed by live testing to reliably
   * provoke a fresh "settings" response (including ncpStackVersion) each
   * time it's called, unlike every plain CLI command tried before it.
   * Called periodically (see the 180s timer above) to keep the "Chip
   * EFR32" status genuinely fresh instead of relying on the one-time
   * value from initial connection.
   */
  fun requestChipStatusRefresh() {
    val session = gatewaySession
    if (session == null) {
      appendLog("-- BŁĄD: brak połączenia z modułem, publishstate nie wysłane --")
      return
    }
    sendGatewayMessage(session, "gw/${session.id}/publishstate", "{}")
  }

  private fun sendGatewayMessage(session: GatewaySession, topic: String, body: String, foreground: Boolean = false) {
    // UI and Cloud callers must never enter a Vert.x socket monitor directly.
    // The MQTT handler holds that monitor while invoking application callbacks.
    // Queue outbound work on the endpoint loop to avoid lock inversion.
    session.context.runOnContext {
      if (gatewaySession === session) {
        // Preserve the existing direct control channel. Background requests
        // yield to all foreground commands and their verification traffic.
        if (foreground) session.backgroundPausedUntil = maxOf(session.backgroundPausedUntil,
          android.os.SystemClock.elapsedRealtime() + 10_000L)
        if (!session.endpoint.isConnected) {
          closeGatewaySession(session, "połączenie niedostępne przy wysyłaniu")
        } else {
          runCatching {
            appendLog("> [$topic] $body")
            session.endpoint.publish(topic, Buffer.buffer(body), MqttQoS.AT_MOST_ONCE, false, false)
              .onFailure { error ->
                Log.w(TAG, "MQTT send failed: $topic", error)
                if (gatewaySession === session) closeGatewaySession(session, "błąd wysyłania MQTT")
              }
          }.onFailure { error ->
            Log.w(TAG, "MQTT send failed: $topic", error)
            if (gatewaySession === session) closeGatewaySession(session, "błąd wysyłania MQTT")
          }
        }
      }
    }
  }

  private fun appendLog(line: String) {
    val updated = (_state.value.log + line).takeLast(MAX_LOG_LINES)
    _state.value = _state.value.copy(log = updated)
  }

  /** Clear only the selected remote's diagnostic history; pairing and AT stay intact. */
  fun clearDeviceDiagnostics(eui64: String) {
    _state.value = _state.value.copy(devices = _state.value.devices.map { device ->
      if (device.eui64.equals(eui64, true)) device.copy(
        diagnosticEvents = emptyList(),
        lastZigbeeSignal = null,
        zigbeeSignalCount = 0
      ) else device
    })
  }

  fun clearLog() {
    _state.value = _state.value.copy(log = emptyList())
  }
}
