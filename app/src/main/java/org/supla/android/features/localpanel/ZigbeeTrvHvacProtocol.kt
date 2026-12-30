package org.supla.android.features.localpanel

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt
import org.supla.android.data.source.remote.channel.SuplaChannelAvailabilityStatus
import org.supla.android.data.source.remote.hvac.SuplaHvacMode
import org.supla.android.data.source.remote.hvac.SuplaHvacThermometerType
import org.supla.core.shared.data.model.function.thermostat.SuplaThermostatFlag
import org.supla.core.shared.data.model.function.thermostat.ThermostatValue

/** SUPLA proto.h THVACValue and TChannelConfig_HVAC (protocol 21+).
 * Keep wire translation independent of the Zigbee controller and Compose.
 */
internal object ZigbeeTrvHvacProtocol {
  const val HVAC_TYPE = 6100
  const val HVAC_FUNCTION = 420
  const val HVAC_FUNCTION_BIT = 0x00020000
  const val TEMPERATURE_TYPE = 3034
  const val TEMPERATURE_FUNCTION = 40
  const val TEMPERATURE_FUNCTION_BIT = 0x00000100
  const val CONFIG_SIZE = 127
  const val FLAG_RUNTIME_CONFIG = 0x08000000
  const val FLAG_WEEKLY_SCHEDULE = 0x10000000
  const val FLAG_OFFLINE_AT_REGISTRATION = 0x00400000
  const val MIN_SETPOINT = 500
  const val MAX_SETPOINT = 3000
  const val STEP = 50
   const val SUBFUNCTION_OFFSET = 23
  const val SUBFUNCTION_HEAT = 1
  const val SUBFUNCTION_COOL = 2
  const val MASTER_REFERENCE_OFFSET = 35
  const val SOURCE_REFERENCE_OFFSET = 39
  const val PUMP_REFERENCE_OFFSET = 43
  const val SWITCH_TO_MANUAL_OFFSET = 24
  const val FROST_OFFSET = 79
  const val FROST_ENABLED_OFFSET = 13
  const val TEMPERATURE_INDEX_OFFSET = 75
  const val LOCK_CAPABILITY_OFFSET = 48
  const val LOCK_OFFSET = 49

  data class Command(val mode: Int?, val setpoint: Int?)

  // The standard SUPLA model is the single interpretation of HVAC values.
  // Pending writes and persisted readings may drive the local controls, but
  // pending writes must never be published as a confirmed Cloud value.
  data class ControlState(
    val value: ThermostatValue,
    val physicalMode: Int?,
    val available: Boolean,
    val range: ZigbeeThermostatRange = ZigbeeThermostatRange.GEN2
  ) {
    val programmed = SuplaThermostatFlag.WEEKLY_SCHEDULE in value.flags
    val setpoint: Int? = (if (SuplaThermostatFlag.SETPOINT_TEMP_MAX_SET in value.flags)
      value.setpointTemperatureCool else value.setpointTemperatureHeat
        .takeIf { SuplaThermostatFlag.SETPOINT_TEMP_MIN_SET in value.flags })
      ?.let { range.round((it * 100).roundToInt()) }
    val off = value.mode == SuplaHvacMode.OFF
    val powerOn = programmed || value.mode == SuplaHvacMode.HEAT || value.mode == SuplaHvacMode.COOL
    val canChangePower = available && (programmed || physicalMode != null)
    val canSetTemperature = available && (!off || programmed)
    val canDecrease = canSetTemperature && setpoint?.let { it > range.min } == true
    val canIncrease = canSetTemperature && setpoint?.let { it < range.max } == true
  }

  fun roundedSetpoint(centi: Int): Int? =
    centi.takeIf { it in MIN_SETPOINT..MAX_SETPOINT }?.let { ((it + STEP / 2) / STEP) * STEP }

  fun controlState(available: Boolean, mode: Int?, setpoint: Int?, lastMode: Int?, lastSetpoint: Int?,
    pendingMode: Int? = null, pendingSetpoint: Int? = null, scheduled: Boolean = false,
    temporaryOverride: Boolean = false, range: ZigbeeThermostatRange = ZigbeeThermostatRange.GEN2): ControlState {
    val effectiveMode = pendingMode ?: mode ?: lastMode
    val effectiveSetpoint = pendingSetpoint ?: setpoint ?: lastSetpoint
    val schedule = scheduled
    return ControlState(
      ThermostatValue.from(SuplaChannelAvailabilityStatus.from(available),
        value(effectiveMode, effectiveSetpoint, false, true, schedule, temporaryOverride, range = range)),
      effectiveMode, available, range)
  }

  fun coolingControlState(available: Boolean, enabled: Boolean, centi: Int,
    scheduled: Boolean, temporaryOverride: Boolean): ControlState = ControlState(
    ThermostatValue.from(SuplaChannelAvailabilityStatus.from(available),
      SuplaHvacProtocol.value(SuplaHvacProtocol.Subfunction.COOL,
        if (enabled) SuplaHvacMode.COOL else SuplaHvacMode.OFF, centi, false,
        true, scheduled, temporaryOverride)),
    if (enabled) 4 else 0, available)

  fun value(mode: Int?, setpoint: Int?, heating: Boolean, temperatureValid: Boolean, scheduled: Boolean = mode == 1, temporaryOverride: Boolean = false, countdown: Boolean = false, forcedOffBySensor: Boolean = false, protectionActive: Boolean = false, range: ZigbeeThermostatRange = ZigbeeThermostatRange.GEN2, outputPercent: Int? = null): ByteArray {
    return SuplaHvacProtocol.value(SuplaHvacProtocol.Subfunction.HEAT,
      when (mode) {
        0 -> SuplaHvacMode.OFF
        1, 4 -> SuplaHvacMode.HEAT
        else -> SuplaHvacMode.NOT_SET
      }, setpoint?.takeIf(range::contains), heating,
      temperatureValid, scheduled, temporaryOverride, countdown, forcedOffBySensor, protectionActive, outputPercent)
  }

  fun thermometerValue(temperature: Double?): ByteArray =
    ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
      .putDouble(temperature?.takeIf { it.isFinite() && it > -273.0 } ?: -273.0).array()

  /** Duration is seconds for HVAC. Never interpret a timer/cooling request as
   * an ordinary permanent heating command. Program mode selects the local
   * SUPLA weekly schedule, not the TRV's internal program.
   */
  fun command(bytes: ByteArray, duration: Int, resumeMode: Int?, range: ZigbeeThermostatRange = ZigbeeThermostatRange.GEN2): Command? {
    val request = SuplaHvacProtocol.request(bytes, duration) ?: return null
    if (request.cool != null) return null
    return command(request.mode, request.heat, resumeMode, range)
  }

  // Local and Cloud actions use the same SUPLA mode mapping.
  fun command(mode: SuplaHvacMode, heat: Int?, resumeMode: Int?, range: ZigbeeThermostatRange = ZigbeeThermostatRange.GEN2): Command? {
    val zigbeeMode = when (mode) {
      SuplaHvacMode.NOT_SET -> null
      SuplaHvacMode.OFF -> 0
      SuplaHvacMode.HEAT, SuplaHvacMode.CMD_SWITCH_TO_MANUAL -> 4
      SuplaHvacMode.CMD_TURN_ON -> if (resumeMode == 1) 1 else 4
      SuplaHvacMode.CMD_WEEKLY_SCHEDULE -> 1
      else -> return null
    }
    val setpoint = if (heat != null) range.round(heat) ?: return null else null
    if (zigbeeMode == null && setpoint == null) return null
    if (zigbeeMode == 1 && setpoint != null) return null
    return Command(zigbeeMode, setpoint)
  }

  /** Device-side channel references are local channel numbers, not Cloud IDs.
   * Fixed configuration: hardware regulates the valve; no software PID,
   * automatic window shutoff. SUPLA schedule and timer are tablet-owned.
   */
  data class Thermometers(val main: Int, val auxiliary: Int?, val auxiliaryType: SuplaHvacThermometerType)

  /** TChannelConfig_HVAC uses local channel numbers; 0 is a valid channel.
   * A reference to the HVAC channel itself means no auxiliary thermometer.
   * NOT_SET ignores the reference for control/display, but a valid reference
   * can be staged while Cloud edits the channel and type separately.
   */
  fun thermometers(raw: ByteArray, hvacNumber: Int, internalNumber: Int, external: Set<Int>): Thermometers? {
    if (raw.size != CONFIG_SIZE) return null
    val mainNo = raw[0].toInt() and 0xFF
    val auxNo = raw[4].toInt() and 0xFF
    val type = SuplaHvacThermometerType.entries.getOrNull(raw[12].toInt() and 0xFF) ?: return null
    val main = when (mainNo) {
      hvacNumber, internalNumber -> internalNumber
      in external -> mainNo
      else -> return null
    }
    if (auxNo == hvacNumber) return Thermometers(main, null, SuplaHvacThermometerType.NOT_SET)
    val validAux = auxNo != main && (auxNo == internalNumber || auxNo in external)
    if (!validAux && type != SuplaHvacThermometerType.NOT_SET) return null
    return Thermometers(main, auxNo.takeIf { validAux }, type)
  }

  /** Keep the Cloud-selected role when the tablet changes the sensor itself. */
  fun auxiliaryTypeForSensor(hasSensor: Boolean, current: SuplaHvacThermometerType): SuplaHvacThermometerType =
    when {
      !hasSensor -> SuplaHvacThermometerType.NOT_SET
      current == SuplaHvacThermometerType.NOT_SET -> SuplaHvacThermometerType.GENERIC_HEATER
      else -> current
    }

  /** Protocol 25 local references use IsSet + ChannelNo, not Cloud IDs.
   * Keep the wire codec independent of the valve driver. Remote references
   * require authenticated SupLAN and must not be interpreted as local ones.
   */
  data class Relations(val master: Int?, val source: Int?, val pump: Int? = null, val window: Int? = null)

  /** A local selection (including explicit removal) wins over old Cloud snapshots
   * until the server confirms the same relation. No radio status is involved. */
  data class WindowSelection(val eui: String?, val pending: Boolean) {
    fun fromCloud(received: String?): String? = if (pending) eui else received
    fun confirmed(received: String?): Boolean = pending && eui.equals(received, ignoreCase = true)
  }

  /** The wire has only an active channel reference. Locally retain the
   * selected sensor when the user pauses its reaction, without advertising
   * an active link to Cloud. Explicit selection/removal remains independent. */
  data class WindowBinding(val active: String?, val remembered: String?, val pending: Boolean) {
    val assigned: String? get() = active ?: remembered
    val enabled: Boolean get() = active != null

    fun toggled(enable: Boolean): WindowBinding = when {
      enable == enabled || assigned == null -> this
      enable -> WindowBinding(assigned, null, true)
      else -> WindowBinding(null, active, true)
    }

    fun selected(sensor: String?): WindowBinding = when {
      sensor == null -> WindowBinding(null, null, pending || active != null)
      sensor.equals(assigned, true) -> this
      !enabled && remembered != null -> copy(remembered = sensor)
      else -> WindowBinding(sensor, null, true)
    }

    fun fromCloud(received: String?): WindowBinding {
      if (pending) return this
      return if (received == null) WindowBinding(null, remembered, false)
        else WindowBinding(received, null, false)
    }

    fun acknowledge(received: String?): WindowBinding =
      if (pending && active.equals(received, true)) copy(pending = false) else this
  }

  fun relations(raw: ByteArray, own: Int, masters: Set<Int>, sources: Set<Int>, windows: Set<Int> = emptySet()): Relations? {
    if (raw.size != CONFIG_SIZE) return null
    fun reference(offset: Int, candidates: Set<Int>): Int? {
      if (raw[offset + 2] != 0.toByte() || raw[offset + 3] != 0.toByte()) return -1
      val channel = raw[offset + 1].toInt() and 0xFF
      return when (raw[offset].toInt()) {
        0 -> null
        1 -> channel.takeIf { it != own && it in candidates } ?: -1
        else -> -1
      }
    }
    val master = reference(MASTER_REFERENCE_OFFSET, masters)
    val source = reference(SOURCE_REFERENCE_OFFSET, sources)
    val pump = reference(PUMP_REFERENCE_OFFSET, sources)
    val binary = raw[8].toInt() and 0xFF
    val window = binary.takeIf { it != own }
    return if (master == -1 || source == -1 || pump == -1 ||
      (window != null && window !in windows) || (source != null && source == pump)) null
      else Relations(master, source, pump, window)
  }

  fun validMasterLink(own: String, master: String?, links: Map<String, String>): Boolean =
    master == null || (master != own && master !in links && own !in links.values)

  data class MasterTarget(val mode: Int, val centi: Int?)

  fun masterTarget(mode: Int?, centi: Int?, modeFresh: Boolean, setpointFresh: Boolean, range: ZigbeeThermostatRange = ZigbeeThermostatRange.GEN2): MasterTarget? {
    if (!modeFresh) return null
    if (mode == 0) return MasterTarget(0, null)
    if (mode !in listOf(1, 4) || !setpointFresh) return null
    return centi?.let(range::round)?.let { MasterTarget(4, it) }
  }

  enum class SourceAction { NONE, ON, OFF, RELEASE }

  /** A shared source is switched only by an explicit, confirmed demand.
   * RELEASE requires a real OFF report newer than our last ON request.
   * A relay already enabled by the user is never acquired just by observing ON.
   */
  fun sourceAction(demand: Boolean, ownedSince: Long?, confirmedOn: Boolean?,
    reportAt: Long?, now: Long, retryAllowed: Boolean): SourceAction {
    val fresh = reportAt?.let { now - it in 0L..600_000L } == true
    if (!demand && ownedSince != null) {
      if (fresh && confirmedOn == false && reportAt != null && reportAt > ownedSince)
        return SourceAction.RELEASE
      return if (retryAllowed) SourceAction.OFF else SourceAction.NONE
    }
    return if (demand && fresh && confirmedOn == false && retryAllowed)
      SourceAction.ON else SourceAction.NONE
  }

  /** The current TRV driver supports HEAT only; future cooling drivers use
   * the same wire subfunction constants, without mapping COOL to valve heat.
   */
  fun config(hvacNumber: Int, thermometerNumber: Int, switchesToManual: Boolean = true, childLock: Boolean? = null,
    frostCenti: Int? = null, mainSelectable: Boolean = false, auxiliaryNumber: Int? = null,
    auxiliarySelectable: Boolean = false,
    auxiliaryType: SuplaHvacThermometerType = if (auxiliaryNumber == null)
      SuplaHvacThermometerType.NOT_SET else SuplaHvacThermometerType.GENERIC_HEATER,
    masterNumber: Int? = null, masterSelectable: Boolean = false,
    sourceNumber: Int? = null, sourceSelectable: Boolean = false,
    subfunction: SuplaHvacProtocol.Subfunction = SuplaHvacProtocol.Subfunction.HEAT,
    subfunctionSelectable: Boolean = false,
    pumpNumber: Int? = null, pumpSelectable: Boolean = false,
    windowNumber: Int? = null, windowSelectable: Boolean = false,
    policy: SuplaHvacLocalPolicy.Settings? = null,
    capabilities: SuplaHvacLocalPolicy.Capabilities? = null, range: ZigbeeThermostatRange? = ZigbeeThermostatRange.GEN2): ByteArray {
    val b = ByteBuffer.allocate(CONFIG_SIZE).order(ByteOrder.LITTLE_ENDIAN)
    val frost = frostCenti?.takeIf { it in 500..1500 }
    b.putInt(thermometerNumber).putInt(auxiliaryNumber ?: hvacNumber).putInt(windowNumber ?: hvacNumber)
    // Preserve the actual SUPLA type. The TRV uses only the main sensor for
    // regulation; the auxiliary is a reading/label, not an auxiliary limit.
    b.put((if (auxiliaryNumber == null) SuplaHvacThermometerType.NOT_SET else auxiliaryType).ordinal.toByte())
    // Native frost protection is always available when the attribute is confirmed.
    b.put(if (frost != null) 1.toByte() else 0.toByte())
    b.putShort(0).putShort(0) // no bridge-managed algorithm
    b.putShort(0).putShort(0)
    b.put(0).put(subfunction.wireValue.toByte()).put(if (switchesToManual) 1.toByte() else 0.toByte()).put(0).put(0)
    // Each of the 27 defined parameter pairs is readonly/hidden except the
    // main thermometer reference (readonly but visible).
    var flags = ((1L shl 54) - 1L) and 2L.inv() and (3L shl 20).inv()
    if (mainSelectable) flags = flags and 3L.inv()
    // The auxiliary type is a SUPLA Cloud display setting, not a radio
    // capability. Always advertise it editable, even before a sensor is
    // assigned. Cloud shows its selector once the auxiliary channel is set.
    flags = flags and (3L shl 6).inv()
    if (auxiliarySelectable || auxiliaryNumber != null) flags = flags and (3L shl 2).inv()
    if (frost != null) flags = flags and (1L shl 9).inv() and (3L shl 26).inv()
    // The logical SUPLA thermostat may select either subfunction; a driver
    // can still choose to expose only its actual hardware subfunction.
    flags = flags and (if (subfunctionSelectable) (3L shl 18).inv() else (1L shl 19).inv())
    if (masterSelectable || masterNumber != null) flags = flags and (3L shl 46).inv()
    if (sourceSelectable || sourceNumber != null) flags = flags and (3L shl 48).inv()
    if (windowSelectable || windowNumber != null) flags = flags and (3L shl 4).inv()
    if (pumpSelectable || pumpNumber != null) flags = flags and (3L shl 50).inv()
    if (policy != null && capabilities != null) {
      fun visible(pair: Int, editable: Boolean = true) {
        flags = flags and ((if (editable) 3L else 2L) shl (2 * pair)).inv()
      }
      visible(4) // protection switch
      visible(13); visible(17) // prepare both subfunctions in the official form
      visible(2) // offer the binary-input selector even with no assigned sensor
      if (capabilities.algorithms != 0) visible(5)
      visible(18) // standard HVAC hysteresis, independently of native capability
      // Times affect a source/pump relay, not the native valve motor.
      // Permit advance configuration when a local relay is available.
      visible(6, capabilities.relay); visible(7, capabilities.relay)
      visible(8) // configurable fail-off / explicitly selected fail-on
      if (capabilities.auxiliary) {
        visible(11); visible(21); visible(22); visible(26)
      }
      b.put(13, if (policy.protection) 1.toByte() else 0.toByte())
      b.putShort(14, capabilities.algorithms.toShort())
      b.putShort(16, (if (capabilities.cooling) policy.coolingAlgorithm
        else if (capabilities.pidEnabled == true) SuplaHvacLocalPolicy.PID
        else if (capabilities.algorithms != 0) SuplaHvacLocalPolicy.AT_MOST else 0).toShort())
      b.putShort(18, (if (capabilities.relay) policy.minOn else 0).toShort())
      b.putShort(20, (if (capabilities.relay) policy.minOff else 0).toShort())
      b.put(22, SuplaHvacLocalPolicy.outputOnErrorWire(policy.outputOnError, capabilities.cooling).toByte())
      b.put(25, if (capabilities.auxiliary && policy.auxiliaryLimits) 1.toByte() else 0.toByte())
    }
    b.putLong(flags)
    fun putReference(offset: Int, channel: Int?) {
      b.put(offset, if (channel == null) 0.toByte() else 1.toByte())
      b.put(offset + 1, (channel ?: hvacNumber).toByte())
    }
    putReference(MASTER_REFERENCE_OFFSET, masterNumber)
    putReference(SOURCE_REFERENCE_OFFSET, sourceNumber)
    putReference(PUMP_REFERENCE_OFFSET, pumpNumber)
    // Advertise full hardware lock only once the attribute was actually read.
    b.put(LOCK_CAPABILITY_OFFSET, if (childLock != null) 1.toByte() else 0.toByte())
    b.put(LOCK_OFFSET, if (childLock == true) 1.toByte() else 0.toByte())
    b.position(75) // packed fixed parameters (27) + Reserved block (48)
    b.putInt((if (range != null) (1 shl 10) or (1 shl 11) else 0) or (if (frost != null) 1 else 0))
    if (frost != null) b.putShort(FROST_OFFSET, frost.toShort())
    b.position(79 + 10 * 2)
    b.putShort((range?.min ?: 0).toShort()).putShort((range?.max ?: 0).toShort())
    if (policy != null && capabilities != null) {
      var index = b.getInt(TEMPERATURE_INDEX_OFFSET)
      fun putTemperature(slot: Int, centi: Int) {
        index = index or (1 shl slot)
        b.putShort(FROST_OFFSET + slot * 2, centi.toShort())
      }
      putTemperature(0, policy.freeze)
      putTemperature(4, policy.overheat)
      putTemperature(5, if (capabilities.cooling) policy.coolingHysteresis
        else capabilities.heatingHysteresis(policy))
      putTemperature(14, capabilities.hysteresisMin)
      putTemperature(15, capabilities.hysteresisMax)
      if (capabilities.auxiliary) {
        // An unset optional limit is encoded by an absent index bit,
        // not a numeric sentinel or a made-up minimum/maximum.
        if (policy.auxMin != SuplaHvacLocalPolicy.UNSET) putTemperature(8, policy.auxMin)
        if (policy.auxMax != SuplaHvacLocalPolicy.UNSET) putTemperature(9, policy.auxMax)
        putTemperature(12, 0)
        putTemperature(13, 6000)
        putTemperature(18, policy.auxHysteresis)
      }
      b.putInt(TEMPERATURE_INDEX_OFFSET, index)
    }
    return b.array()
  }

  /** Log the actual config fields, not just the successful SRPC result. */
  fun configSummary(raw: ByteArray): String {
    if (raw.size != CONFIG_SIZE) return "size=${raw.size}"
    val b = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
    val mask = b.getInt(TEMPERATURE_INDEX_OFFSET)
    fun temperature(slot: Int): String =
      if (mask and (1 shl slot) != 0) b.getShort(FROST_OFFSET + slot * 2).toString() else "brak"
    return "flags=0x${b.getLong(27).toString(16)} mask=0x${mask.toString(16)} " +
      "auxEnabled=${raw[25]} auxMin=${temperature(8)} auxMax=${temperature(9)} " +
      "auxRange=${temperature(12)}..${temperature(13)} " +
      "outputOnError=${raw[22]} protection=${raw[13]} freeze=${temperature(0)} overheat=${temperature(4)} " +
      "algorithms=${b.getShort(14)} algorithm=${b.getShort(16)} hysteresis=${temperature(5)}"
  }

  /** ACK confirms a request, not the contents of the resulting config.
   * Check device-owned metadata and missing/invalid supported temperatures,
   * but do not treat a valid user edit of a threshold as a stale echo. */
  fun configReadbackMismatch(sent: ByteArray, received: ByteArray): String? {
    if (sent.size != CONFIG_SIZE || received.size != CONFIG_SIZE) return null
    val expected = ByteBuffer.wrap(sent).order(ByteOrder.LITTLE_ENDIAN)
    val actual = ByteBuffer.wrap(received).order(ByteOrder.LITTLE_ENDIAN)
    val expectedMask = expected.getInt(TEMPERATURE_INDEX_OFFSET)
    val actualMask = actual.getInt(TEMPERATURE_INDEX_OFFSET)
    val optionalAux = (1 shl 8) or (1 shl 9)
    val missing = expectedMask and actualMask.inv() and optionalAux.inv()
    if (missing != 0) return "brak temperatur mask=0x${missing.toString(16)}"
    val definedFlags = (1L shl 54) - 1L
    if ((expected.getLong(27) xor actual.getLong(27)) and definedFlags != 0L)
      return "inne flagi konfiguracji"
    if (expected.getShort(14) != actual.getShort(14)) return "inna maska algorytmów"
    // Read-only constraints are provided by the device.
    for (slot in 10..17) {
      if (expectedMask and (1 shl slot) != 0 &&
          expected.getShort(FROST_OFFSET + slot * 2) != actual.getShort(FROST_OFFSET + slot * 2))
        return "inny zakres temperatur slot=$slot"
    }
    return null
  }

  fun configPacket(hvacNumber: Int, thermometerNumber: Int): ByteArray {
    return configPacket(hvacNumber, 0, config(hvacNumber, thermometerNumber))
  }

  fun configPacket(hvacNumber: Int, type: Int, config: ByteArray): ByteArray =
    ByteBuffer.allocate(8 + config.size).order(ByteOrder.LITTLE_ENDIAN)
      .put(hvacNumber.toByte()).putInt(HVAC_FUNCTION).put(type.toByte())
      .putShort(config.size.toShort()).put(config).array()

}
