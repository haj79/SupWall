package org.supla.android.features.supwall

import org.junit.Assert.*
import org.junit.Test

class SupLanRegistrationGuardTest {
  private val relay = "0011223344556677:SWITCH"
  private val sensor = "0011223344556688:TEMP_HUMIDITY"

  @Test fun preservesFixedPrefixAndRetiredSlot() {
    val slots = SupLanRegistrationGuard.proposedSlots(true, true, true, true,
      listOf(SupLanReservedSlot(0, relay, retired = true), SupLanReservedSlot(2, sensor)))
    assertEquals(mapOf(0 to "RELAY:1", 1 to "RELAY:2", 2 to "LED", 3 to "MATTER_SWITCH",
      4 to "MATTER_ENERGY", 7 to sensor), slots)
  }

  @Test fun refusesAnyShiftRemovalOrAdditionDuringTakeover() {
    val old = mapOf(0 to "RELAY:1", 1 to relay, 3 to sensor)
    assertTrue(SupLanRegistrationGuard.matchesConfirmedSlots(old, old))
    assertFalse(SupLanRegistrationGuard.matchesConfirmedSlots(old, old - 0))
    assertFalse(SupLanRegistrationGuard.matchesConfirmedSlots(old, old + (4 to "LED")))
    assertFalse(SupLanRegistrationGuard.matchesConfirmedSlots(old, mapOf(0 to relay, 1 to "RELAY:1", 3 to sensor)))
    assertFalse(SupLanRegistrationGuard.matchesConfirmedSlots(emptyMap(), emptyMap()))
  }

  @Test fun duplicateReservationIsRejected() {
    assertNull(SupLanRegistrationGuard.proposedSlots(false, false, false, false,
      listOf(SupLanReservedSlot(0, relay), SupLanReservedSlot(0, sensor))))
    assertNull(SupLanRegistrationGuard.proposedSlots(false, false, false, false,
      listOf(SupLanReservedSlot(0, relay), SupLanReservedSlot(1, relay))))
  }
}
