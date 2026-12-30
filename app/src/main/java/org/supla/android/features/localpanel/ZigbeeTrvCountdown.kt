package org.supla.android.features.localpanel

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.supla.android.data.source.remote.hvac.SuplaHvacMode

/** Persist the original runtime mode once. Updating a running timer must not
 * replace its restore target with the temporary temperature. Mode 1 means
 * the tablet's weekly schedule; mode 4 is manual, mode 0 is off. */
internal data class ZigbeeTrvCountdown(
  val endsAtMs: Long,
  val subfunction: SuplaHvacProtocol.Subfunction,
  val targetMode: Int,
  val targetCenti: Int?,
  val resumeMode: Int,
  val resumeCenti: Int?,
  val senderId: Int = 0
) {
  fun remainingSeconds(now: Long): Int =
    ((endsAtMs - now).coerceAtLeast(0L) + 999L).div(1000L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()

  fun active(now: Long): Boolean = endsAtMs > now

  fun target(now: Long): ZigbeeTrvSchedule.Target =
    if (active(now)) ZigbeeTrvSchedule.Target(targetMode, targetCenti)
    else ZigbeeTrvSchedule.Target(resumeMode, resumeCenti.takeIf { resumeMode == 4 })

  fun encode(): String = listOf(endsAtMs, subfunction.wireValue, targetMode, targetCenti ?: -1,
    resumeMode, resumeCenti ?: -1, senderId).joinToString("|")

  /** TTimerState_ExtendedValue; SUPLA server converts RemainingTimeS to an
   * absolute end timestamp. The target is the runtime state AFTER counting. */
  fun extendedValue(now: Long): ByteArray =
    timerExtendedValue(remainingSeconds(now), restoreValue(), senderId)

  private fun restoreValue(): ByteArray =
    SuplaHvacProtocol.value(subfunction,
      when (resumeMode) {
        1 -> SuplaHvacMode.CMD_WEEKLY_SCHEDULE
        4 -> subfunction.mode
        else -> SuplaHvacMode.OFF
      }, resumeCenti, false, true, resumeMode == 1)

  companion object {
    const val MIN_CLOCK_MS = 1735689600000L
    const val FLAG_SUPPORTED = 0x01000000
    const val EXTENDED_TYPE_SECONDS = 51
    // Full packed TTimerState_ExtendedValue: 4 + 8 + 4 + 4 + 201.
    fun timerExtendedValue(seconds: Int = 0, target: ByteArray = ByteArray(8), senderId: Int = 0): ByteArray =
      ByteBuffer.allocate(221).order(ByteOrder.LITTLE_ENDIAN)
        .putInt(seconds).put(target).putInt(senderId).putInt(0).array()

    fun decode(raw: String?): ZigbeeTrvCountdown? {
      val fields = raw?.split("|") ?: return null
      if (fields.size != 7) return null
      val end = fields[0].toLongOrNull() ?: return null
      val function = SuplaHvacProtocol.Subfunction.from(fields[1].toIntOrNull() ?: return null) ?: return null
      val target = fields[2].toIntOrNull() ?: return null
      val temp = fields[3].toIntOrNull() ?: return null
      val resume = fields[4].toIntOrNull() ?: return null
      val oldTemp = fields[5].toIntOrNull() ?: return null
      val sender = fields[6].toIntOrNull() ?: return null
      fun valid(value: Int) = value == -1 || (if (function == SuplaHvacProtocol.Subfunction.COOL) ZigbeeThermostatRange.GEN2 else ZigbeeThermostatRange.WIRE).contains(value)
      if (end < MIN_CLOCK_MS || target !in listOf(0, 4) || resume !in listOf(0, 1, 4) ||
          !valid(temp) || !valid(oldTemp) || (target == 4 && temp == -1) ||
          (resume == 4 && oldTemp == -1)) return null
      return ZigbeeTrvCountdown(end, function, target, temp.takeIf { it != -1 },
        resume, oldTemp.takeIf { it != -1 }, sender)
    }
  }
}
