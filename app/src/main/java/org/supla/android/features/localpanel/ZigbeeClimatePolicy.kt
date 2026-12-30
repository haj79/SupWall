package org.supla.android.features.localpanel

/** A displayed confirmed reading is independent of its freshness for control.
 * Unknown/invalid readings are never substituted with synthetic zeroes.
 */
internal object ZigbeeClimatePolicy {
  private const val FRESH_MS = 30 * 60 * 1000L

  fun temperature(value: Double?): Double? =
    value?.takeIf { it.isFinite() && it > -273.0 && it <= 327.67 }

  fun humidity(value: Double?): Double? =
    value?.takeIf { it.isFinite() && it in 0.0..100.0 }

  fun isFresh(lastReportAtMs: Long?, nowMs: Long): Boolean =
    lastReportAtMs != null && lastReportAtMs > 0L && nowMs - lastReportAtMs in 0L until FRESH_MS

  fun needsRead(value: Double?, lastReportAtMs: Long?, nowMs: Long): Boolean =
    value == null || !isFresh(lastReportAtMs, nowMs)
}
