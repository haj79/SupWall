package org.supla.android.features.supwall

// SPDX-License-Identifier: GPL-2.0-or-later

import android.content.Context
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import javax.net.ssl.SSLSocket
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.supla.android.data.source.ProfileRepository
import org.supla.android.features.localpanel.SuplaDeviceTls

@EntryPoint
@InstallIn(SingletonComponent::class)
interface SupLanProfileEntryPoint {
  fun profileRepository(): ProfileRepository
}

internal object SupLanServerCheck {
  /** GET_VERSION only: never send credentials, REGISTER_DEVICE, or ENSURE. */
  suspend fun activeProfile(context: Context): SupLanSrpc.ServerVersion? = withContext(Dispatchers.IO) {
    val app = context.applicationContext
    val profile = EntryPointAccessors.fromApplication(app, SupLanProfileEntryPoint::class.java)
      .profileRepository().findActiveProfileKtx() ?: return@withContext null
    val raw = profile.serverForCurrentAuthMethod.trim()
    if (raw.isEmpty()) return@withContext null
    val endpoint = URI("tls://" + raw)
    require(endpoint.userInfo == null && endpoint.rawPath.isNullOrEmpty() &&
      endpoint.rawQuery == null && endpoint.rawFragment == null)
    val host = endpoint.host ?: throw IllegalArgumentException("Niepoprawny adres serwera")
    val port = if (endpoint.port == -1) 2016 else endpoint.port
    require(port in 1..65535)
    val factory = supLanStage(SupLanConnectionStage.TLS) {
      SuplaDeviceTls.socketFactory(host) { app.assets.open("supla_org_cert.crt") }
    }
    Socket().use { tcp ->
      supLanStage(SupLanConnectionStage.TCP) { tcp.connect(InetSocketAddress(host, port), 10000) }
      val ssl = supLanStage(SupLanConnectionStage.TLS) {
        factory.createSocket(tcp, host, port, true) as SSLSocket
      }
      ssl.use { tls ->
        tls.soTimeout = 10000
        supLanStage(SupLanConnectionStage.TLS) { SuplaDeviceTls.handshake(tls, host, port) }
        supLanStage(SupLanConnectionStage.VERSION) {
          SupLanSrpc.write(DataOutputStream(tls.outputStream), SupLanSrpcFrame(
            SupLanServerIdentityWire.PROTOCOL_VERSION, 1, SupLanSrpc.GET_VERSION, ByteArray(0)))
          SupLanSrpc.serverVersion(SupLanSrpc.read(DataInputStream(tls.inputStream)))
        }
      }
    }
  }
}
