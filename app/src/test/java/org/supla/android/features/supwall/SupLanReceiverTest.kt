package org.supla.android.features.supwall

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Test

class SupLanReceiverTest {
  private fun credentials() = SupLanDeviceCredentials(
    "test.example.org", "test@example.org", ByteArray(16) { 1 }, ByteArray(16) { 2 })

  @Test fun receiverHasNoChannelsAndBothFlags() {
    val request = SupLanDeviceRegistrationWire.receiverRequest(credentials(), true, "26.12")
    assertEquals(584, request.size)
    assertEquals(0, request[583].toInt())
    assertEquals(0xA0000, ByteBuffer.wrap(request, 575, 4).order(ByteOrder.LITTLE_ENDIAN).int)
  }

  @Test(expected = IllegalArgumentException::class)
  fun receiverRequiresApproval() {
    SupLanDeviceRegistrationWire.receiverRequest(credentials(), false, "26.12")
  }

  @Test(expected = IllegalArgumentException::class)
  fun normalRegistrationStillRequiresChannels() {
    SupLanDeviceRegistrationWire.firstRequest(credentials(), true, emptyList(), 0, "26.12")
  }

  @Test fun exchangeReturnsServerIdAndTimeout() {
    val incoming = ByteArrayOutputStream()
    val out = DataOutputStream(incoming)
    SupLanSrpc.write(out, SupLanSrpcFrame(30, 1, SupLanSrpc.REGISTER_RESULT,
      byteArrayOf(3, 0, 0, 0, 30, 30, 1)))
    SupLanSrpc.write(out, SupLanSrpcFrame(30, 2, SupLanServerIdentityWire.CALL_IDENTITIES,
      byteArrayOf(42, 0, 0, 0, 0, 0, 0, 0)))
    val sent = ByteArrayOutputStream()
    val result = SupLanDeviceRegistrationExchange(DataInputStream(ByteArrayInputStream(incoming.toByteArray())),
      DataOutputStream(sent)).receiver(credentials(), "26.12", true)
    assertEquals(42, result.identity.deviceId)
    assertTrue(result.identity.channelIds.isEmpty())
    assertEquals(30, result.activityTimeoutSeconds)
    val frame = SupLanSrpc.read(DataInputStream(ByteArrayInputStream(sent.toByteArray())))
    assertEquals(SupLanSrpc.REGISTER_DEVICE_E, frame.call)
    assertEquals(584, frame.data.size)
  }

  @Test fun persistedIdentityAndAck() {
    val guid = credentials().guid
    val saved = SupLanReceiverIdentity(42, 0x12345678, SupLanReceiverIdentity.hash(guid))
    val restored = SupLanReceiverIdentity.decode(saved.encode())
    assertEquals(saved, restored)
    assertTrue(restored.matches(guid, 42))
    assertFalse(restored.matches(guid, 43))
    assertFalse(restored.matches(ByteArray(16), 42))
    assertArrayEquals(byteArrayOf(0, 0x78, 0x56, 0x34, 0x12), SupLanReceiverWire.identityAck(saved.rootEpoch))
  }
}
