package org.supla.android.features.localpanel

import android.content.Context
import android.util.Base64
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Calendar
import org.supla.android.data.source.remote.hvac.SuplaHvacMode
import org.supla.android.data.source.remote.hvac.SuplaScheduleProgram
import org.supla.android.data.source.remote.hvac.SuplaWeeklyScheduleProgram

/** Native SUPLA TChannelConfig_WeeklySchedule (4 x 5-byte programs,
 * 672 quarter-hour slots packed into 336 bytes, Sunday first).
 * The tablet is the schedule owner; the TRV remains in hardware heat/off mode.
 */
internal class ZigbeeTrvSchedule private constructor(val bytes: ByteArray) {
  data class Target(val mode: Int, val centi: Int? = null)

  fun programIdAt(quarter: Int): Int {
    require(quarter in 0 until 672)
    return ((bytes[20 + quarter / 2].toInt() and 0xFF) shr ((quarter % 2) * 4)) and 0x0F
  }

  fun overrideUntil(calendar: Calendar = Calendar.getInstance()): Long {
    val start = currentQuarter(calendar)
    val id = programIdAt(start)
    val next = (1..672).firstOrNull { programIdAt((start + it) % 672) != id } ?: return Long.MAX_VALUE
    val boundary = calendar.clone() as Calendar
    boundary.set(Calendar.MINUTE, calendar.get(Calendar.MINUTE) / 15 * 15)
    boundary.set(Calendar.SECOND, 0)
    boundary.set(Calendar.MILLISECOND, 0)
    boundary.add(Calendar.MINUTE, next * 15)
    return boundary.timeInMillis
  }

  fun targetAt(quarter: Int): Target {
    val id = programIdAt(quarter)
    return if (id == SuplaScheduleProgram.OFF.value) Target(0) else programTarget(id)
  }

  private fun program(id: Int): SuplaWeeklyScheduleProgram {
    require(id in 1..4)
    val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    val offset = (id - 1) * 5
    val mode = SuplaHvacMode.from(bytes[offset].toInt() and 0xFF)
    return SuplaWeeklyScheduleProgram(
      SuplaScheduleProgram.entries.first { it.value == id }, mode,
      setpointTemperatureHeat = b.getShort(offset + 1).takeIf { mode == SuplaHvacMode.HEAT },
      setpointTemperatureCool = b.getShort(offset + 3).takeIf { mode == SuplaHvacMode.COOL })
  }

  fun programTarget(id: Int): Target {
    val program = program(id)
    if (program.mode == SuplaHvacMode.COOL) {
      val centi = program.setpointTemperatureCool?.toInt()?.let(ZigbeeTrvHvacProtocol::roundedSetpoint)
      return if (centi != null) Target(3, centi) else Target(0)
    }
    val centi = program.setpointTemperatureHeat?.toInt()?.takeIf(ZigbeeThermostatRange.WIRE::contains)
    return if (program.mode == SuplaHvacMode.HEAT && centi != null) Target(4, centi) else Target(0)
  }

  fun withProgram(id: Int, centi: Int?): ZigbeeTrvSchedule {
    require(id in 1..4 && (centi == null || (ZigbeeThermostatRange.WIRE.contains(centi))))
    val raw = bytes.copyOf()
    val b = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
    val offset = (id - 1) * 5
    b.put(offset, (if (centi == null) SuplaHvacMode.OFF else SuplaHvacMode.HEAT).value.toByte())
    b.putShort(offset + 1, (centi ?: Short.MIN_VALUE.toInt()).toShort())
    return parse(raw)!!
  }

  fun withRange(day: Int, start: Int, end: Int, id: Int): ZigbeeTrvSchedule {
    require(day in 0..6 && start in 0..95 && end in 1..96 && start < end && id in 0..4)
    val raw = bytes.copyOf()
    for (q in start until end) {
      val quarter = day * 96 + q
      val index = 20 + quarter / 2
      val shift = (quarter % 2) * 4
      raw[index] = ((raw[index].toInt() and (0x0F shl shift).inv()) or (id shl shift)).toByte()
    }
    return parse(raw)!!
  }

  fun nextTarget(calendar: Calendar = Calendar.getInstance()): Target? {
    val start = currentQuarter(calendar)
    val id = programIdAt(start)
    val next = (1..672).firstOrNull { programIdAt((start + it) % 672) != id } ?: return null
    return targetAt((start + next) % 672)
  }

  fun targetNow(): Target = targetAt(currentQuarter())
  fun validFor(range: ZigbeeThermostatRange?): Boolean = (1..4).all { id ->
    val p = program(id)
    p.mode != SuplaHvacMode.HEAT || p.setpointTemperatureHeat?.toInt()?.let { range?.contains(it) == true } == true
  }
  fun hasHeatingProgram(): Boolean = (0 until 672).any { targetAt(it).mode == 4 }
  fun hasCoolingProgram(): Boolean = (0 until 672).any { targetAt(it).mode == 3 }

  companion object {
    const val SIZE = 356

    fun currentQuarter(calendar: Calendar = Calendar.getInstance()): Int =
      (calendar.get(Calendar.DAY_OF_WEEK) - Calendar.SUNDAY) * 96 +
        calendar.get(Calendar.HOUR_OF_DAY) * 4 + calendar.get(Calendar.MINUTE) / 15

    fun parse(bytes: ByteArray): ZigbeeTrvSchedule? {
      if (bytes.size != SIZE) return null
      val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
      val modes = IntArray(4)
      for (i in 0 until 4) {
        val mode = SuplaHvacMode.from(b.get().toInt() and 0xFF)
        val heat = b.short.toInt()
        val cool = b.short.toInt()
        if (mode !in listOf(SuplaHvacMode.NOT_SET, SuplaHvacMode.OFF, SuplaHvacMode.HEAT, SuplaHvacMode.COOL) ||
            (mode == SuplaHvacMode.HEAT && ZigbeeThermostatRange.WIRE.round(heat) == null) ||
            (mode == SuplaHvacMode.COOL && ZigbeeTrvHvacProtocol.roundedSetpoint(cool) == null)) return null
        modes[i] = mode.value
      }
      for (i in 20 until SIZE) {
        val packed = bytes[i].toInt() and 0xFF
        for (id in listOf(packed and 0x0F, packed shr 4)) {
          if (id !in 0..4 || (id > 0 && modes[id - 1] == 0)) return null
        }
      }
      return ZigbeeTrvSchedule(bytes.copyOf())
    }

    /** Explicitly unprogrammed: four editable presets, all time slots off.
     * Creating the schedule never enables it or changes the head temperature.
     */
    fun empty(): ZigbeeTrvSchedule {
      val b = ByteBuffer.allocate(SIZE).order(ByteOrder.LITTLE_ENDIAN)
      for (temp in listOf(1600, 1800, 2000, 2200))
        b.put(SuplaHvacMode.HEAT.value.toByte()).putShort(temp.toShort()).putShort(Short.MIN_VALUE)
      return ZigbeeTrvSchedule(b.array())
    }
  }
}

internal object ZigbeeTrvScheduleStore {
  private const val PREFS = "suplat_trv_weekly_schedule_v1"
  private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
  private fun key(eui: String) = eui.uppercase()

  fun read(context: Context, eui: String): ZigbeeTrvSchedule {
    val raw = prefs(context).getString(key(eui) + "_schedule", null)
    return raw?.let { runCatching { ZigbeeTrvSchedule.parse(Base64.decode(it, Base64.NO_WRAP)) }.getOrNull() }
      ?: ZigbeeTrvSchedule.empty()
  }

  @Synchronized fun write(context: Context, eui: String, schedule: ZigbeeTrvSchedule): Boolean =
    if (read(context, eui).bytes.contentEquals(schedule.bytes)) true else
      prefs(context).edit().putString(key(eui) + "_schedule", Base64.encodeToString(schedule.bytes, Base64.NO_WRAP))
        .remove(key(eui) + "_override").remove(key(eui) + "_until").commit()

  // A local edit survives reconnect. Do not lose it to the server's initial
  // configuration snapshot; clear only after the same payload is acknowledged.
  fun dirty(context: Context, eui: String): Boolean =
    prefs(context).getBoolean(key(eui) + "_dirty", false)

  @Synchronized fun writeLocal(context: Context, eui: String, expected: ByteArray, schedule: ZigbeeTrvSchedule): Boolean {
    if (!read(context, eui).bytes.contentEquals(expected)) return false
    return prefs(context).edit().putString(key(eui) + "_schedule", Base64.encodeToString(schedule.bytes, Base64.NO_WRAP))
      .putBoolean(key(eui) + "_dirty", true).remove(key(eui) + "_override").remove(key(eui) + "_until").commit()
  }

  @Synchronized fun acknowledge(context: Context, eui: String, bytes: ByteArray) {
    if (read(context, eui).bytes.contentEquals(bytes))
      prefs(context).edit().remove(key(eui) + "_dirty").commit()
  }

  @Synchronized fun writeCloud(context: Context, eui: String, schedule: ZigbeeTrvSchedule): Boolean {
    if (dirty(context, eui)) {
      if (!read(context, eui).bytes.contentEquals(schedule.bytes)) return false
      acknowledge(context, eui, schedule.bytes)
      return true
    }
    return write(context, eui, schedule)
  }

  fun resumeMode(context: Context, eui: String): Int =
    prefs(context).getInt(key(eui) + "_resume", 4).takeIf { it == 1 || it == 4 } ?: 4

  @Synchronized fun rememberResumeMode(context: Context, eui: String, mode: Int) {
    if (mode in listOf(1, 4) && resumeMode(context, eui) != mode)
      prefs(context).edit().putInt(key(eui) + "_resume", mode).apply()
  }

  fun active(context: Context, eui: String): Boolean = prefs(context).getBoolean(key(eui) + "_active", false)

  @Synchronized fun setActive(context: Context, eui: String, active: Boolean): Boolean =
    prefs(context).edit().putBoolean(key(eui) + "_active", active)
      .remove(key(eui) + "_override").remove(key(eui) + "_until").commit()

  fun switchesToManual(context: Context, eui: String): Boolean =
    prefs(context).getBoolean(key(eui) + "_switchToManual", true)

  @Synchronized fun setSwitchesToManual(context: Context, eui: String, enabled: Boolean): Boolean =
    prefs(context).edit().putBoolean(key(eui) + "_switchToManual", enabled).commit()

  @Synchronized fun setOverride(context: Context, eui: String, centi: Int): Boolean =
    prefs(context).edit().putInt(key(eui) + "_override", centi)
      .putLong(key(eui) + "_until", read(context, eui).overrideUntil()).commit()

  fun overrideSetpoint(context: Context, eui: String): Int? {
    val p = prefs(context)
    if (!active(context, eui) || System.currentTimeMillis() >= p.getLong(key(eui) + "_until", 0L)) return null
    return p.getInt(key(eui) + "_override", -1).takeIf { ZigbeeThermostatRange.WIRE.contains(it) }
  }

  fun manualSetpoint(context: Context, eui: String): Int? =
    prefs(context).getInt(key(eui) + "_manual", -1).takeIf { ZigbeeThermostatRange.WIRE.contains(it) }

  @Synchronized fun rememberManualSetpoint(context: Context, eui: String, temp: Int) {
    if (ZigbeeThermostatRange.WIRE.contains(temp) && manualSetpoint(context, eui) != temp)
      prefs(context).edit().putInt(key(eui) + "_manual", temp).apply()
  }

  @Synchronized fun forget(context: Context, eui: String) {
    val k = key(eui)
    prefs(context).edit().remove(k + "_schedule").remove(k + "_active").remove(k + "_manual")
      .remove(k + "_switchToManual").remove(k + "_override").remove(k + "_until")
      .remove(k + "_dirty").remove(k + "_resume").commit()
  }
}
