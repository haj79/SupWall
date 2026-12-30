package org.supla.android.features.localpanel

/** OEM device-table lifecycle (EmberAfPluginDeviceTableDeviceState).
 * LEAVE_SENT is not a successful removal; LEFT is not proof of durable
 * removal either. Only complete snapshots without the EUI confirm deletion.
 * JOINED/UNRESPONSIVE are left to our configured reachability monitor:
 * substituting the table's unresponsive bit for the battery monitor would
 * make normal sleeping sensors appear offline.
 */
internal object ZigbeeTableState {
  const val JOINED = 0x10
  const val UNRESPONSIVE = 0x11
  const val LEAVE_SENT = 0x20
  const val LEFT = 0x30

  fun parse(raw: Any?): Int? {
    val value = when (raw) {
      is Number -> raw.toInt().takeIf { it.toDouble() == raw.toDouble() }
      is String -> raw.trim().let {
        if (it.startsWith("0x", true)) it.substring(2).toIntOrNull(16)
        else it.toIntOrNull()
      }
      else -> null
    }
    return value?.takeIf { it in 0..255 }
  }

  fun blocksCommunication(state: Int?, removalPending: Boolean = false): Boolean =
    removalPending || state == LEAVE_SENT || state == LEFT

  // Some devices have more than one endpoint in the same list. A stale
  // JOINED row must not override a leave state reported by another endpoint.
  fun mergeEndpoints(previous: Int?, reported: Int): Int = when {
    previous == LEFT || reported == LEFT -> LEFT
    previous == LEAVE_SENT || reported == LEAVE_SENT -> LEAVE_SENT
    reported == JOINED || reported == UNRESPONSIVE -> reported
    previous == JOINED || previous == UNRESPONSIVE -> previous ?: reported
    else -> reported
  }

  // Missing or unknown state in a later snapshot cannot clear a known leave.
  // A fresh table entry explicitly JOINED/UNRESPONSIVE can restore monitoring.
  fun observe(previous: Int?, reported: Int?): Int? = when (reported) {
    JOINED, UNRESPONSIVE, LEAVE_SENT, LEFT -> reported
    else -> previous ?: reported
  }

  fun label(state: Int): String = when (state) {
    JOINED -> "Dołączony"
    UNRESPONSIVE -> "Brak odpowiedzi wg bramki"
    LEAVE_SENT -> "Wysłano Leave; brak potwierdzenia"
    LEFT -> "Opuszczenie sieci zgłoszone"
    else -> "Nieznany"
  }
}
