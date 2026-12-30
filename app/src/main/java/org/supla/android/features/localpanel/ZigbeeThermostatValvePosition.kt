package org.supla.android.features.localpanel

/** A diagnostic observation, not the configured heating/idle valve position
 * and not a replacement for the confirmed thermostat RunningState. */
internal object ZigbeeThermostatValvePosition {
  const val CLUSTER = 0xFC11
  const val ATTRIBUTE = 0x6040
  const val ATTRIBUTE_KEY = 0x16040
  const val ZCL_TYPE = 0x20

  fun supportsModel(manufacturer: String?, model: String?): Boolean =
    manufacturer?.trim().equals("SONOFF", true) && model?.trim().equals("TRV-ZBT", true)

  fun supportsFirmware(build: String?, fileVersion: Long?): Boolean {
    val parts = build?.trim()?.let { Regex("^[vV]?(\\d+)\\.(\\d+)\\.(\\d+)$").matchEntire(it) }
      ?.groupValues?.drop(1)?.map { it.toIntOrNull() }
    if (parts != null && parts.all { it != null }) {
      val major = parts[0] ?: return false
      val minor = parts[1] ?: return false
      val patch = parts[2] ?: return false
      return major > 1 || (major == 1 && (minor > 1 || (minor == 1 && patch >= 6)))
    }
    // SONOFF's OTA version is BCD-like, e.g. 0x1106 == 1.1.6.
    val hex = fileVersion?.takeIf { it in 0x1000L..0x9999L }?.toString(16) ?: return false
    return hex.all { it in '0'..'9' } && (fileVersion ?: 0L) >= 0x1106L
  }

  fun decode(value: String?, dataType: String?): Int? {
    if (dataType != null && dataType.trim().let {
        if (it.startsWith("0x", true)) it.substring(2).toIntOrNull(16) else it.toIntOrNull()
      } != ZCL_TYPE) return null
    val raw = value?.trim() ?: return null
    val opening = if (raw.startsWith("0x", true)) {
      raw.substring(2).takeIf { it.length == 2 }?.toIntOrNull(16)
    } else raw.toIntOrNull()
    // 0xff and all out-of-range values are unknown, not 100%.
    return opening?.takeIf { it in 0..100 }
  }
}
