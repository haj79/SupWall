package org.supla.android.features.supwall

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Test

class SupLanSrpcTest {
  @Test fun packetRoundTripAndVersionCheck() {
    val bytes = ByteArrayOutputStream()
    val payload = ByteArray(23).apply { this[0] = 1; this[1] = 30 }
    SupLanSrpc.write(DataOutputStream(bytes), SupLanSrpcFrame(30, 7, SupLanSrpc.VERSION_RESULT, payload))
    val frame = SupLanSrpc.read(DataInputStream(ByteArrayInputStream(bytes.toByteArray())))
    assertEquals(7, frame.requestId)
    assertTrue(SupLanSrpc.serverVersion(frame).supportsSupLan)
  }

  @Test(expected = IOException::class) fun rejectsInvalidTrailer() {
    val bytes = ByteArrayOutputStream()
    SupLanSrpc.write(DataOutputStream(bytes), SupLanSrpcFrame(30, 1, SupLanSrpc.GET_VERSION, ByteArray(0)))
    val data = bytes.toByteArray().apply { this[lastIndex] = 0 }
    SupLanSrpc.read(DataInputStream(ByteArrayInputStream(data)))
  }

  private fun channel(number: Int) = SupLanRegistrationChannel(number, "RELAY:1",
    2900, 0x20, 130, 0x10000, ByteArray(8))
  private fun credentials() = SupLanDeviceCredentials("server.example", "sample@example.invalid",
    ByteArray(16) { 1 }, ByteArray(16) { 2 })

  @Test fun existingRegistrationKeepsOldSlotAndFlag() {
    val request = SupLanDeviceRegistrationWire.existingRequest(credentials(), mapOf(7 to "RELAY:1"),
      listOf(channel(7)), 0x2000, "test")
    assertEquals(609, request.size)
    assertEquals(1, request[583].toInt())
    assertEquals(7, request[584].toInt())
    val flags = ByteBuffer.wrap(request, 575, 4).order(ByteOrder.LITTLE_ENDIAN).int
    assertEquals(0xA2000, flags)
  }

  @Test(expected = IllegalArgumentException::class) fun existingRegistrationRejectsRenumbering() {
    SupLanDeviceRegistrationWire.existingRequest(credentials(), mapOf(7 to "RELAY:1"),
      listOf(channel(0)), 0, "test")
  }

  @Test(expected = IllegalArgumentException::class) fun newRegistrationRequiresApproval() {
    SupLanDeviceRegistrationWire.firstRequest(credentials(), false, emptyList(), 0, "test")
  }

  @Test(expected = IllegalArgumentException::class) fun newRegistrationRejectsEmptyChannels() {
    SupLanDeviceRegistrationWire.firstRequest(credentials(), true, emptyList(), 0, "test")
  }

  @Test fun exchangeReadsSuccessfulRegistrationAndPositionalIdentities() {
    val server = ByteArrayOutputStream()
    val result = ByteBuffer.allocate(7).order(ByteOrder.LITTLE_ENDIAN).putInt(3)
      .put(30.toByte()).put(30.toByte()).put(1.toByte()).array()
    val identity = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
      .putInt(33).putInt(1).putInt(44).array()
    SupLanSrpc.write(DataOutputStream(server), SupLanSrpcFrame(30, 1, SupLanSrpc.REGISTER_RESULT, result))
    SupLanSrpc.write(DataOutputStream(server), SupLanSrpcFrame(30, 2, SupLanServerIdentityWire.CALL_IDENTITIES, identity))
    val outgoing = ByteArrayOutputStream()
    val exchange = SupLanDeviceRegistrationExchange(DataInputStream(ByteArrayInputStream(server.toByteArray())),
      DataOutputStream(outgoing))
    assertEquals(SupLanServerIdentity(33, mapOf(7 to 44)), exchange.existing(
      credentials(), mapOf(7 to "RELAY:1"), listOf(channel(7)), 0, "test",
      ownerStopped = true, newRegistrationDisabled = true, takeoverApproved = true))
    assertEquals(SupLanSrpc.REGISTER_DEVICE_E,
      SupLanSrpc.read(DataInputStream(ByteArrayInputStream(outgoing.toByteArray()))).call)
  }
}
