package org.supla.android.features.supwall

// SPDX-License-Identifier: GPL-2.0-or-later

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import dagger.hilt.android.EntryPointAccessors
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal enum class SupLanAccountIdentityStatus {
  NO_EMAIL_ACCOUNT, MISSING, READY, LEGACY_IDENTITY, STORAGE_ERROR, PROFILE_CHANGED
}

internal data class SupLanAccountPreparation(
  val name: String?,
  val target: SupLanAccountTarget?,
  val status: SupLanAccountIdentityStatus
)

/**
 * Durable I/O-device identity for each Cloud account. Never use the Android
 * SUPLA client's keys, another package's credentials, or replace an unreadable
 * stored identity with a newly generated pair.
 *
 * Only explicit preparation generates a pair. It does not open a socket.
 */
internal object SupLanAccountIdentityStore {
  private const val PREFS = "supwall_suplan_device_identity_v1"
  private const val KEY_ALIAS = "supwall_suplan_io_identity_v1"
  private const val KEYSTORE = "AndroidKeyStore"
  private const val TRANSFORMATION = "AES/GCM/NoPadding"
  private const val SECRET_SIZE = 16
  private val random = SecureRandom()

  private suspend fun active(context: Context): Pair<String, SupLanAccountTarget>? {
    val profile = EntryPointAccessors.fromApplication(context.applicationContext, SupLanProfileEntryPoint::class.java)
      .profileRepository().findActiveProfileKtx() ?: return null
    if (!profile.active) return null
    val target = SupLanAccountTarget.parse(profile.id, profile.emailAuth, profile.email,
      profile.serverForCurrentAuthMethod) ?: return null
    return profile.name to target
  }

  suspend fun inspectActive(context: Context): SupLanAccountPreparation = withContext(Dispatchers.IO) {
    val account = active(context) ?: return@withContext SupLanAccountPreparation(
      null, null, SupLanAccountIdentityStatus.NO_EMAIL_ACCOUNT)
    SupLanAccountPreparation(account.first, account.second,
      synchronized(this@SupLanAccountIdentityStore) { status(context, account.second) })
  }

  suspend fun prepare(
    context: Context,
    expected: SupLanAccountTarget,
    userApproved: Boolean
  ): SupLanAccountIdentityStatus = withContext(Dispatchers.IO) {
    require(userApproved)
    val current = active(context)?.second
    if (!expected.matchesActive(current)) return@withContext SupLanAccountIdentityStatus.PROFILE_CHANGED
    synchronized(this@SupLanAccountIdentityStore) {
      val existing = status(context, expected)
      if (existing != SupLanAccountIdentityStatus.MISSING) return@synchronized existing
      try {
        create(context, expected)
        status(context, expected)
      } catch (_: Exception) {
        SupLanAccountIdentityStatus.STORAGE_ERROR
      }
    }
  }

  suspend fun isActive(context: Context, expected: SupLanAccountTarget): Boolean =
    withContext(Dispatchers.IO) { expected.matchesActive(active(context)?.second) }

  /** Registration callers must recheck the selected account at the send boundary. */
  suspend fun credentialsForActive(context: Context, expected: SupLanAccountTarget): SupLanDeviceCredentials? =
    withContext(Dispatchers.IO) {
      val current = active(context)?.second
      if (!expected.matchesActive(current)) return@withContext null
      synchronized(this@SupLanAccountIdentityStore) {
        if (legacyConflicts(context, expected)) return@synchronized null
        val plain = runCatching { read(context, expected) }.getOrNull() ?: return@synchronized null
        try {
          SupLanDeviceCredentials(expected.host, expected.email,
            plain.copyOfRange(0, SECRET_SIZE), plain.copyOfRange(SECRET_SIZE, SECRET_SIZE * 2))
        } finally { plain.fill(0) }
      }
    }

  private fun status(context: Context, target: SupLanAccountTarget): SupLanAccountIdentityStatus = try {
    if (legacyConflicts(context, target)) {
      SupLanAccountIdentityStatus.LEGACY_IDENTITY
    } else if (!prefs(context).contains(target.accountKey)) {
      if (SupLanReceiverIdentityStore.hasIdentity(context, target)) SupLanAccountIdentityStatus.STORAGE_ERROR
      else SupLanAccountIdentityStatus.MISSING
    } else {
      val bytes = read(context, target) ?: error("Missing encrypted identity")
      bytes.fill(0)
      SupLanAccountIdentityStatus.READY
    }
  } catch (_: Exception) {
    SupLanAccountIdentityStatus.STORAGE_ERROR
  }

  private fun prefs(context: Context) =
    context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

  /** Old migrated credentials require review instead of first-registration. */
  private fun legacyConflicts(context: Context, target: SupLanAccountTarget): Boolean {
    val legacy = context.applicationContext.getSharedPreferences("supla_device_config", Context.MODE_PRIVATE)
    if (legacy.getString("guid", "").isNullOrBlank() && legacy.getString("authKey", "").isNullOrBlank()) return false
    val host = legacy.getString("host", "").orEmpty().trim()
    val port = legacy.getInt("port", 2016)
    val email = legacy.getString("email", "").orEmpty()
    val old = SupLanAccountTarget.parse(target.profileId, true, email, "$host:$port")
    // Incomplete legacy state must not silently become a new device.
    return old == null || old.accountKey == target.accountKey
  }

  private fun key(create: Boolean): SecretKey {
    val store = KeyStore.getInstance(KEYSTORE).apply { load(null) }
    val existing = store.getKey(KEY_ALIAS, null)
    if (existing != null) return existing as? SecretKey ?: error("Invalid identity key")
    check(create) { "Identity key unavailable" }
    return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE).run {
      init(KeyGenParameterSpec.Builder(KEY_ALIAS,
        KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
        .build())
      generateKey()
    }
  }

  private fun read(context: Context, target: SupLanAccountTarget): ByteArray? {
    val encoded = prefs(context).getString(target.accountKey, null) ?: return null
    val parts = encoded.split(':')
    require(parts.size == 2)
    val cipher = Cipher.getInstance(TRANSFORMATION)
    cipher.init(Cipher.DECRYPT_MODE, key(false),
      GCMParameterSpec(128, Base64.decode(parts[0], Base64.NO_WRAP)))
    cipher.updateAAD(target.accountKey.toByteArray(Charsets.US_ASCII))
    val plain = cipher.doFinal(Base64.decode(parts[1], Base64.NO_WRAP))
    if (plain.size != 2 * SECRET_SIZE || (0 until SECRET_SIZE).all { plain[it] == 0.toByte() } ||
      (SECRET_SIZE until SECRET_SIZE * 2).all { plain[it] == 0.toByte() }) {
      plain.fill(0)
      error("Invalid stored identity")
    }
    return plain
  }

  private fun create(context: Context, target: SupLanAccountTarget) {
    check(!prefs(context).contains(target.accountKey))
    val plain = ByteArray(SECRET_SIZE * 2)
    do { random.nextBytes(plain) } while ((0 until SECRET_SIZE).all { plain[it] == 0.toByte() } ||
      (SECRET_SIZE until SECRET_SIZE * 2).all { plain[it] == 0.toByte() })
    try {
      val cipher = Cipher.getInstance(TRANSFORMATION)
      cipher.init(Cipher.ENCRYPT_MODE, key(true))
      cipher.updateAAD(target.accountKey.toByteArray(Charsets.US_ASCII))
      val encrypted = cipher.doFinal(plain)
      val encoded = Base64.encodeToString(cipher.iv, Base64.NO_WRAP) + ":" +
        Base64.encodeToString(encrypted, Base64.NO_WRAP)
      // One synchronous, atomic preference write; no registration until this succeeds.
      check(prefs(context).edit().putString(target.accountKey, encoded).commit())
    } finally { plain.fill(0) }
  }
}
