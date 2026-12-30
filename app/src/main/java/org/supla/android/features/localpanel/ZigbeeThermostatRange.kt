package org.supla.android.features.localpanel

/** Physical heat setpoint limits in hundredths of a degree Celsius.
 * Model profiles are fallbacks, not a condition for recognising a thermostat.
 * Unknown devices need actual limits before we enable temperature writes.
 */
internal data class ZigbeeThermostatRange(val min: Int, val max: Int) {
  init { require(min in 0..32766 && max in (min + 1)..32767) }
  fun contains(centi: Int) = centi in min..max
  fun round(centi: Int): Int? =
    centi.takeIf(::contains)?.let { ((it + 25) / 50 * 50).coerceIn(min, max) }
  companion object {
    val GEN2 = ZigbeeThermostatRange(500, 3000)
    // Zigbee2MQTT TRVZB climate exposes: 4–35 °C.
    val GEN1 = ZigbeeThermostatRange(400, 3500)
    val WIRE = ZigbeeThermostatRange(0, 32767)

    fun resolve(manufacturer: String?, model: String?, absoluteMin: Int?, absoluteMax: Int?,
      configuredMin: Int?, configuredMax: Int?): ZigbeeThermostatRange? {
      val sonoff = manufacturer?.trim().equals("SONOFF", true)
      if (sonoff && model?.trim().equals("TRV-ZBT", true)) return GEN2
      val fallback = GEN1.takeIf { sonoff && model?.trim().equals("TRVZB", true) }
      val minima = listOfNotNull(absoluteMin, configuredMin, fallback?.min)
      val maxima = listOfNotNull(absoluteMax, configuredMax, fallback?.max)
      val low = minima.maxOrNull() ?: return null
      val high = maxima.minOrNull() ?: return null
      return if (low in 0..32766 && high in (low + 1)..32767) ZigbeeThermostatRange(low, high) else null
    }
  }
}
