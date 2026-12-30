package org.supla.android.features.localpanel

/** S60 metering uses private milli-units for W/V/A and standard Smart Energy
 * Metering for the cumulative consumption. See the S60ZBTPF/S60ZBTPG
 * definitions in zigbee-herdsman-converters/src/devices/sonoff.ts.
 */
internal object ZigbeeS60Metering {
  const val CURRENT = 0x7004
  const val VOLTAGE = 0x7005
  const val POWER = 0x7006
  const val TOTAL = 0x0000
  const val MULTIPLIER = 0x0301
  const val DIVISOR = 0x0302
  val instantaneousAttributes = listOf(CURRENT, VOLTAGE, POWER)
  val meteringAttributes = listOf(TOTAL, MULTIPLIER, DIVISOR)

  fun supports(manufacturer: String?, model: String?): Boolean =
    manufacturer.equals("SONOFF", true) &&
      (model.equals("S60ZBTPF", true) || model.equals("S60ZBTPG", true))

  /** Gateway attributeBuffer is little endian; reject reserved all-ones values. */
  fun decodeUnsigned(raw: String?, width: Int): Long? {
    if (raw == null || width !in 1..6) return null
    val max = (1L shl (width * 8)) - 1
    val value = if (raw.startsWith("0x", true)) {
      val hex = raw.substring(2)
      if (hex.length != width * 2 || !hex.matches(Regex("[0-9A-Fa-f]+"))) return null
      hex.chunked(2).reversed().joinToString("").toLongOrNull(16)
    } else raw.toLongOrNull()
    return value?.takeIf { it in 0L until max }
  }

  fun energyKwh(total: Long?, multiplier: Long?, divisor: Long?): Double? {
    if (total == null || total < 0 || multiplier == null || multiplier <= 0 ||
        divisor == null || divisor <= 0) return null
    return total.toDouble() * multiplier / divisor
  }
}
