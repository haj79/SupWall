package org.supla.android.features.supwall

// SPDX-License-Identifier: GPL-2.0-or-later
// TDS_SuplaRegisterDevice_E and TDS_SuplaDeviceChannel_C from SUPLA protocol.
// No credential or full packet logging. Device backends and the zero-channel
// test receiver have separate, explicitly approved registration paths.

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

internal class SupLanDeviceCredentials(
  val host: String,
  val email: String,
  val guid: ByteArray,
  val authKey: ByteArray
)

internal class SupLanRegistrationChannel(
  val number: Int,
  val key: String,
  val type: Int,
  val functions: Int,
  val defaultFunction: Int,
  val flags: Int,
  val value: ByteArray
) {
  fun toWire(): ByteArray {
    require(number in 0..255 && key.isNotBlank() && type > 0 && value.size == 8)
    return ByteBuffer.allocate(25).order(ByteOrder.LITTLE_ENDIAN)
      .put(number.toByte()).putInt(type).putInt(functions).putInt(defaultFunction)
      .putInt(flags).put(value).array()
  }
}

internal object SupLanDeviceRegistrationWire {
  private fun fixed(value: String, size: Int): ByteArray {
    val bytes = value.toByteArray(Charsets.UTF_8)
    require(bytes.size < size && '\u0000' !in value)
    return ByteArray(size).also { bytes.copyInto(it) }
  }

  // Existing device only. Never fall back to a fresh GUID or drop old slots.
  fun existingRequest(
    credentials: SupLanDeviceCredentials,
    confirmedSlots: Map<Int, String>,
    channels: List<SupLanRegistrationChannel>,
    existingFlags: Int,
    softwareVersion: String
  ): ByteArray {
    require(channels.size <= 128 && channels.map { it.number }.distinct().size == channels.size)
    val proposed = channels.associate { it.number to it.key }
    require(SupLanRegistrationGuard.matchesConfirmedSlots(confirmedSlots, proposed)) {
      "Niezgodna numeracja istniejącego urządzenia"
    }
    return encode(credentials, channels, "WallPanel", existingFlags, softwareVersion)
  }

  /**
   * Separate first-registration path, for a standalone installation only.
   * The caller must obtain explicit user approval; this does not generate keys.
   */
  fun firstRequest(
    credentials: SupLanDeviceCredentials,
    userApproved: Boolean,
    channels: List<SupLanRegistrationChannel>,
    enabledFlags: Int,
    softwareVersion: String
  ): ByteArray {
    require(userApproved)
    require(channels.isNotEmpty()) { "Brak rzeczywistych kanałów do rejestracji" }
    return encode(credentials, channels, "SupWall Panel", enabledFlags, softwareVersion)
  }

  /** Receiver-only test registration: never publish I/O channels. */
  fun receiverRequest(
    credentials: SupLanDeviceCredentials,
    userApproved: Boolean,
    softwareVersion: String
  ): ByteArray {
    require(userApproved)
    return encode(credentials, emptyList(), "SupWall Panel", 0, softwareVersion)
  }

  private fun encode(
    credentials: SupLanDeviceCredentials,
    channels: List<SupLanRegistrationChannel>,
    name: String,
    flags: Int,
    softwareVersion: String
  ): ByteArray {
    require(credentials.guid.size == 16 && credentials.guid.any { it != 0.toByte() })
    require(credentials.authKey.size == 16 && credentials.authKey.any { it != 0.toByte() })
    require(credentials.email.isNotBlank() && credentials.host.isNotBlank())
    require(channels.size <= 128 && channels.map { it.number }.distinct().size == channels.size)
    require(channels.map { it.key }.distinct().size == channels.size)
    val out = ByteArrayOutputStream()
    out.write(fixed(credentials.email, 256))
    out.write(credentials.authKey)
    out.write(credentials.guid)
    out.write(fixed(name, 201))
    out.write(fixed(softwareVersion, 21))
    out.write(fixed(credentials.host, 65))
    out.write(ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
      .putInt(flags or SupLanServerIdentityWire.REGISTRATION_FLAGS).putShort(0).putShort(0).array())
    out.write(channels.size)
    channels.forEach { out.write(it.toWire()) }
    return out.toByteArray()
  }

  fun accepted(frame: SupLanSrpcFrame): Boolean {
    if (frame.version < SupLanServerIdentityWire.PROTOCOL_VERSION) throw IOException("Serwer nie obsługuje protokołu 30")
    if (frame.call != SupLanSrpc.REGISTER_RESULT && frame.call != SupLanSrpc.REGISTER_RESULT_B)
      throw IOException("Brak odpowiedzi rejestracji")
    if (frame.call == SupLanSrpc.REGISTER_RESULT && frame.data.size != 7)
      throw IOException("Nieprawidłowa odpowiedź rejestracji")
    if (frame.call == SupLanSrpc.REGISTER_RESULT_B) {
      if (frame.data.size < 9) throw IOException("Nieprawidłowa odpowiedź rejestracji")
      val reportSize = (frame.data[7].toInt() and 0xFF) or ((frame.data[8].toInt() and 0xFF) shl 8)
      if (reportSize > 256 || frame.data.size != 9 + reportSize) throw IOException("Nieprawidłowy raport kanałów")
    }
    return ByteBuffer.wrap(frame.data).order(ByteOrder.LITTLE_ENDIAN).int == 3
  }
}

/**
 * Registration exchange on an already authenticated TLS stream, once the
 * actual channel owner has approved the handover. Returns the SERVER identity;
 * caller must persist it and complete provisioning before acknowledging it.
 *
 * Not launched by the diagnostics switch. No automatic registration or retry.
 */
internal data class SupLanReceiverRegistration(val identity: SupLanServerIdentity, val activityTimeoutSeconds: Int)

internal class SupLanDeviceRegistrationExchange(
  private val input: DataInputStream,
  private val output: DataOutputStream,
  private val requestId: Int = 1
) {
  fun existing(
    credentials: SupLanDeviceCredentials,
    confirmedSlots: Map<Int, String>,
    channels: List<SupLanRegistrationChannel>,
    existingFlags: Int,
    softwareVersion: String,
    ownerStopped: Boolean,
    newRegistrationDisabled: Boolean,
    takeoverApproved: Boolean
  ): SupLanServerIdentity {
    // All three conditions must be established by the future handover flow.
    // In particular, disable new registrations on Cloud so an unknown GUID
    // cannot silently create another I/O device.
    require(ownerStopped && newRegistrationDisabled && takeoverApproved)
    val request = SupLanDeviceRegistrationWire.existingRequest(
      credentials, confirmedSlots, channels, existingFlags, softwareVersion)
    return exchange(request, channels.map { it.number }).identity
  }

  fun first(
    credentials: SupLanDeviceCredentials,
    channels: List<SupLanRegistrationChannel>,
    enabledFlags: Int,
    softwareVersion: String,
    userApproved: Boolean
  ): SupLanServerIdentity {
    val request = SupLanDeviceRegistrationWire.firstRequest(
      credentials, userApproved, channels, enabledFlags, softwareVersion)
    return exchange(request, channels.map { it.number }).identity
  }

  fun receiver(
    credentials: SupLanDeviceCredentials,
    softwareVersion: String,
    userApproved: Boolean
  ): SupLanReceiverRegistration =
    exchange(SupLanDeviceRegistrationWire.receiverRequest(credentials, userApproved, softwareVersion), emptyList())

  private fun exchange(request: ByteArray, registeredChannelNumbers: List<Int>): SupLanReceiverRegistration {
    // The positional snapshot must describe the exact channel sequence in the request.
    require(request.size == 584 + 25 * registeredChannelNumbers.size)
    require((request[583].toInt() and 0xFF) == registeredChannelNumbers.size)
    require(registeredChannelNumbers.indices.all { i ->
      (request[584 + 25 * i].toInt() and 0xFF) == registeredChannelNumbers[i]
    })
    try {
      SupLanSrpc.write(output, SupLanSrpcFrame(SupLanServerIdentityWire.PROTOCOL_VERSION, requestId,
        SupLanSrpc.REGISTER_DEVICE_E, request))
    } finally { request.fill(0) }
    val registration = SupLanSrpc.read(input)
    if (!SupLanDeviceRegistrationWire.accepted(registration)) {
      throw SupLanRegistrationRejected(ByteBuffer.wrap(registration.data).order(ByteOrder.LITTLE_ENDIAN).int)
    }
    val identity = SupLanSrpc.read(input)
    if (identity.version < SupLanServerIdentityWire.PROTOCOL_VERSION ||
      identity.call != SupLanServerIdentityWire.CALL_IDENTITIES) throw IOException("Brak tożsamości SERVER")
    val snapshot = SupLanServerIdentityWire.decode(identity.data, registeredChannelNumbers)
      ?: throw IOException("Niezgodna mapa identyfikatorów SERVER")
    return SupLanReceiverRegistration(snapshot, registration.data[4].toInt() and 0xFF)
  }
}
