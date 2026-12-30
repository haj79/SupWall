package org.supla.android.features.localpanel

/** Physical SONOFF TRV-ZBT setting, distinct from the bridge's window contact
 * and from an actual window-open alarm. Unknown is never equivalent to OFF. */
enum class ZigbeeTrvAutoWindowState(val enabled: Boolean?) {
  UNKNOWN(null), UNSUPPORTED(null), OFF(false), ON(true)
}

internal object ZigbeeTrvAutoWindow {
  const val CLUSTER = 0xFC11
  const val ATTRIBUTE = 0x6000
  const val ATTRIBUTE_KEY = 0x16000
  const val ZCL_TYPE = 0x10

  fun encode(enabled: Boolean): Int = if (enabled) 1 else 0

  private fun code(raw: Any?): Int? = when (raw) {
    is Number -> raw.toInt().takeIf { it.toDouble() == raw.toDouble() }
    is String -> raw.trim().let {
      if (it.startsWith("0x", true)) it.substring(2).toIntOrNull(16) else it.toIntOrNull()
    }
    else -> null
  }

  /** Accept only successful boolean reports or explicit UNSUPPORTED_ATTRIBUTE.
   * The endpoint, cluster, attribute and command kind are checked by the caller.
   * Do not turn malformed replies or send acknowledgements into switch state. */
  fun decode(status: Any?, dataType: Any?, raw: Any?): ZigbeeTrvAutoWindowState? {
    if (status != null) {
      val result = code(status)
      if (result == 0x86) return ZigbeeTrvAutoWindowState.UNSUPPORTED
      if (result != 0) return null
    }
    if (dataType != null && code(dataType) != ZCL_TYPE) return null
    if (raw is String && raw.trim().startsWith("0x", true) &&
      !raw.trim().matches(Regex("0[xX][0-9a-fA-F]{2}"))) return null
    return when (code(raw)) {
      0 -> ZigbeeTrvAutoWindowState.OFF
      1 -> ZigbeeTrvAutoWindowState.ON
      else -> null
    }
  }

  fun confirms(state: ZigbeeTrvAutoWindowState, requested: Int, sent: Boolean): Boolean =
    sent && state.enabled?.let(::encode) == requested
}
