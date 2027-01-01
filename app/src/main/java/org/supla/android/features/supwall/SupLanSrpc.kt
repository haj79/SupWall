package org.supla.android.features.supwall

// SPDX-License-Identifier: GPL-2.0-or-later
// SUPLA protocol: supla-common/proto.h and srpc.c.

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

internal class SupLanSrpcFrame(val version: Int, val requestId: Int, val call: Int, val data: ByteArray)

internal object SupLanSrpc {
  const val GET_VERSION = 10
  const val VERSION_RESULT = 20
  const val VERSION_ERROR = 30
  const val PING_SERVER = 40
  const val PING_SERVER_RESULT = 50
  const val DEVICE_SYNC_DONE = 1270
  const val REGISTER_DEVICE_E = 69
  const val REGISTER_RESULT = 70
  const val REGISTER_RESULT_B = 71
  private const val MAX_DATA = 10240
  private val TAG = "SUPLA".toByteArray(Charsets.US_ASCII)

  fun write(out: DataOutputStream, frame: SupLanSrpcFrame) {
    require(frame.version in 1..SupLanServerIdentityWire.PROTOCOL_VERSION)
    require(frame.call > 0 && frame.data.size <= MAX_DATA)
    val header = ByteBuffer.allocate(13).order(ByteOrder.LITTLE_ENDIAN)
      .put(frame.version.toByte()).putInt(frame.requestId).putInt(frame.call).putInt(frame.data.size)
    out.write(TAG)
    out.write(header.array())
    out.write(frame.data)
    out.write(TAG)
    out.flush()
  }

  fun read(input: DataInputStream): SupLanSrpcFrame = readAfterFirstByte(input, input.readUnsignedByte())

  /** A caller may poll for the first byte; a partial frame must never be retried. */
  fun readAfterFirstByte(input: DataInputStream, firstByte: Int): SupLanSrpcFrame {
    fun expectTag() {
      val tag = ByteArray(TAG.size)
      input.readFully(tag)
      if (!tag.contentEquals(TAG)) throw IOException("Nieprawidłowa ramka SRPC")
    }
    val tag = ByteArray(TAG.size)
    tag[0] = firstByte.toByte()
    input.readFully(tag, 1, tag.size - 1)
    if (!tag.contentEquals(TAG)) throw IOException("Nieprawidłowa ramka SRPC")
    val version = input.readUnsignedByte()
    val header = ByteArray(12).also { input.readFully(it) }
    val buf = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
    val requestId = buf.int
    val call = buf.int
    val size = buf.int
    if (version !in 1..255 || call <= 0 || size !in 0..MAX_DATA) throw IOException("Nieprawidłowy nagłówek SRPC")
    val data = ByteArray(size).also { input.readFully(it) }
    expectTag()
    return SupLanSrpcFrame(version, requestId, call, data)
  }

  data class ServerVersion(val minimum: Int, val maximum: Int) {
    val supportsSupLan: Boolean get() = SupLanServerIdentityWire.PROTOCOL_VERSION in minimum..maximum
  }

  fun serverVersion(frame: SupLanSrpcFrame): ServerVersion {
    val expectedLength = when (frame.call) {
      VERSION_RESULT -> 23
      VERSION_ERROR -> 2
      else -> throw IOException("Brak odpowiedzi wersji SUPLA")
    }
    if (frame.data.size != expectedLength) throw IOException("Nieprawidłowa odpowiedź wersji")
    val minimum = frame.data[0].toInt() and 0xFF
    val maximum = frame.data[1].toInt() and 0xFF
    if (minimum == 0 || maximum < minimum) throw IOException("Nieprawidłowy zakres wersji")
    return ServerVersion(minimum, maximum)
  }
}
