package org.supla.android.features.supwall

// SPDX-License-Identifier: GPL-2.0-or-later

import android.content.Context
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale

internal object SupLanReceiverWire {
  fun identityAck(rootEpoch: Int): ByteArray {
    require(rootEpoch != 0 && rootEpoch != -1)
    return ByteBuffer.allocate(5).order(ByteOrder.LITTLE_ENDIAN).put(0.toByte()).putInt(rootEpoch).array()
  }

  fun ping(timeMillis: Long): ByteArray =
    ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
      .putLong(timeMillis / 1000).putLong((timeMillis % 1000) * 1000).array()
}

internal data class SupLanReceiverIdentity(val deviceId: Int, val rootEpoch: Int, val guidHash: String) {
  fun matches(guid: ByteArray, deviceId: Int): Boolean =
    this.deviceId == deviceId && guidHash == hash(guid)

  fun encode(): String = "$deviceId:$rootEpoch:$guidHash"

  companion object {
    fun hash(guid: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(guid)
      .joinToString("") { "%02x".format(Locale.ROOT, it.toInt() and 0xFF) }

    fun decode(encoded: String): SupLanReceiverIdentity {
      val parts = encoded.split(':')
      require(parts.size == 3)
      val id = parts[0].toInt()
      val epoch = parts[1].toInt()
      require(id > 0 && epoch != 0 && epoch != -1 && parts[2].matches(Regex("[0-9a-f]{64}")))
      return SupLanReceiverIdentity(id, epoch, parts[2])
    }
  }
}

/** Persist the exact SERVER identity before confirming it. No keys or permissions are granted here. */
internal object SupLanReceiverIdentityStore {
  private const val PREFS = "supwall_suplan_receiver_server_identity_v1"
  private val random = SecureRandom()

  private fun prefs(context: Context) =
    context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

  @Synchronized
  fun hasIdentity(context: Context, target: SupLanAccountTarget): Boolean =
    prefs(context).contains(target.accountKey)

  /** Never create or replace an identity during a local read. */
  @Synchronized
  fun existing(context: Context, target: SupLanAccountTarget, guid: ByteArray): SupLanReceiverIdentity? {
    val encoded = prefs(context).getString(target.accountKey, null) ?: return null
    val saved = SupLanReceiverIdentity.decode(encoded)
    return saved.takeIf { it.guidHash == SupLanReceiverIdentity.hash(guid) }
  }

  @Synchronized
  fun verifyGuid(context: Context, target: SupLanAccountTarget, guid: ByteArray) {
    val encoded = prefs(context).getString(target.accountKey, null) ?: return
    check(SupLanReceiverIdentity.decode(encoded).guidHash == SupLanReceiverIdentity.hash(guid)) {
      "Changed receiver GUID"
    }
  }

  @Synchronized
  fun persist(
    context: Context,
    target: SupLanAccountTarget,
    guid: ByteArray,
    identity: SupLanServerIdentity
  ): SupLanReceiverIdentity {
    require(identity.deviceId > 0 && identity.channelIds.isEmpty() && guid.size == 16)
    val prefs = prefs(context)
    val encoded = prefs.getString(target.accountKey, null)
    if (encoded != null) {
      val saved = SupLanReceiverIdentity.decode(encoded)
      check(saved.matches(guid, identity.deviceId)) { "Changed receiver identity" }
      return saved
    }
    var epoch: Int
    do { epoch = random.nextInt() } while (epoch == 0 || epoch == -1)
    val saved = SupLanReceiverIdentity(identity.deviceId, epoch, SupLanReceiverIdentity.hash(guid))
    check(prefs.edit().putString(target.accountKey, saved.encode()).commit())
    return saved
  }
}
