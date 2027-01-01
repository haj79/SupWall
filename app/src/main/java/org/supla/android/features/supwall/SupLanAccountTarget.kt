package org.supla.android.features.supwall

// SPDX-License-Identifier: GPL-2.0-or-later

import java.net.URI
import java.security.MessageDigest
import java.util.Locale

/** Account identity is independent of the app client's GUID and local profile row. */
internal data class SupLanAccountTarget private constructor(
  val profileId: Long,
  val host: String,
  val port: Int,
  val email: String
) {
  // Re-adding the same account must recover the same I/O identity, not allocate
  // a new identity because Room assigned a new local profile ID.
  val accountKey: String
    get() = MessageDigest.getInstance("SHA-256")
      .digest("$host\u0000$port\u0000${email.lowercase(Locale.ROOT)}".toByteArray(Charsets.UTF_8))
      .joinToString("") { "%02x".format(Locale.ROOT, it.toInt() and 0xFF) }

  /** The exact selected profile must still be active before registration. */
  fun matchesActive(other: SupLanAccountTarget?): Boolean =
    other != null && profileId == other.profileId && accountKey == other.accountKey

  companion object {
    fun parse(profileId: Long, emailAuth: Boolean, email: String, server: String): SupLanAccountTarget? =
      runCatching {
        require(profileId > 0 && emailAuth)
        val address = email.trim()
        require(address.contains('@') && address.toByteArray(Charsets.UTF_8).size < 256 &&
          address.none { it.isISOControl() })
        val endpoint = URI("tls://" + server.trim())
        require(endpoint.userInfo == null && endpoint.rawPath.isNullOrEmpty() &&
          endpoint.rawQuery == null && endpoint.rawFragment == null)
        val host = requireNotNull(endpoint.host).lowercase(Locale.ROOT).removeSuffix(".")
        require(host.isNotBlank() && host.toByteArray(Charsets.UTF_8).size < 65)
        val port = if (endpoint.port == -1) 2016 else endpoint.port
        require(port in 1..65535)
        SupLanAccountTarget(profileId, host, port, address)
      }.getOrNull()
  }
}
