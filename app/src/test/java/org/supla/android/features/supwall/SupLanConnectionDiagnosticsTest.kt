package org.supla.android.features.supwall

import java.io.EOFException
import java.net.UnknownHostException
import java.security.cert.CertPathValidatorException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import org.junit.Assert.*
import org.junit.Test

class SupLanConnectionDiagnosticsTest {
  @Test fun distinguishesTlsChainFromNameAndProtocol() {
    val chain = SSLHandshakeException("private detail").apply { initCause(CertPathValidatorException("private detail")) }
    assertEquals("TLS: błąd łańcucha certyfikatu",
      SupLanConnectionDiagnostics.describe(SupLanConnectionFailure(SupLanConnectionStage.TLS, chain), SupLanConnectionStage.TCP))
    assertEquals("TLS: certyfikat nie odpowiada nazwie serwera lub brak certyfikatu",
      SupLanConnectionDiagnostics.describe(SSLPeerUnverifiedException("private detail"), SupLanConnectionStage.TLS))
    assertEquals("Protokół SRPC: serwer zamknął połączenie",
      SupLanConnectionDiagnostics.describe(EOFException(), SupLanConnectionStage.VERSION))
  }

  @Test fun reportsDnsAndRegistrationWithoutExceptionPayload() {
    assertEquals("Połączenie TCP: nie można rozpoznać adresu serwera (DNS)",
      SupLanConnectionDiagnostics.describe(UnknownHostException("private detail"), SupLanConnectionStage.TCP))
    assertEquals("Rejestracja: serwer odrzucił rejestrację (kod 5)",
      SupLanConnectionDiagnostics.describe(SupLanRegistrationRejected(5), SupLanConnectionStage.REGISTER))
  }
}
