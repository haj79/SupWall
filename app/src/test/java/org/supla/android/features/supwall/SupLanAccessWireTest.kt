package org.supla.android.features.supwall

import org.junit.Assert.*
import org.junit.Test

class SupLanAccessWireTest {
  private val peer = SupLanPeerContext(11, 42, 0x01020304, 1)
  private val key = ByteArray(32) { 0x55.toByte() }
  private val read = listOf(SupLanPeerResource(1, 12345, 1))

  @Test fun ensureWireUsesReadAndLanOnly() {
    assertArrayEquals(byteArrayOf(1, 0x39, 0x30, 0, 0, 1, 1, 1),
      SupLanAccessWire.ensureRead(12345, true))
    assertEquals(0.toByte(), SupLanAccessWire.ensureRead(12345, false).last())
    assertTrue(SupLanAccessWire.accessResult(byteArrayOf(0, 1, 1)).granted)
    assertFalse(SupLanAccessWire.accessResult(byteArrayOf(0, 2, 1)).granted)
    assertFalse(SupLanAccessWire.accessResult(byteArrayOf(0, 1, 2)).granted)
  }

  @Test fun controlRequiresExplicitPermissionAndUsesLanOnly() {
    assertArrayEquals(byteArrayOf(1, 0x39, 0x30, 0, 0, 2, 1, 1),
      SupLanAccessWire.ensureAccess(12345, SupLanAccessWire.CONTROL, true))
    assertEquals(0.toByte(), SupLanAccessWire.ensureAccess(12345, SupLanAccessWire.CONTROL, false).last())
    assertFalse(SupLanAccessWire.permits(1, SupLanAccessWire.CONTROL))
    assertTrue(SupLanAccessWire.permits(2, SupLanAccessWire.CONTROL))
    assertTrue(SupLanAccessWire.permits(2, SupLanAccessWire.READ))
    assertFalse(SupLanAccessWire.permits(4, SupLanAccessWire.READ))
    assertFalse(SupLanAccessWire.permits(4, SupLanAccessWire.CONTROL))
    val snapshot = SupLanAccessWire.destination(SupLanAccessWire.encode(
      SupLanDestinationSnapshot(peer, 11, key, listOf(SupLanPeerResource(1, 12345, 2)))))
    assertEquals(2, snapshot.resources.single().permissions)
  }

  @Test fun destinationPackedSnapshotAndResult() {
    val data = SupLanAccessWire.encode(SupLanDestinationSnapshot(peer, 10, key, read))
    assertEquals(72, data.size)
    assertEquals(32.toByte(), data[31])
    assertEquals(0x55.toByte(), data[32])
    assertEquals(1.toByte(), data[64])
    val snapshot = SupLanAccessWire.destination(data)
    assertEquals(peer, snapshot.context)
    assertEquals(10L, snapshot.revision)
    assertEquals(read, snapshot.resources)
    assertArrayEquals(key, snapshot.key)
    val result = SupLanAccessWire.destinationResult(data, 0)
    assertEquals(32, result.size)
    assertArrayEquals(data.copyOf(31), result.copyOf(31))
    assertEquals(0.toByte(), result.last())
  }

  @Test fun refusesStaleAndConflictingUpdates() {
    val original = SupLanDestinationSnapshot(peer, 10, key, read)
    val revoke = SupLanDestinationSnapshot(peer, 11, null, emptyList())
    assertEquals(0, SupLanDestinationPolicy.result(original, revoke))
    assertEquals(5, SupLanDestinationPolicy.result(revoke, original))
    assertEquals(6, SupLanDestinationPolicy.result(original,
      SupLanDestinationSnapshot(peer, 10, key, emptyList())))
    assertEquals(6, SupLanDestinationPolicy.result(original,
      SupLanDestinationSnapshot(peer, 11, ByteArray(32) { 1 }, read)))
    assertEquals(11, SupLanDestinationPolicy.result(revoke,
      SupLanDestinationSnapshot(peer, 12, null, read)))
    assertEquals(11, SupLanDestinationPolicy.result(null,
      SupLanDestinationSnapshot(peer, 12, null, read)))
    assertEquals(0, SupLanDestinationPolicy.result(original,
      SupLanDestinationSnapshot(peer, 11, null, read)))
  }

  @Test(expected = IllegalArgumentException::class)
  fun rejectsTruncatedAssociation() {
    SupLanAccessWire.destination(SupLanAccessWire.encode(SupLanDestinationSnapshot(peer, 10, key, read)).copyOf(71))
  }

  @Test(expected = IllegalArgumentException::class)
  fun rejectsInvalidPermissionPair() {
    SupLanAccessWire.destination(SupLanAccessWire.encode(SupLanDestinationSnapshot(peer, 10, key,
      listOf(SupLanPeerResource(1, 12345, 3)))))
  }
}
