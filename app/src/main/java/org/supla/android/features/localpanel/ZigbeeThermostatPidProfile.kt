package org.supla.android.features.localpanel

/**
 * Native adaptive valve regulation, not a second software thermostat.
 * Only add a model when its attribute and enum values are verified.
 * The current thermostat transport supports private Sonoff cluster 0xFC11.
 */
internal data class ZigbeeThermostatPidProfile(
  val attributeKey: Int,
  val zclType: Int,
  val disabledValue: Int,
  val enabledValue: Int
) {
  fun decode(value: Int?): Boolean? = when (value) {
    disabledValue -> false
    enabledValue -> true
    else -> null
  }

  fun encode(enabled: Boolean): Int = if (enabled) enabledValue else disabledValue

  companion object {
    fun forDevice(manufacturer: String?, model: String?): ZigbeeThermostatPidProfile? = when {
      // SONOFF TRV-ZBT: FC11/6013, ENUM8: manual=1, adaptive PID=2.
      // Other SONOFF valve models and firmware revisions may use different enums/attributes.
      manufacturer.equals("SONOFF", true) && model?.trim().equals("TRV-ZBT", true) ->
        ZigbeeThermostatPidProfile(0x16013, 0x30, 1, 2)
      // SONOFF TRVZB (firmware with Smart Temperature Control):
      // FC11/6017, BITMAP8: disabled=0x00, adaptive PID=0x02.
      // The radio must confirm a documented value before exposing PID.
      manufacturer?.trim().equals("SONOFF", true) && model?.trim().equals("TRVZB", true) ->
        ZigbeeThermostatPidProfile(0x16017, 0x18, 0, 2)
      else -> null
    }
  }
}
