package org.supla.android.features.supwall

// SPDX-License-Identifier: GPL-2.0-or-later

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal data class SupLanDestinationResult(
  val code: Int, val readChannels: Set<Int> = emptySet(), val controlChannels: Set<Int> = emptySet()
)

/** Only authenticated server frames reach this store. Peer keys never appear in UI/logs. */
internal object SupLanDestinationStore {
  private const val PREFS = "supwall_suplan_destination_v1"
  private const val ALIAS = "supwall_suplan_dest_aes_v1"

  private fun key(create: Boolean): SecretKey {
    val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    val existing = ks.getKey(ALIAS, null)
    if (existing != null) return existing as? SecretKey ?: error("Invalid key")
    check(create)
    return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
      init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
        .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
      generateKey()
    }
  }

  private fun decrypt(encoded: String, slot: String): SupLanDestinationSnapshot {
    val parts = encoded.split(':')
    require(parts.size == 2)
    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(Cipher.DECRYPT_MODE, key(false), GCMParameterSpec(128, Base64.decode(parts[0], Base64.NO_WRAP)))
    cipher.updateAAD(slot.toByteArray(Charsets.US_ASCII))
    val plain = cipher.doFinal(Base64.decode(parts[1], Base64.NO_WRAP))
    try { return SupLanAccessWire.destination(plain) } finally { plain.fill(0) }
  }

  private fun encrypt(snapshot: SupLanDestinationSnapshot, slot: String): String {
    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(Cipher.ENCRYPT_MODE, key(true))
    cipher.updateAAD(slot.toByteArray(Charsets.US_ASCII))
    val plain = SupLanAccessWire.encode(snapshot)
    try {
      return Base64.encodeToString(cipher.iv, Base64.NO_WRAP) + ":" +
        Base64.encodeToString(cipher.doFinal(plain), Base64.NO_WRAP)
    } finally { plain.fill(0) }
  }

  /** Read only the exact persisted, account-scoped grant. Caller wipes the returned key. */
  @Synchronized
  fun readPeer(context: Context, target: SupLanAccountTarget, deviceId: Int, sourceId: Int,
               channelId: Int, required: Int = SupLanAccessWire.READ): SupLanDestinationSnapshot? {
    require(deviceId > 0 && sourceId > 0 && channelId > 0 &&
      required in listOf(SupLanAccessWire.READ, SupLanAccessWire.CONTROL))
    val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    val slot = "${target.accountKey}:$deviceId:$sourceId"
    val snapshot = prefs.getString(slot, null)?.let { decrypt(it, slot) } ?: return null
    if (snapshot.context.sourceId == sourceId && snapshot.context.destinationId == deviceId &&
      snapshot.key != null && snapshot.resources.any { it.type == 1 && it.id == channelId && SupLanAccessWire.permits(it.permissions, required) }) {
      return snapshot
    }
    snapshot.key?.fill(0)
    return null
  }

  @Synchronized
  fun apply(context: Context, target: SupLanAccountTarget, deviceId: Int, data: ByteArray): SupLanDestinationResult {
    val next = try { SupLanAccessWire.destination(data) } catch (_: IllegalArgumentException) {
      return SupLanDestinationResult(SupLanAccessWire.INVALID)
    }
    var old: SupLanDestinationSnapshot? = null
    try {
      val peer = next.context
      if (peer.destinationId != deviceId) return SupLanDestinationResult(SupLanAccessWire.NOT_AUTHORIZED)
      val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
      val slot = "${target.accountKey}:$deviceId:${peer.sourceId}"
      old = prefs.getString(slot, null)?.let { decrypt(it, slot) }
      check(old == null || (old.context.sourceId == peer.sourceId && old.context.destinationId == deviceId))
      val decision = SupLanDestinationPolicy.result(old, next)
      if (decision != SupLanAccessWire.OK) return SupLanDestinationResult(decision)
      // Empty ACL is a revocation. Keep revision tombstone, erase the peer key.
      val effectiveKey = if (next.resources.isEmpty()) null else next.key ?: old?.key
      val effective = SupLanDestinationSnapshot(peer, next.revision, effectiveKey, next.resources)
      check(prefs.edit().putString(slot, encrypt(effective, slot)).commit())
      val readChannels = next.resources.filter { it.type == 1 && SupLanAccessWire.permits(it.permissions, SupLanAccessWire.READ) }.map { it.id }.toSet()
      val controlChannels = next.resources.filter { it.type == 1 && SupLanAccessWire.permits(it.permissions, SupLanAccessWire.CONTROL) }.map { it.id }.toSet()
      return SupLanDestinationResult(SupLanAccessWire.OK, readChannels, controlChannels)
    } catch (_: Exception) {
      return SupLanDestinationResult(SupLanAccessWire.PERSISTENCE_ERROR)
    } finally {
      old?.key?.fill(0)
      next.key?.fill(0)
    }
  }
}
