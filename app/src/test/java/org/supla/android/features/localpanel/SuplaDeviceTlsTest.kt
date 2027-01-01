package org.supla.android.features.localpanel

import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import javax.net.ssl.SSLSocket
import javax.security.auth.x500.X500Principal
import org.junit.Assert.*
import org.junit.Test

class SuplaDeviceTlsTest {
  @Test fun onlyOfficialDnsNamesUseTheBundledCa() {
    assertTrue(SuplaDeviceTls.isOfficialCloudHost("svr1.supla.org"))
    assertTrue(SuplaDeviceTls.isOfficialCloudHost("SUPLA.ORG"))
    assertTrue(SuplaDeviceTls.isOfficialCloudHost("SVR1.SUPLA.ORG."))
    assertFalse(SuplaDeviceTls.isOfficialCloudHost("notsupla.org"))
    assertFalse(SuplaDeviceTls.isOfficialCloudHost("supla.org.example.com"))
    assertFalse(SuplaDeviceTls.isOfficialCloudHost("192.168.1.1"))
  }

  @Test fun nonOfficialServerUsesPlatformTrustWithoutReadingBundledCa() {
    val factory = SuplaDeviceTls.socketFactory("server.example.org") {
      throw IOException("Official CA must not be accessed")
    }
    (factory.createSocket() as SSLSocket).use { socket ->
      assertFalse(SuplaDeviceTls.allowsLegacyCloudName("server.example.org", 2016))
      try {
        SuplaDeviceTls.handshake(socket, "server.example.org", 2016)
        fail("Unconnected socket should not complete handshake")
      } catch (_: IOException) {
        assertEquals("HTTPS", socket.sslParameters.endpointIdentificationAlgorithm)
      }
    }
  }

  @Test fun officialCloudUsesExistingUpstreamCa() {
    val certificate = listOf(
      File("src/main/assets/supla_org_cert.crt"),
      File("app/src/main/assets/supla_org_cert.crt")
    ).first { it.isFile }
    val factory = SuplaDeviceTls.socketFactory("svr1.supla.org") { certificate.inputStream() }
    (factory.createSocket() as SSLSocket).use {
      assertTrue(SuplaDeviceTls.allowsLegacyCloudName("svr1.supla.org", 2016))
    }
  }

  @Test(expected = java.security.cert.CertificateException::class)
  fun corruptOfficialCaFailsClosed() {
    SuplaDeviceTls.socketFactory("svr1.supla.org") {
      ByteArrayInputStream(byteArrayOf(1, 2, 3))
    }
  }

  @Test fun legacyCnOnlyRequiresExactHostAndOfficialPort() {
    val subject = X500Principal("CN=svr57.supla.org,OU=Public Cloud Services,O=SUPLA.ORG,C=PL")
    fun matches(host: String, port: Int) =
      SuplaDeviceTls.matchesLegacyCloudName(host, port, subject, null)
    assertTrue(matches("svr57.supla.org", 2016))
    assertTrue(matches("SVR57.SUPLA.ORG.", 2016))
    assertFalse(matches("svr58.supla.org", 2016))
    assertFalse(matches("svr57.supla.org", 443))
    assertFalse(matches("svr57.supla.org.example.com", 2016))
    assertFalse(matches("192.168.1.1", 2016))
  }

  @Test fun betaCloudAllowsOnlyExactCnAndPort() {
    val subject = X500Principal("CN=beta-cloud.supla.org,OU=Public Cloud Services,O=SUPLA.ORG,C=PL")
    assertTrue(SuplaDeviceTls.isOfficialCloudHost("beta-cloud.supla.org"))
    assertTrue(SuplaDeviceTls.allowsLegacyCloudName("beta-cloud.supla.org", 2016))
    assertTrue(SuplaDeviceTls.matchesLegacyCloudName("BETA-CLOUD.SUPLA.ORG.", 2016, subject, null))
    assertFalse(SuplaDeviceTls.allowsLegacyCloudName("beta-cloud.supla.org", 443))
    assertFalse(SuplaDeviceTls.allowsLegacyCloudName("beta-cloud.supla.org.example.com", 2016))
    assertFalse(SuplaDeviceTls.allowsLegacyCloudName("foo.supla.org", 2016))
    assertFalse(SuplaDeviceTls.matchesLegacyCloudName("beta-cloud.supla.org", 2016,
      X500Principal("CN=svr57.supla.org"), null))
    assertFalse(SuplaDeviceTls.matchesLegacyCloudName("beta-cloud.supla.org", 2016,
      X500Principal("CN=*.supla.org"), null))
    assertFalse(SuplaDeviceTls.matchesLegacyCloudName("beta-cloud.supla.org", 2016,
      subject, listOf(listOf(2, "wrong.supla.org"))))
    assertTrue(SuplaDeviceTls.matchesLegacyCloudName("beta-cloud.supla.org", 2016,
      subject, listOf(listOf(2, "beta-cloud.supla.org"))))
  }

  @Test fun dnsSanTakesPrecedenceOverCommonName() {
    val subject = X500Principal("CN=svr57.supla.org,O=SUPLA.ORG")
    fun matches(vararg san: List<*>) =
      SuplaDeviceTls.matchesLegacyCloudName("svr57.supla.org", 2016, subject, san.toList())
    assertTrue(matches(listOf(2, "svr57.supla.org")))
    assertTrue(matches(listOf(2, "*.supla.org")))
    assertFalse(matches(listOf(2, "svr58.supla.org")))
    assertFalse(matches(listOf(2, "*.example.org")))
    assertFalse(matches(listOf(2, 123)))
    assertTrue(matches(listOf(1, "supla@supla.org")))
  }

  @Test fun malformedOrAmbiguousCommonNamesAreRejected() {
    fun matches(dn: String) = SuplaDeviceTls.matchesLegacyCloudName(
      "svr57.supla.org", 2016, X500Principal(dn), null)
    assertFalse(matches("CN=*.supla.org,O=SUPLA.ORG"))
    assertFalse(matches("CN=svr57.supla.org,CN=svr58.supla.org"))
    assertFalse(matches("O=example\\,CN=svr57.supla.org"))
    assertFalse(matches("O=example\\+CN=svr57.supla.org"))
  }
}
