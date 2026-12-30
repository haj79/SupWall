package org.supla.android.features.localpanel

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Local configuration for the official SUPLA HVAC parameters. No Cloud or
 * Zigbee transport dependency; all temperature quantities are hundredths °C. */
internal object SuplaHvacLocalPolicy {
  const val MIDDLE = 1
  const val AT_MOST = 2
  const val PID = 4
  const val UNSET = -32768
  // Unset is stored locally; on the wire omit the temperature index bit.
  // The editable range is a constraint, never an initial setpoint.
  const val DEFAULT_AUX_MIN = UNSET
  const val DEFAULT_AUX_MAX = UNSET
  const val DEFAULT_WINDOW_DELAY = 60

  /** Throttle only repeats of the SAME wire value. Closing a window may need
   * to write Heat to the same SystemMode attribute previously written OFF.
   * For a window transition, an unconfirmed write is retried only after a
   * newer, freshly received frame; there is no periodic probe of the head. */
  data class WriteAttempt(val attribute: Int, val value: Int, val elapsedMs: Long, val count: Int = 1) {
    fun sameTarget(attribute: Int, value: Int): Boolean =
      this.attribute == attribute && this.value == value

    fun delays(attribute: Int, value: Int, now: Long, windowWakeRetry: Boolean = false,
      lastReceivedElapsed: Long? = null): Boolean {
      if (!sameTarget(attribute, value)) return false
      val age = now - elapsedMs
      if (!windowWakeRetry) return age in 0L until 60_000L
      // The write/readback request itself has a 15 second confirmation timeout.
      // Permit one prompt recovery and pace subsequent attempts at one/minute.
      val retryDelay = if (count == 1) 15_000L else 60_000L
      return age < retryDelay || lastReceivedElapsed == null || lastReceivedElapsed <= elapsedMs ||
        now - lastReceivedElapsed !in 0L..3_000L
    }

    fun next(attribute: Int, value: Int, now: Long): WriteAttempt =
      WriteAttempt(attribute, value, now, if (sameTarget(attribute, value)) 2 else 1)
  }

  // Not an on-air attribute: identify retries of a two-attribute restore.
  const val WINDOW_RESTORE_PAIR = -1
  data class HeatingWrite(val attribute: Int, val value: Int)

  /** The normal restore after a window hold may require BOTH attributes.
   * Keep the setpoint first in the same ZCL frame instead of waiting for a
   * separate wake-up before sending SystemMode. All other policy writes
   * retain their existing priority; a user who was OFF stays OFF. */
  fun heatingWrites(decision: Decision, heldDecision: Decision, mode: Int, centi: Int?,
    actualMode: Int?, actualCenti: Int?): List<HeatingWrite> {
    val modeChanged = actualMode != mode
    val tempChanged = centi != null && actualCenti != centi
    return when {
      mode == 0 && modeChanged -> listOf(HeatingWrite(0x001C, mode))
      decision == Decision.NORMAL && heldDecision == Decision.WINDOW &&
        mode == 4 && modeChanged && tempChanged ->
        listOf(HeatingWrite(0x0012, requireNotNull(centi)), HeatingWrite(0x001C, mode))
      mode == 4 && tempChanged -> listOf(HeatingWrite(0x0012, requireNotNull(centi)))
      modeChanged -> listOf(HeatingWrite(0x001C, mode))
      decision == Decision.NORMAL && tempChanged -> listOf(HeatingWrite(0x0012, requireNotNull(centi)))
      else -> emptyList()
    }
  }

  /** Standard client-to-server ZCL Write Attributes (not an atomic write).
   * Readback of both attributes remains mandatory before releasing the hold. */
  fun windowRestoreFrame(sequence: Int, centi: Int): String {
    require(sequence in 0..255 && ZigbeeThermostatRange.WIRE.contains(centi))
    return listOf(0x00, sequence, 0x02, 0x12, 0x00, 0x29, centi and 255,
      (centi shr 8) and 255, 0x1C, 0x00, 0x30, 0x04)
      .joinToString(" ") { it.toString(16).padStart(2, '0').uppercase() }
  }

  /** A reopening during an unfinished restore continues the existing hold.
   * A new opening AFTER restoration still gets its full configured delay. */
  fun windowBlocks(start: Long, now: Long, delay: Int, reportedOpen: Boolean?, heldByWindow: Boolean): Boolean {
    if (reportedOpen == false) return false
    if (heldByWindow) return true
    return windowRemaining(start, now, delay) == 0
  }

  /** The persisted start is written on an actual IAS opening. Duplicate open
   * reports do not restart it; close clears it, including between policy ticks. */
  fun windowStarted(previous: Long, open: Boolean, receivedAt: Long): Long =
    if (!open) 0L else if (previous > 0L) previous else receivedAt.coerceAtLeast(0L)

  /** Null = no confirmed opening. A backwards wall clock must not extend
   * an already outstanding hold indefinitely. Round up for a real countdown. */
  fun windowRemaining(start: Long, now: Long, seconds: Int): Int? {
    if (start <= 0L) return null
    if (now < start) return 0
    val duration = seconds.coerceIn(0, 600) * 1000L
    return ((duration - (now - start)).coerceAtLeast(0L) + 999L).div(1000L).toInt()
  }

  enum class WindowPhase { DISABLED, CLOSED, UNKNOWN, STARTING, COUNTDOWN, PENDING, BLOCKED, PRIORITY, RESUMING }
  data class WindowProgress(val phase: WindowPhase, val seconds: Int? = null,
    val priority: Decision? = null)

  /** Presentation of actual policy state, not an independent timer that can
   * send commands. A zero countdown is not proof of a physical stop. */
  fun windowProgress(enabled: Boolean, open: Boolean?, start: Long, now: Long, delay: Int,
    requested: Decision?, confirmed: Decision, heldByWindow: Boolean): WindowProgress {
    val held = heldByWindow || confirmed == Decision.WINDOW
    if (!enabled || open == false) {
      if (held) return WindowProgress(WindowPhase.RESUMING)
      return WindowProgress(if (enabled) WindowPhase.CLOSED else WindowPhase.DISABLED)
    }
    val remaining = windowRemaining(start, now, delay)
    if (confirmed == Decision.WINDOW && requested == Decision.WINDOW)
      return WindowProgress(WindowPhase.BLOCKED)
    if (remaining == null && !held) {
      return WindowProgress(if (open == true) WindowPhase.STARTING else WindowPhase.UNKNOWN)
    }
    if (!held && remaining != null && remaining > 0)
      return WindowProgress(WindowPhase.COUNTDOWN, remaining)
    if (requested != null && requested != Decision.NORMAL && requested != Decision.WINDOW)
      return WindowProgress(WindowPhase.PRIORITY, priority = requested)
    return WindowProgress(WindowPhase.PENDING)
  }

  data class Settings(
    val protection: Boolean = false,
    val freeze: Int = 700,
    val overheat: Int = 2800,
    val auxiliaryLimits: Boolean = false,
    val auxMin: Int = DEFAULT_AUX_MIN,
    val auxMax: Int = DEFAULT_AUX_MAX,
    val auxHysteresis: Int = 50,
    val coolingAlgorithm: Int = MIDDLE,
    val coolingHysteresis: Int = 100,
    val minOn: Int = 0,
    val minOff: Int = 0,
    val outputOnError: Boolean = false,
    val heatingHysteresis: Int = 100
  ) {
    fun valid(): Boolean = freeze in 500..3000 && overheat in 500..3000 &&
      (auxMin == UNSET || auxMin in 0..6000) && (auxMax == UNSET || auxMax in 0..6000) &&
      (auxMin == UNSET || auxMax == UNSET || auxMin <= auxMax) &&
      auxHysteresis in 10..500 && coolingAlgorithm in listOf(MIDDLE, AT_MOST) &&
      coolingHysteresis in 10..500 && heatingHysteresis in 10..500 && minOn in 0..65535 && minOff in 0..65535

    fun encode(): String = listOf(if (protection) 1 else 0, freeze, overheat,
      if (auxiliaryLimits) 1 else 0, auxMin, auxMax, auxHysteresis,
      coolingAlgorithm, coolingHysteresis, minOn, minOff, if (outputOnError) 1 else 0, heatingHysteresis).joinToString(",")
  }

  fun decode(value: String?): Settings {
    val p = value?.split(",")?.map { it.toIntOrNull() ?: return Settings() } ?: return Settings()
    // Existing eleven-field preferences migrate to the original OFF behavior.
    if (p.size !in 11..13 || p[0] !in 0..1 || p[3] !in 0..1 ||
        (p.getOrNull(11) ?: 0) !in 0..1) return Settings()
    return Settings(p[0] == 1, p[1], p[2], p[3] == 1, p[4], p[5], p[6], p[7], p[8], p[9], p[10],
      p.getOrNull(11) == 1, p.getOrNull(12) ?: 100)
      .takeIf { it.valid() } ?: Settings()
  }

  data class Capabilities(
    val cooling: Boolean,
    val pidEnabled: Boolean?,
    val auxiliary: Boolean,
    val relay: Boolean,
    val nativeHysteresis: Int? = null,
    val sonoffHysteresis: Boolean = false
  ) {
    val hysteresisMin: Int get() = if (!cooling && (sonoffHysteresis || nativeHysteresis != null)) 20 else 10
    val hysteresisMax: Int get() = if (!cooling && (sonoffHysteresis || nativeHysteresis != null)) 100 else 500
    fun validHysteresis(value: Int): Boolean = value in hysteresisMin..hysteresisMax &&
      (cooling || (!sonoffHysteresis && nativeHysteresis == null) || value % 20 == 0)
    fun heatingHysteresis(settings: Settings): Int = nativeHysteresis ?:
      settings.heatingHysteresis.takeIf(::validHysteresis) ?: 100
    val algorithms: Int get() = if (cooling) MIDDLE or AT_MOST else if (pidEnabled != null) AT_MOST or PID else if (nativeHysteresis != null) AT_MOST else 0
  }

  /** SUPLA OutputValueOnError is a signed output value: 0 OFF,
   * +100 HEAT, -100 COOL. It is not a binary enum. */
  fun outputOnErrorWire(enabled: Boolean, cooling: Boolean): Int =
    if (!enabled) 0 else if (cooling) -100 else 100

  data class Update(val settings: Settings, val pid: Boolean?, val nativeHysteresis: Int?)

  /** Set only parameters the device advertises as editable, and preserve the
   * settings of the other subfunction. The server may send all 127 bytes. */
  fun fromWire(raw: ByteArray, previous: Settings, caps: Capabilities): Update? {
    if (raw.size != ZigbeeTrvHvacProtocol.CONFIG_SIZE) return null
    val b = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
    val mask = b.getInt(75)
    // Cloud intentionally clears temperature slots when the corresponding
    // switch is disabled. A visible, editable OFF must still take effect.
    val flags = b.getLong(27)
    fun explicitOff(pair: Int, value: Int) = value == 0 && (flags and (3L shl (2 * pair))) == 0L
    fun temperature(index: Int, prior: Int): Int =
      if (mask and (1 shl index) != 0) b.getShort(79 + 2 * index).toInt() else prior
    fun u16(offset: Int) = b.getShort(offset).toInt() and 0xFFFF
    val protect = raw[13].toInt()
    val aux = raw[25].toInt()
    val errorOutput = raw[22].toInt()
    val errorOn = outputOnErrorWire(true, caps.cooling)
    if (protect !in 0..1 || (caps.auxiliary && aux !in 0..1) || errorOutput !in listOf(0, errorOn)) return null
    val algorithm = u16(16)
    // 0 is an unset/old config, not a request to change native mode.
    if (algorithm != 0 && caps.algorithms != 0 && (algorithm and caps.algorithms) != algorithm) return null
    if (algorithm !in listOf(0, MIDDLE, AT_MOST, PID)) return null
    val hysteresisEditable = flags and (3L shl 36) == 0L && algorithm != PID
    val fallbackHysteresis = if (!caps.cooling && caps.nativeHysteresis == null && hysteresisEditable)
      temperature(5, caps.heatingHysteresis(previous)) else previous.heatingHysteresis
    if (!caps.cooling && caps.nativeHysteresis == null && hysteresisEditable &&
        !caps.validHysteresis(fallbackHysteresis)) return null
    // Clearing an individual enabled limit removes its index bit. When
    // switching the entire feature OFF, Cloud clears both slots; retain
    // the saved values for later re-enabling, rather than inventing bounds.
    fun auxTemperature(index: Int, pair: Int, prior: Int): Int {
      if (!caps.auxiliary || flags and (3L shl (2 * pair)) != 0L) return prior
      if (mask and (1 shl index) != 0) return temperature(index, prior)
      return if (aux == 1) UNSET else prior
    }
    val next = previous.copy(
      // Both protection thresholds belong to the same configurable
      // thermostat, even when only one subfunction is currently selected.
      protection = if ((mask and ((1 shl 0) or (1 shl 4))) != 0 || explicitOff(4, protect))
        protect == 1 else previous.protection,
      freeze = temperature(0, previous.freeze),
      overheat = temperature(4, previous.overheat),
      auxiliaryLimits = if (caps.auxiliary &&
          ((mask and ((1 shl 8) or (1 shl 9))) != 0 || flags and (3L shl 22) == 0L))
        aux == 1 else previous.auxiliaryLimits,
      auxMin = auxTemperature(8, 21, previous.auxMin),
      auxMax = auxTemperature(9, 22, previous.auxMax),
      auxHysteresis = if (caps.auxiliary) temperature(18, previous.auxHysteresis) else previous.auxHysteresis,
      coolingAlgorithm = if (caps.cooling && algorithm in listOf(MIDDLE, AT_MOST)) algorithm else previous.coolingAlgorithm,
      coolingHysteresis = if (caps.cooling && hysteresisEditable) temperature(5, previous.coolingHysteresis) else previous.coolingHysteresis,
      heatingHysteresis = fallbackHysteresis,
      minOn = if (caps.relay) u16(18) else previous.minOn,
      minOff = if (caps.relay) u16(20) else previous.minOff,
      // Old read-only configurations must not overwrite an explicit choice.
      outputOnError = if (flags and (3L shl 16) == 0L) errorOutput == errorOn else previous.outputOnError
    )
    if (!next.valid()) return null
    val pid = if (!caps.cooling && caps.pidEnabled != null && algorithm in listOf(AT_MOST, PID))
      (algorithm == PID).takeIf { it != caps.pidEnabled } else null
    val hysteresis = caps.nativeHysteresis?.let { current ->
      if (caps.cooling || !hysteresisEditable) null
      else temperature(5, current).takeIf { it != current }
    }
    if (hysteresis != null && !caps.validHysteresis(hysteresis)) return null
    return Update(next, pid, hysteresis)
  }

  /** Firmware owns native PID/valve hysteresis. Only the logical cooling
   * output has software hysteresis. Safety stops always override relay timers. */
  enum class Decision { NORMAL, WINDOW, SENSOR_ERROR, SENSOR_ERROR_ON, AUX_LIMIT, PROTECTION, AUX_DEMAND }
  fun decision(settings: Settings, cooling: Boolean, enabled: Boolean, main: Int?, aux: Int?,
    window: Boolean, auxiliary: Boolean, previous: Decision = Decision.NORMAL): Decision {
    val limits = auxiliary && settings.auxiliaryLimits && (settings.auxMin != UNSET || settings.auxMax != UNSET)
    // Missing feedback from a configured safety limiter is never a reason
    // to force the output ON. Keep manual OFF and the default fail-off.
    if ((limits && aux == null) || (main == null && (!settings.outputOnError || !enabled)))
      return Decision.SENSOR_ERROR
    val h = settings.auxHysteresis
    val retained = if (previous == Decision.AUX_LIMIT) h else 0
    if (limits && aux != null) {
      if (!cooling && settings.auxMax != UNSET && aux >= settings.auxMax - retained) return Decision.AUX_LIMIT
      if (cooling && settings.auxMin != UNSET && aux <= settings.auxMin + retained) return Decision.AUX_LIMIT
    }
    if (main == null) return if (window) Decision.WINDOW else Decision.SENSOR_ERROR_ON
    // Like HvacBase, antifreeze/overheat may run even in OFF or with an open window.
    val extra = if (previous == Decision.PROTECTION) 50 else 0
    if (settings.protection && (if (cooling) main >= settings.overheat - extra else main <= settings.freeze + extra))
      return Decision.PROTECTION
    if (window) return Decision.WINDOW
    if (enabled && limits && aux != null) {
      val band = if (previous == Decision.AUX_DEMAND) h else 0
      if (!cooling && settings.auxMin != UNSET && aux < settings.auxMin + band) return Decision.AUX_DEMAND
      if (cooling && settings.auxMax != UNSET && aux > settings.auxMax - band) return Decision.AUX_DEMAND
    }
    return Decision.NORMAL
  }

  fun coolingDemand(main: Int?, target: Int, previous: Boolean, settings: Settings): Boolean {
    if (main == null) return false
    val h = settings.coolingHysteresis
    val on = if (settings.coolingAlgorithm == AT_MOST) target else target + h / 2
    val off = if (settings.coolingAlgorithm == AT_MOST) target - h else target - h / 2
    return if (previous) main > off else main >= on
  }

  fun sensorError(decision: Decision): Boolean =
    decision == Decision.SENSOR_ERROR || decision == Decision.SENSOR_ERROR_ON

  /** Native heating keeps its last verified bounded setpoint; never request
   * full valve opening just because the Cloud output-on-error value is 100. */
  fun errorHeatTarget(range: ZigbeeThermostatRange?, confirmedSetpoint: Int?): Int? =
    confirmedSetpoint?.takeIf { range?.contains(it) == true }

  fun blocksOutput(decision: Decision): Boolean =
    decision in listOf(Decision.WINDOW, Decision.SENSOR_ERROR, Decision.AUX_LIMIT)

  /** The original requested mode/setpoint survives tablet restarts and
   * temporary safety interventions. Never restore an unknown heating mode. */
  data class Hold(val mode: Int, val centi: Int?, val decision: Decision) {
    fun encode(): String = "$mode,${centi ?: UNSET},${decision.name}"
    companion object {
      fun decode(raw: String?): Hold? {
        val p = raw?.split(",") ?: return null
        if (p.size != 3) return null
        val mode = p[0].toIntOrNull()?.takeIf { it == 0 || it == 4 } ?: return null
        val centi = p[1].toIntOrNull()?.takeIf(ZigbeeThermostatRange.WIRE::contains)
        if (mode == 4 && centi == null) return null
        val reason = Decision.entries.firstOrNull { it.name == p[2] } ?: return null
        return Hold(mode, centi, reason)
      }
    }
  }
}
