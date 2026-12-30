package org.supla.android.features.localpanel

/** Standard Zigbee electrical measurements. No manufacturer-name guesses. */
internal object ZigbeeMetering {
  const val ELECTRICAL = 0x0B04
  const val METERING = 0x0702
  const val UNIT = 0x0300
  const val DEMAND = 0x0400
  const val VOLTAGE = 0x0505
  const val CURRENT = 0x0508
  const val POWER = 0x050B
  val electricalValues = listOf(VOLTAGE, CURRENT, POWER)
  val electricalScales = (0x0600..0x0605).toList()

  fun standardElectrical(d: ZigbeeDevice) = DeviceCapabilityEngine.hasServerCluster(d, "0x0B04")
  fun standardMetering(d: ZigbeeDevice) = DeviceCapabilityEngine.hasServerCluster(d, "0x0702")
  fun privateSonoff(d: ZigbeeDevice) = ZigbeeS60Metering.supports(d.manufacturerName, d.modelId) ||
    (d.z2sEnergyProfile == "Z2S_EM_PROFILE_SONOFF" && DeviceCapabilityEngine.hasServerCluster(d, "0xFC11"))
  fun canProbe(d: ZigbeeDevice) = standardElectrical(d) || standardMetering(d) || privateSonoff(d)
  fun supports(d: ZigbeeDevice) = privateSonoff(d) || standardElectrical(d) ||
    (standardMetering(d) && d.plugMetering[UNIT] == 0L)

  fun decode(cluster: Int, attr: Int, raw: String?): Long? {
    val width = when (cluster) {
      ELECTRICAL -> if (attr in electricalValues || attr in electricalScales) 2 else return null
      METERING -> when (attr) {
        UNIT -> 1
        ZigbeeS60Metering.TOTAL -> 6
        ZigbeeS60Metering.MULTIPLIER, ZigbeeS60Metering.DIVISOR, DEMAND -> 3
        else -> return null
      }
      else -> return null
    }
    val signed = cluster == ELECTRICAL && attr == POWER || cluster == METERING && attr == DEMAND
    if (!signed) return ZigbeeS60Metering.decodeUnsigned(raw, width)
    val limit = 1L shl (width * 8 - 1)
    val n = if (raw?.startsWith("0x", true) == true) {
      val hex = raw.substring(2)
      if (hex.length != width * 2 || !hex.matches(Regex("[0-9A-Fa-f]+"))) return null
      val bits = hex.chunked(2).reversed().joinToString("").toLongOrNull(16) ?: return null
      if (bits >= limit) bits - 2 * limit else bits
    } else raw?.toLongOrNull() ?: return null
    return n.takeIf { it > -limit && it < limit }
  }

  data class Reading(val power: Double?, val voltage: Double?, val current: Double?, val energy: Double?)
  fun reading(d: ZigbeeDevice, now: Long): Reading {
    fun fresh(a: Int) = d.plugMeasurementTimes[a]?.let { now - it in 0L..180_000L } == true
    fun standard(a: Int, mul: Int, div: Int): Double? {
      val value = d.plugMetering[a]?.takeIf { fresh(a) } ?: return null
      val multiplier = d.plugMetering[mul]?.takeIf { it > 0 } ?: return null
      val divisor = d.plugMetering[div]?.takeIf { it > 0 } ?: return null
      return value.toDouble() * multiplier / divisor
    }
    fun privateValue(a: Int) = d.plugMeasurements[a]?.takeIf { privateSonoff(d) && fresh(a) }?.div(1000.0)
    val kwh = d.plugMetering[UNIT] == 0L || privateSonoff(d)
    return Reading(
      standard(POWER, 0x0604, 0x0605) ?: privateValue(ZigbeeS60Metering.POWER) ?:
        if (kwh) standard(DEMAND, ZigbeeS60Metering.MULTIPLIER, ZigbeeS60Metering.DIVISOR)?.times(1000) else null,
      standard(VOLTAGE, 0x0600, 0x0601) ?: privateValue(ZigbeeS60Metering.VOLTAGE),
      standard(CURRENT, 0x0602, 0x0603) ?: privateValue(ZigbeeS60Metering.CURRENT),
      if (kwh) standard(ZigbeeS60Metering.TOTAL, ZigbeeS60Metering.MULTIPLIER, ZigbeeS60Metering.DIVISOR) else null
    )
  }
}
