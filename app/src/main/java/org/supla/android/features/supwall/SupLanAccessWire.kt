package org.supla.android.features.supwall

// SPDX-License-Identifier: GPL-2.0-or-later
// SUPLA protocol 30, packed SRPC payloads (little endian).

import java.nio.ByteBuffer
import java.nio.ByteOrder

internal data class SupLanPeerContext(
  val sourceId: Int, val destinationId: Int, val rootEpoch: Int, val generation: Long
)
internal data class SupLanPeerResource(val type: Int, val id: Int, val permissions: Int)
internal class SupLanDestinationSnapshot(
  val context: SupLanPeerContext,
  val revision: Long,
  val key: ByteArray?,
  val resources: List<SupLanPeerResource>
)

internal data class SupLanAccessResult(val result: Int, val status: Int, val delivery: Int) {
  val granted: Boolean get() = result == 0 && status == 1 && delivery == 1
}

internal object SupLanAccessWire {
  const val READ = 1
  const val CONTROL = 2
  const val ENSURE = 1340
  const val ENSURE_RESULT = 1350
  const val DESTINATION_ASSOCIATION = 1320
  const val DESTINATION_RESULT = 1330
  const val OK = 0
  const val INVALID = 1
  const val PERSISTENCE_ERROR = 4
  const val STALE_REVISION = 5
  const val REVISION_CONFLICT = 6
  const val STALE_GENERATION = 7
  const val NOT_AUTHORIZED = 9
  const val KEY_REQUIRED = 11
  private const val HEADER = 66

  fun ensureRead(channelId: Int, allowApproval: Boolean): ByteArray =
    ensureAccess(channelId, READ, allowApproval)

  fun ensureAccess(channelId: Int, permission: Int, allowApproval: Boolean): ByteArray {
    require(channelId > 0 && permission in listOf(READ, CONTROL))
    return ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
      .put(1.toByte()).putInt(channelId).put(permission.toByte()).put(1.toByte())
      .put(if (allowApproval) 1.toByte() else 0.toByte()).array()
  }

  fun permits(permissions: Int, required: Int): Boolean = when (required) {
    READ -> (permissions and (READ or CONTROL)) != 0
    CONTROL -> (permissions and CONTROL) != 0
    else -> false
  }

  fun accessResult(data: ByteArray): SupLanAccessResult {
    require(data.size == 3)
    return SupLanAccessResult(data[0].toInt() and 255, data[1].toInt() and 255, data[2].toInt() and 255)
  }

  private fun ByteBuffer.u8(): Int = get().toInt() and 255
  private fun ByteBuffer.u32(): Long = int.toLong() and 0xFFFFFFFFL

  fun destination(data: ByteArray): SupLanDestinationSnapshot {
    require(data.size >= HEADER)
    val b = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
    require(b.u8() == 1 && b.long == 0L && b.u8() == 1)
    val source = b.int
    require(b.u8() == 1)
    val dest = b.int
    val epoch = b.int
    val gen = b.u32()
    val rev = b.u32()
    val keySize = b.u8()
    require(source > 0 && dest > 0 && source != dest && epoch != 0 && epoch != -1 &&
      gen > 0 && rev > 0 && keySize in listOf(0, 32))
    val count = (ByteBuffer.wrap(data, 64, 2).order(ByteOrder.LITTLE_ENDIAN).short.toInt() and 65535)
    require(count <= 89 && data.size == HEADER + count * 6)
    b.position(HEADER)
    val resources = ArrayList<SupLanPeerResource>(count)
    repeat(count) {
      val type = b.u8()
      val id = b.int
      val permissions = b.u8()
      require(type in 1..2 && id > 0 && (type != 2 || id == source) &&
        permissions in 1..7 && (permissions and 3) != 3)
      val last = resources.lastOrNull()
      require(last == null || last.type < type || (last.type == type && last.id < id))
      resources += SupLanPeerResource(type, id, permissions)
    }
    val key = if (keySize == 32) data.copyOfRange(32, 64) else null
    if (count > 0 && key != null && (key.all { it == 0.toByte() } || key.all { it == 255.toByte() })) {
      key.fill(0)
      throw IllegalArgumentException("Invalid peer key")
    }
    return SupLanDestinationSnapshot(SupLanPeerContext(source, dest, epoch, gen), rev, key, resources)
  }

  fun destinationResult(data: ByteArray, result: Int): ByteArray {
    require(data.size >= 31 && result in 0..255)
    // Echo exact PeerContext and AclRevision, never echo PeerKey.
    return data.copyOf(32).also { it[31] = result.toByte() }
  }

  /** Canonical complete snapshot with effective key, suitable for encrypted storage. */
  fun encode(snapshot: SupLanDestinationSnapshot): ByteArray {
    val c = snapshot.context
    val key = snapshot.key
    val b = ByteBuffer.allocate(HEADER + snapshot.resources.size * 6).order(ByteOrder.LITTLE_ENDIAN)
    b.put(1.toByte()).putLong(0).put(1.toByte()).putInt(c.sourceId).put(1.toByte())
      .putInt(c.destinationId).putInt(c.rootEpoch).putInt(c.generation.toInt()).putInt(snapshot.revision.toInt())
      .put((key?.size ?: 0).toByte()).put(key ?: ByteArray(32)).putShort(snapshot.resources.size.toShort())
    snapshot.resources.forEach { b.put(it.type.toByte()).putInt(it.id).put(it.permissions.toByte()) }
    return b.array()
  }
}

/** Server's complete ACL replaces the previous ACL. No stale update can resurrect access. */
internal object SupLanDestinationPolicy {
  fun result(old: SupLanDestinationSnapshot?, next: SupLanDestinationSnapshot): Int {
    if (old != null && old.context.rootEpoch == next.context.rootEpoch) {
      if (next.context.generation < old.context.generation) return SupLanAccessWire.STALE_GENERATION
      if (next.context.generation == old.context.generation) {
        if (next.revision < old.revision) return SupLanAccessWire.STALE_REVISION
        if (next.revision == old.revision && next.resources != old.resources)
          return SupLanAccessWire.REVISION_CONFLICT
        if (old.key != null && next.key != null && !old.key.contentEquals(next.key))
          return SupLanAccessWire.REVISION_CONFLICT
      }
    }
    if (next.resources.isNotEmpty() && next.key == null &&
      (old == null || old.context != next.context || old.key == null)) return SupLanAccessWire.KEY_REQUIRED
    return SupLanAccessWire.OK
  }
}
