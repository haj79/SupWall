package org.supla.android.features.localpanel

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.supla.android.data.source.remote.hvac.SuplaHvacMode
import org.supla.core.shared.data.model.function.thermostat.SuplaThermostatFlag

/** Device-independent SUPLA single-subfunction HVAC wire model.
 * Never confuse a SUPLA mode with a Zigbee SystemMode attribute.
 */
internal object SuplaHvacProtocol {
  enum class Subfunction(val wireValue: Int, val mode: SuplaHvacMode) {
    HEAT(1, SuplaHvacMode.HEAT), COOL(2, SuplaHvacMode.COOL);

    companion object {
      fun from(value: Int): Subfunction? = entries.firstOrNull { it.wireValue == value }
    }
  }

  data class Request(val mode: SuplaHvacMode, val heat: Int?, val cool: Int?)

  fun request(bytes: ByteArray, duration: Int): Request? {
    if (duration != 0) return null
    return decodeRequest(bytes)
  }

  /** Positive DurationSec is a distinct command, never a permanent write. */
  fun timerRequest(bytes: ByteArray, duration: Int): Request? =
    if (duration > 0) decodeRequest(bytes, allowCountdown = true) else null

  private fun decodeRequest(bytes: ByteArray, allowCountdown: Boolean = false): Request? {
    if (bytes.size != 8) return null
    val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    b.get()
    val mode = SuplaHvacMode.from(b.get().toInt() and 0xFF)
    val heat = b.short.toInt()
    val cool = b.short.toInt()
    val flags = b.short.toInt() and 0xFFFF
    if (mode == SuplaHvacMode.UNKNOWN ||
        (!allowCountdown && flags and SuplaThermostatFlag.COUNTDOWN_TIMER.value != 0)) return null
    return Request(mode, heat.takeIf { flags and SuplaThermostatFlag.SETPOINT_TEMP_MIN_SET.value != 0 },
      cool.takeIf { flags and SuplaThermostatFlag.SETPOINT_TEMP_MAX_SET.value != 0 })
  }

  fun value(subfunction: Subfunction, mode: SuplaHvacMode, setpoint: Int?,
    running: Boolean, temperatureValid: Boolean, scheduled: Boolean,
    temporaryOverride: Boolean = false, countdown: Boolean = false,
    forcedOffBySensor: Boolean = false, protectionActive: Boolean = false,
    outputPercent: Int? = null): ByteArray {
    val active = running && (mode == subfunction.mode || protectionActive)
    val heat = setpoint?.takeIf { subfunction == Subfunction.HEAT }
    val cool = setpoint?.takeIf { subfunction == Subfunction.COOL }
    var flags = 0
    fun add(flag: SuplaThermostatFlag, enabled: Boolean) { if (enabled) flags = flags or flag.value }
    add(SuplaThermostatFlag.SETPOINT_TEMP_MIN_SET, heat != null)
    add(SuplaThermostatFlag.SETPOINT_TEMP_MAX_SET, cool != null)
    add(SuplaThermostatFlag.HEAT_OR_COOL, subfunction == Subfunction.COOL)
    add(SuplaThermostatFlag.HEATING, active && subfunction == Subfunction.HEAT)
    add(SuplaThermostatFlag.COOLING, active && subfunction == Subfunction.COOL)
    add(SuplaThermostatFlag.WEEKLY_SCHEDULE, scheduled && !countdown)
    add(SuplaThermostatFlag.WEEKLY_SCHEDULE_TEMPORAL_OVERRIDE, scheduled && temporaryOverride && !countdown)
    add(SuplaThermostatFlag.COUNTDOWN_TIMER, countdown)
    add(SuplaThermostatFlag.THERMOMETER_ERROR, !temperatureValid)
    if (forcedOffBySensor) flags = flags or (1 shl 9)
    if (protectionActive) flags = flags or (1 shl 14)
    // THVACValue.IsOn: device -> server 0/1 for binary output, 2..102 for 0..100%.
    // Keep off and the heating/cooling flags independent of the measured valve position.
    val isOn = if (!active) 0 else outputPercent?.takeIf { it in 0..100 }?.let { it + 2 } ?: 1
    return ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
      .put(isOn.toByte()).put(mode.value.toByte())
      .putShort((heat ?: Short.MIN_VALUE.toInt()).toShort())
      .putShort((cool ?: Short.MIN_VALUE.toInt()).toShort())
      .putShort(flags.toShort()).array()
  }

  /** Demand hysteresis independent of the physical valve.
   * COOL requires a real external output; never send native COOL to a TRV.
   */
  fun coolingDemand(temperature: Double?, target: Int?, previouslyDemanded: Boolean): Boolean {
    if (temperature == null || !temperature.isFinite() || target == null) return false
    val centi = temperature * 100.0
    return if (previouslyDemanded) centi > target - 50 else centi >= target + 50
  }

  fun subfunction(requested: Int, current: Subfunction): Subfunction? =
    if (requested == 0) current else Subfunction.from(requested)
}
