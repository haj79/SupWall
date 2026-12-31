package org.supla.android.features.supwall

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Test

class SupLanServerIdentityTest {
  private fun payload(deviceId: Int, vararg channelIds: Int): ByteArray =
    ByteBuffer.allocate(8 + channelIds.size * 4).order(ByteOrder.LITTLE_ENDIAN)
      .putInt(deviceId).putInt(channelIds.size).apply { channelIds.forEach { putInt(it) } }.array()

  @Test fun positionalIdsFollowTheExactRegistrationOrder() {
    assertEquals(SupLanServerIdentity(99, mapOf(0 to 1111, 7 to 2222)),
      SupLanServerIdentityWire.decode(payload(99, 1111, 2222), listOf(0, 7)))
    assertEquals(SupLanServerIdentity(99, mapOf(7 to 1111, 0 to 2222)),
      SupLanServerIdentityWire.decode(payload(99, 1111, 2222), listOf(7, 0)))
  }

  @Test fun rejectsMismatchedCountsAndInvalidIds() {
    assertNull(SupLanServerIdentityWire.decode(payload(99, 1111, 2222), listOf(0)))
    assertNull(SupLanServerIdentityWire.decode(payload(99, 1111, 1111), listOf(0, 7)))
    assertNull(SupLanServerIdentityWire.decode(payload(0, 1111), listOf(0)))
    assertNull(SupLanServerIdentityWire.decode(payload(99, 0), listOf(0)))
    assertNull(SupLanServerIdentityWire.decode(payload(99, 1111).copyOf(11), listOf(0)))
  }
}
