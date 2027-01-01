package org.supla.android.features.supwall

// SPDX-License-Identifier: GPL-2.0-or-later

import android.content.Context
import android.os.SystemClock
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import javax.net.ssl.SSLSocket
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.supla.android.BuildConfig
import org.supla.android.features.localpanel.SuplaDeviceTls

internal enum class SupLanReceiverPhase { IDLE, CONNECTING, REGISTERING, SYNCING, ONLINE, ERROR }

internal data class SupLanReceiverState(
  val phase: SupLanReceiverPhase = SupLanReceiverPhase.IDLE,
  val target: SupLanAccountTarget? = null,
  val deviceId: Int? = null,
  val error: String? = null
) {
  val running: Boolean get() = phase in setOf(
    SupLanReceiverPhase.CONNECTING, SupLanReceiverPhase.REGISTERING,
    SupLanReceiverPhase.SYNCING, SupLanReceiverPhase.ONLINE)
}

/** Test-only zero-channel receiver. No automatic registration, retry, peer access or control. */
internal object SupLanReceiverController {
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private val mutableState = MutableStateFlow(SupLanReceiverState())
  val state = mutableState.asStateFlow()
  private var generation = 0L
  private var job: Job? = null
  private var socket: Socket? = null

  @Synchronized
  fun connect(context: Context, target: SupLanAccountTarget, userApproved: Boolean) {
    require(userApproved && BuildConfig.BUILD_TYPE == "internaltest")
    if (!SupLanDiscovery.state.value.enabled || mutableState.value.running) return
    generation++
    val id = generation
    mutableState.value = SupLanReceiverState(SupLanReceiverPhase.CONNECTING, target)
    job = scope.launch { run(context.applicationContext, target, id) }
  }

  @Synchronized
  fun stop() {
    generation++
    job?.cancel()
    job = null
    closeSocket()
    mutableState.value = SupLanReceiverState()
  }

  private fun closeSocket() {
    runCatching { socket?.close() }
    socket = null
  }

  @Synchronized
  private fun attach(id: Long, newSocket: Socket) {
    if (id != generation) {
      runCatching { newSocket.close() }
      throw CancellationException("Receiver stopped")
    }
    socket = newSocket
  }

  @Synchronized
  private fun update(id: Long, phase: SupLanReceiverPhase, deviceId: Int? = null) {
    if (id != generation) throw CancellationException("Receiver stopped")
    mutableState.value = mutableState.value.copy(phase = phase,
      deviceId = deviceId ?: mutableState.value.deviceId)
  }

  @Synchronized
  private fun abortIfCurrent(id: Long, reason: String) {
    if (id != generation) return
    generation++
    job?.cancel()
    job = null
    closeSocket()
    mutableState.value = mutableState.value.copy(phase = SupLanReceiverPhase.ERROR, error = reason)
  }

  private suspend fun allowed(context: Context, target: SupLanAccountTarget): Boolean =
    SupLanDiscovery.state.value.enabled && SupLanAccountIdentityStore.isActive(context, target)

  private suspend fun requireActive(context: Context, target: SupLanAccountTarget) {
    if (!allowed(context, target)) throw IOException("Zmieniono konto lub wyłączono SupLAN")
  }

  private suspend fun run(context: Context, target: SupLanAccountTarget, id: Long) {
    try {
      coroutineScope {
        val watcher = launch {
          while (isActive) {
            delay(1000)
            val valid = try { allowed(context, target) } catch (e: CancellationException) { throw e }
            catch (_: Exception) { false }
            if (!valid) {
              abortIfCurrent(id, "Zmieniono konto lub wyłączono SupLAN")
              break
            }
          }
        }
        try {
          session(context, target, id)
        } finally { watcher.cancel() }
      }
    } catch (e: CancellationException) {
      // Explicit stop/change of profile already fences off this session.
      throw e
    } catch (_: Exception) {
      val message = when (mutableState.value.phase) {
        SupLanReceiverPhase.CONNECTING -> "Nie udało się połączyć z serwerem (TLS, protokół lub tożsamość)"
        SupLanReceiverPhase.REGISTERING -> "Rejestracja odrzucona lub przerwana. Sprawdź rejestrację urządzeń w Cloud."
        SupLanReceiverPhase.SYNCING -> "Nie ukończono synchronizacji odbiornika"
        SupLanReceiverPhase.ONLINE -> "Utracono połączenie z serwerem"
        else -> "Nie udało się połączyć odbiornika"
      }
      abortIfCurrent(id, message)
    } finally {
      synchronized(this) {
        if (id == generation) {
          closeSocket()
          job = null
        }
      }
    }
  }

  private suspend fun session(context: Context, target: SupLanAccountTarget, id: Long) {
    requireActive(context, target)
    val status = SupLanAccountIdentityStore.prepare(context, target, userApproved = true)
    check(status == SupLanAccountIdentityStatus.READY)
    val credentials = SupLanAccountIdentityStore.credentialsForActive(context, target)
      ?: throw IOException("Brak zapisanej tożsamości")
    try {
      SupLanReceiverIdentityStore.verifyGuid(context, target, credentials.guid)
      val factory = SuplaDeviceTls.socketFactory(target.host) { context.assets.open("supla_org_cert.crt") }
      Socket().use { tcp ->
        attach(id, tcp)
        tcp.connect(InetSocketAddress(target.host, target.port), 10000)
        (factory.createSocket(tcp, target.host, target.port, true) as SSLSocket).use { tls ->
          attach(id, tls)
          tls.soTimeout = 10000
          SuplaDeviceTls.handshake(tls, target.host, target.port)
          val input = DataInputStream(tls.inputStream)
          val output = DataOutputStream(tls.outputStream)
          fun send(requestId: Int, call: Int, data: ByteArray) =
            SupLanSrpc.write(output, SupLanSrpcFrame(SupLanServerIdentityWire.PROTOCOL_VERSION, requestId, call, data))
          send(1, SupLanSrpc.GET_VERSION, ByteArray(0))
          check(SupLanSrpc.serverVersion(SupLanSrpc.read(input)).supportsSupLan)
          requireActive(context, target)
          update(id, SupLanReceiverPhase.REGISTERING)
          val registration = SupLanDeviceRegistrationExchange(input, output, requestId = 2)
            .receiver(credentials, BuildConfig.VERSION_NAME, userApproved = true)
          update(id, SupLanReceiverPhase.SYNCING)
          requireActive(context, target)
          val saved = SupLanReceiverIdentityStore.persist(context, target, credentials.guid, registration.identity)
          send(3, SupLanServerIdentityWire.CALL_IDENTITIES_RESULT, SupLanReceiverWire.identityAck(saved.rootEpoch))
          update(id, SupLanReceiverPhase.SYNCING, saved.deviceId)
          val syncDeadline = SystemClock.elapsedRealtime() + 20000L
          val pingInterval = (registration.activityTimeoutSeconds.coerceIn(2, 255) * 500L).coerceIn(1000L, 30000L)
          var nextPing = SystemClock.elapsedRealtime() + pingInterval
          var pingSent: Long? = null
          var requestId = 4
          var synced = false
          while (true) {
            requireActive(context, target)
            val now = SystemClock.elapsedRealtime()
            if (!synced && now >= syncDeadline) throw IOException("Sync timeout")
            if (pingSent?.let { now - it >= maxOf(5000L, pingInterval * 2) } == true)
              throw IOException("Ping timeout")
            if (now >= nextPing && pingSent == null) {
              send(requestId++, SupLanSrpc.PING_SERVER, SupLanReceiverWire.ping(System.currentTimeMillis()))
              pingSent = now
              nextPing = now + pingInterval
            }
            val frame = poll(tls, input) ?: continue
            if (frame.version < SupLanServerIdentityWire.PROTOCOL_VERSION) throw IOException("Invalid protocol")
            when (frame.call) {
              SupLanSrpc.DEVICE_SYNC_DONE -> {
                check(frame.data.isEmpty())
                if (!synced) {
                  synced = true
                  update(id, SupLanReceiverPhase.ONLINE, saved.deviceId)
                }
              }
              SupLanSrpc.PING_SERVER_RESULT -> pingSent = null
              // No ACL or peer provisioning implemented yet. Never accept or ACK it.
              else -> throw IOException("Unsupported receiver call")
            }
          }
        }
      }
    } finally {
      credentials.guid.fill(0)
      credentials.authKey.fill(0)
    }
  }

  private fun poll(socket: SSLSocket, input: DataInputStream): SupLanSrpcFrame? {
    socket.soTimeout = 1000
    val first = try { input.readUnsignedByte() } catch (_: SocketTimeoutException) { return null }
    // A timeout inside a partially read frame invalidates the connection.
    socket.soTimeout = 10000
    return SupLanSrpc.readAfterFirstByte(input, first)
  }
}
