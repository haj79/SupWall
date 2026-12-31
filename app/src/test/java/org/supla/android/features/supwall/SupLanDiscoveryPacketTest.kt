package org.supla.android.features.supwall

import org.junit.Assert.*
import org.junit.Test

class SupLanDiscoveryPacketTest {
  @Test fun acceptsSupLanV1LocateFrameShape() {
    val locate = ByteArray(50).apply { this[0] = 1; this[1] = 1 }
    assertTrue(SupLanDiscoveryPacket.isLocate(locate, 0, locate.size))
  }

  @Test fun rejectsWrongVersionTypeLengthOrOffset() {
    val locate = ByteArray(50).apply { this[0] = 1; this[1] = 1 }
    assertFalse(SupLanDiscoveryPacket.isLocate(locate, -1, 50))
    assertFalse(SupLanDiscoveryPacket.isLocate(locate, 1, 50))
    assertFalse(SupLanDiscoveryPacket.isLocate(locate, 0, 49))
    assertFalse(SupLanDiscoveryPacket.isLocate(locate, 0, 51))
    locate[0] = 2
    assertFalse(SupLanDiscoveryPacket.isLocate(locate, 0, 50))
    locate[0] = 1
    locate[1] = 2
    assertFalse(SupLanDiscoveryPacket.isLocate(locate, 0, 50))
  }

  @Test fun respectsPacketOffsetAndLengthWithinReceiveBuffer() {
    val buffer = ByteArray(1500).apply { this[5] = 1; this[6] = 1 }
    assertTrue(SupLanDiscoveryPacket.isLocate(buffer, 5, 50))
    assertFalse(SupLanDiscoveryPacket.isLocate(buffer, 0, 50))
  }
}
