package org.supla.android.features.supwall

// SPDX-License-Identifier: GPL-2.0-or-later
// SUPLA protocol 30: supla-common/proto.h TSD_SuplaDeviceIdentities.

import java.nio.ByteBuffer
import java.nio.ByteOrder

internal data class SupLanServerIdentity(val deviceId: Int, val channelIds: Map<Int, Int>)

/** Decode the SERVER's positional IDs against the exact channel-number registration order. */
internal object SupLanServerIdentityWire {
  const val PROTOCOL_VERSION = 30
  // SERVER identities are emitted only when both capabilities are advertised.
  const val DEVICE_FLAG = 0x80000
  const val SYNC_DONE_FLAG = 0x20000
  const val REGISTRATION_FLAGS = DEVICE_FLAG or SYNC_DONE_FLAG
  const val CALL_IDENTITIES = 1280
  const val CALL_IDENTITIES_RESULT = 1290

  fun decode(data: ByteArray, registeredChannelNumbers: List<Int>): SupLanServerIdentity? {
    if (data.size < 8 || registeredChannelNumbers.size > 128 ||
      registeredChannelNumbers.any { it !in 0..255 } ||
      registeredChannelNumbers.distinct().size != registeredChannelNumbers.size) return null
    val buffer = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
    val deviceId = buffer.int
    val count = buffer.int
    if (deviceId <= 0 || count != registeredChannelNumbers.size || data.size != 8 + count * 4) return null
    val ids = List(count) { buffer.int }
    if (ids.any { it <= 0 } || ids.distinct().size != count) return null
    return SupLanServerIdentity(deviceId, registeredChannelNumbers.zip(ids).toMap())
  }
}
