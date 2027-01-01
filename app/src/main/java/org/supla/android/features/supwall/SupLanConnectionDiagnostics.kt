package org.supla.android.features.supwall

// SPDX-License-Identifier: GPL-2.0-or-later

import java.io.EOFException
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.cert.CertPathValidatorException
import java.security.cert.CertificateException
import java.security.cert.CertificateExpiredException
import java.security.cert.CertificateNotYetValidException
import javax.net.ssl.SSLException
import javax.net.ssl.SSLPeerUnverifiedException
import kotlinx.coroutines.CancellationException

internal enum class SupLanConnectionStage(val label: String) {
  IDENTITY("Tożsamość"), TCP("Połączenie TCP"), TLS("TLS"), VERSION("Protokół SRPC"),
  REGISTER("Rejestracja"), SYNC("Synchronizacja"), ONLINE("Połączenie SupLAN")
}

internal class SupLanConnectionFailure(
  val stage: SupLanConnectionStage, cause: Exception
) : IOException(stage.label, cause)

internal class SupLanRegistrationRejected(val code: Int) : IOException("Rejestracja odrzucona")

internal inline fun <T> supLanStage(stage: SupLanConnectionStage, block: () -> T): T = try {
  block()
} catch (e: CancellationException) {
  throw e
} catch (e: SupLanConnectionFailure) {
  throw e
} catch (e: Exception) {
  throw SupLanConnectionFailure(stage, e)
}

/** Fixed diagnostic messages; never print exception payloads, GUIDs or keys. */
internal object SupLanConnectionDiagnostics {
  fun describe(error: Exception, fallback: SupLanConnectionStage): String {
    val causes = generateSequence<Throwable>(error) { it.cause }.take(12).toList()
    val stage = causes.filterIsInstance<SupLanConnectionFailure>().firstOrNull()?.stage ?: fallback
    val rejected = causes.filterIsInstance<SupLanRegistrationRejected>().firstOrNull()
    val detail = when {
      rejected != null -> "serwer odrzucił rejestrację (kod ${rejected.code})"
      causes.any { it is UnknownHostException } -> "nie można rozpoznać adresu serwera (DNS)"
      causes.any { it is NoRouteToHostException } -> "brak trasy do serwera"
      causes.any { it is ConnectException } -> "odmowa lub błąd połączenia TCP"
      causes.any { it is CertificateExpiredException } -> "certyfikat wygasł"
      causes.any { it is CertificateNotYetValidException } -> "certyfikat jeszcze nieważny; sprawdź datę tabletu"
      causes.any { it is SSLPeerUnverifiedException } -> "certyfikat nie odpowiada nazwie serwera lub brak certyfikatu"
      causes.any { it is CertPathValidatorException || it is CertificateException } -> "błąd łańcucha certyfikatu"
      causes.any { it is SSLException } -> "negocjacja TLS odrzucona"
      causes.any { it is SocketTimeoutException } -> "przekroczony czas oczekiwania"
      causes.any { it is EOFException } -> "serwer zamknął połączenie"
      stage == SupLanConnectionStage.IDENTITY -> "nie można użyć zapisanej tożsamości"
      stage == SupLanConnectionStage.VERSION -> "nieprawidłowa odpowiedź lub brak obsługi protokołu 30"
      stage == SupLanConnectionStage.REGISTER -> "rejestracja przerwana; sprawdź konto i rejestrację urządzeń w Cloud"
      stage == SupLanConnectionStage.SYNC -> "nie ukończono synchronizacji odbiornika"
      stage == SupLanConnectionStage.ONLINE -> "utracono połączenie lub nieobsługiwana odpowiedź serwera"
      else -> "połączenie nieudane"
    }
    return "${stage.label}: $detail"
  }
}
