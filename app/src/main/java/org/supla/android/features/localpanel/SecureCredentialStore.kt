package org.supla.android.features.localpanel

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Stores small username/password pairs encrypted with an AES key that lives
 * in Android Keystore. The ciphertext/IV may be kept in SharedPreferences;
 * the encryption key is not stored there and cannot be exported by the app.
 */
object SecureCredentialStore {
  private const val TAG = "SecureCredentialStore"
  private const val KEYSTORE = "AndroidKeyStore"
  private const val PREFS = "local_panel_secure_credentials"
  private const val KEY_ALIAS = "supla_local_panel_credentials_v1"
  private const val TRANSFORMATION = "AES/GCM/NoPadding"

  data class Credentials(val username: String, val password: String)

  fun write(context: Context, namespace: String, username: String, password: String): Boolean {
    return runCatching {
      val plain = encodePair(username, password).toByteArray(Charsets.UTF_8)
      val cipher = Cipher.getInstance(TRANSFORMATION)
      cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
      val encrypted = cipher.doFinal(plain)

      context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        .edit()
        .putString("${namespace}_iv", Base64.encodeToString(cipher.iv, Base64.NO_WRAP))
        .putString("${namespace}_data", Base64.encodeToString(encrypted, Base64.NO_WRAP))
        .apply()
      true
    }.getOrElse {
      Log.e(TAG, "Unable to save secure credentials for $namespace", it)
      false
    }
  }

  fun read(context: Context, namespace: String): Credentials? {
    return runCatching {
      val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
      val ivText = prefs.getString("${namespace}_iv", null) ?: return null
      val dataText = prefs.getString("${namespace}_data", null) ?: return null

      val cipher = Cipher.getInstance(TRANSFORMATION)
      cipher.init(
        Cipher.DECRYPT_MODE,
        getOrCreateKey(),
        GCMParameterSpec(128, Base64.decode(ivText, Base64.NO_WRAP))
      )
      val plain = cipher.doFinal(Base64.decode(dataText, Base64.NO_WRAP))
        .toString(Charsets.UTF_8)
      decodePair(plain)
    }.getOrElse {
      Log.e(TAG, "Unable to read secure credentials for $namespace", it)
      null
    }
  }

  fun delete(context: Context, namespace: String) {
    context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
      .edit()
      .remove("${namespace}_iv")
      .remove("${namespace}_data")
      .apply()
  }

  private fun getOrCreateKey(): SecretKey {
    val keyStore = KeyStore.getInstance(KEYSTORE).apply { load(null) }
    (keyStore.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }

    return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE).run {
      init(
        KeyGenParameterSpec.Builder(
          KEY_ALIAS,
          KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
          .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
          .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
          .build()
      )
      generateKey()
    }
  }

  private fun encodePair(username: String, password: String): String {
    val u = Base64.encodeToString(username.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
    val p = Base64.encodeToString(password.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
    return "$u\n$p"
  }

  private fun decodePair(value: String): Credentials {
    val parts = value.split('\n', limit = 2)
    val username = String(Base64.decode(parts.getOrElse(0) { "" }, Base64.NO_WRAP), Charsets.UTF_8)
    val password = String(Base64.decode(parts.getOrElse(1) { "" }, Base64.NO_WRAP), Charsets.UTF_8)
    return Credentials(username, password)
  }
}
