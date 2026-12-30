package org.supla.android.features.localpanel

/**
 * Configurable overload trip thresholds, not continuous load ratings.
 * https://www.zigbee2mqtt.io/devices/S60ZBTPF.html#overload-protection-composite
 * https://www.zigbee2mqtt.io/devices/S60ZBTPG.html#overload-protection-composite
 * Rated currents: SONOFF iPlug Zigbee S60 series specification.
 */
internal data class ZigbeeS60ThresholdLimits(
  val maxPowerW: Int,
  val maxCurrentA: Int,
  val ratedCurrentA: Int
) {
  /** All wire-format values are in milli-units; null disables the upper voltage threshold. */
  fun accepts(current: Long, power: Long, voltage: Long?): Boolean =
    current in 100L..(maxCurrentA * 1000L) &&
      power in 100L..(maxPowerW * 1000L) &&
      (voltage == null || voltage in 165_000L..277_000L)

  companion object {
    fun forModel(model: String?): ZigbeeS60ThresholdLimits? = when {
      model.equals("S60ZBTPF", true) -> ZigbeeS60ThresholdLimits(4000, 17, 16)
      model.equals("S60ZBTPG", true) -> ZigbeeS60ThresholdLimits(3250, 14, 13)
      else -> null
    }
  }
}
