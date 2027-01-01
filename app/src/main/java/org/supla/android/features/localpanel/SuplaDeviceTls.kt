package org.supla.android.features.localpanel

import java.io.InputStream
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLPeerUnverifiedException
import javax.security.auth.x500.X500Principal
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManagerFactory

/** Device-side SRPC TLS. The official SUPLA service uses its own CA, already
 * shipped by the upstream Android app. Using it avoids relying on the tablet's
 * possibly stale CA store; hostname checking is required for every server.
 */
internal object SuplaDeviceTls {
  fun isOfficialCloudHost(host: String): Boolean {
    val name = host.trim().trimEnd('.')
    return name.equals("supla.org", ignoreCase = true) || name.endsWith(".supla.org", ignoreCase = true)
  }

  fun socketFactory(host: String, openOfficialCa: () -> InputStream): SSLSocketFactory {
    // Self-hosted public-CA services keep normal platform trust. Never accept
    // unknown certificates, including at the user's request to reconnect.
    if (!isOfficialCloudHost(host)) return SSLSocketFactory.getDefault() as SSLSocketFactory

    val ca = openOfficialCa().use {
      CertificateFactory.getInstance("X.509").generateCertificate(it) as X509Certificate
    }
    check(ca.basicConstraints >= 0) { "Certyfikat SUPLA nie jest certyfikatem CA" }
    ca.checkValidity()
    val trustStore = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
      load(null, null)
      setCertificateEntry("SUPLA.ORG CA", ca)
    }
    val trustManagers = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
      init(trustStore)
    }
    return SSLContext.getInstance("TLS").apply {
      init(null, trustManagers.trustManagers, null)
    }.socketFactory
  }

  // Only the explicitly known public/beta Cloud SRPC endpoints may use
  // a CA-validated legacy CN. Never apply this to another host or port.
  fun allowsLegacyCloudName(host: String, port: Int): Boolean {
    if (port != 2016) return false
    val name = host.trim().trimEnd('.')
    return name.equals("beta-cloud.supla.org", ignoreCase = true) ||
      Regex("svr[0-9]+\\.supla\\.org", RegexOption.IGNORE_CASE).matches(name)
  }

  private fun commonNames(subject: X500Principal): List<String> {
    // RFC2253 safely escapes commas and plus signs inside attribute values.
    // Split only at genuine separators; never accept an embedded "CN=" string.
    // These SUPLA hostnames contain no escaped characters, so require a
    // literal match and reject ambiguous subjects with more than one CN.
    val dn = subject.getName(X500Principal.RFC2253)
    val attributes = mutableListOf<String>()
    var start = 0
    var escaped = false
    for (i in dn.indices) {
      val c = dn[i]
      when {
        escaped -> escaped = false
        c == '\\' -> escaped = true
        c == ',' || c == '+' -> {
          attributes.add(dn.substring(start, i))
          start = i + 1
        }
      }
    }
    attributes.add(dn.substring(start))
    return attributes.filter { it.startsWith("CN=", ignoreCase = true) }.map { it.substring(3) }
  }

  fun matchesLegacyCloudName(host: String, port: Int, subject: X500Principal,
    alternativeNames: Collection<List<*>>?): Boolean {
    if (!allowsLegacyCloudName(host, port)) return false
    val expected = host.trim().trimEnd('.')
    // A DNS SAN takes precedence over CN, even if it is malformed or
    // conflicting. Only fallback to a unique exact CN with no DNS SAN.
    val dnsNames = alternativeNames.orEmpty().filter { it.firstOrNull() == 2 }
    if (dnsNames.isNotEmpty()) return dnsNames.any { entry ->
      val dnsName = entry.getOrNull(1) as? String
      dnsName.equals(expected, ignoreCase = true) || dnsName.equals("*.supla.org", ignoreCase = true)
    }
    val names = commonNames(subject)
    return names.size == 1 && names[0].equals(expected, ignoreCase = true)
  }

  /** Complete both chain validation and server-name authentication before
   * returning to the registration code. Only socketFactory's restricted
   * SUPLA CA trust store is used for the numbered and beta official hosts.
   *
   * Android's HTTPS verifier rejects valid legacy CN-only SRPC certificates.
   * For that service only, do the narrower DNS SAN / exact CN identity check
   * explicitly AFTER the CA-validated handshake and BEFORE any SRPC payload.
   */
  fun handshake(socket: SSLSocket, host: String, port: Int) {
    val legacy = allowsLegacyCloudName(host, port)
    val parameters = socket.sslParameters
    // Standard DNS/IP verification for all other servers and ports.
    parameters.endpointIdentificationAlgorithm = if (legacy) null else "HTTPS"
    socket.sslParameters = parameters
    socket.startHandshake()
    if (legacy) {
      val leaf = socket.session.peerCertificates.firstOrNull() as? X509Certificate
        ?: throw SSLPeerUnverifiedException("Brak certyfikatu serwera SUPLA")
      leaf.checkValidity()
      if (!matchesLegacyCloudName(host, port, leaf.subjectX500Principal, leaf.subjectAlternativeNames))
        throw SSLPeerUnverifiedException("Certyfikat SUPLA nie odpowiada nazwie serwera $host")
    }
  }
}
