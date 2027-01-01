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
import kotlinx.coroutines.rx3.await
import kotlinx.coroutines.withTimeoutOrNull
import org.supla.android.BuildConfig
import org.supla.android.features.localpanel.SuplaDeviceTls

internal enum class SupLanReceiverPhase { IDLE, CONNECTING, REGISTERING, SYNCING, ONLINE, ERROR }

internal data class SupLanReceiverState(
  val phase: SupLanReceiverPhase = SupLanReceiverPhase.IDLE,
  val target: SupLanAccountTarget? = null,
  val deviceId: Int? = null,
  val error: String? = null,
  val accessChannelId: Int? = null,
  val accessWaiting: Boolean = false,
  val accessMessage: String? = null,
  val provisionedChannels: Set<Int> = emptySet(),
  val controlChannels: Set<Int> = emptySet()
) {
  val running: Boolean get() = phase in setOf(
    SupLanReceiverPhase.CONNECTING, SupLanReceiverPhase.REGISTERING,
    SupLanReceiverPhase.SYNCING, SupLanReceiverPhase.ONLINE)
}

/** Test-only zero-channel receiver. Explicit READ/CONTROL access requests; no movement via Cloud. */
internal object SupLanReceiverController {
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private val mutableState = MutableStateFlow(SupLanReceiverState())
  val state = mutableState.asStateFlow()
  private var generation = 0L
  private var job: Job? = null
  private var socket: Socket? = null
  private data class AccessRequest(val channelId: Int, val permission: Int, val allowApproval: Boolean)
  private var queuedAccess: AccessRequest? = null

  @Synchronized
  fun connect(context: Context, target: SupLanAccountTarget, userApproved: Boolean) {
    require(userApproved && BuildConfig.BUILD_TYPE == "internaltest")
    if (!SupLanDiscovery.state.value.enabled || mutableState.value.running) return
    generation++
    queuedAccess = null
    val id = generation
    mutableState.value = SupLanReceiverState(SupLanReceiverPhase.CONNECTING, target)
    job = scope.launch { run(context.applicationContext, target, id) }
  }

  @Synchronized
  fun stop() {
    generation++
    queuedAccess = null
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
    mutableState.value = mutableState.value.copy(phase = SupLanReceiverPhase.ERROR, error = reason,
      accessWaiting = false, provisionedChannels = emptySet(), controlChannels = emptySet())
  }

  /** One request in flight: the server result has no ChannelId. */
  fun requestRead(target: SupLanAccountTarget, channelId: Int, allowApproval: Boolean) =
    requestAccess(target, channelId, SupLanAccessWire.READ, allowApproval)

  @Synchronized
  fun requestAccess(target: SupLanAccountTarget, channelId: Int, permission: Int, allowApproval: Boolean) {
    require(permission in listOf(SupLanAccessWire.READ, SupLanAccessWire.CONTROL))
    val current = mutableState.value
    if (channelId <= 0 || current.phase != SupLanReceiverPhase.ONLINE ||
      !target.matchesActive(current.target) || current.accessWaiting) return
    queuedAccess = AccessRequest(channelId, permission, allowApproval)
    mutableState.value = current.copy(accessChannelId = channelId, accessWaiting = true,
      accessMessage = "Wysyłanie wniosku ${if(permission == SupLanAccessWire.CONTROL) "CONTROL" else "READ"}…")
  }

  @Synchronized
  private fun takeAccess(id: Long): AccessRequest? {
    if (id != generation) throw CancellationException("Receiver stopped")
    return queuedAccess.also { queuedAccess = null }
  }

  @Synchronized
  private fun accessFinished(id: Long, message: String) {
    if (id != generation) throw CancellationException("Receiver stopped")
    mutableState.value = mutableState.value.copy(accessWaiting = false, accessMessage = message)
  }

  @Synchronized
  private fun publishPeers(id: Long, channels: Set<Int>, controls: Set<Int>) {
    if (id != generation) throw CancellationException("Receiver stopped")
    mutableState.value = mutableState.value.copy(provisionedChannels = channels, controlChannels = controls)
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
    } catch (e: Exception) {
      val stage = when (mutableState.value.phase) {
        SupLanReceiverPhase.CONNECTING -> SupLanConnectionStage.IDENTITY
        SupLanReceiverPhase.REGISTERING -> SupLanConnectionStage.REGISTER
        SupLanReceiverPhase.SYNCING -> SupLanConnectionStage.SYNC
        SupLanReceiverPhase.ONLINE -> SupLanConnectionStage.ONLINE
        else -> SupLanConnectionStage.TCP
      }
      abortIfCurrent(id, SupLanConnectionDiagnostics.describe(e, stage))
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
      supLanStage(SupLanConnectionStage.IDENTITY) {
        SupLanReceiverIdentityStore.verifyGuid(context, target, credentials.guid)
      }
      val factory = supLanStage(SupLanConnectionStage.TLS) {
        SuplaDeviceTls.socketFactory(target.host) { context.assets.open("supla_org_cert.crt") }
      }
      Socket().use { tcp ->
        attach(id, tcp)
        supLanStage(SupLanConnectionStage.TCP) {
          tcp.connect(InetSocketAddress(target.host, target.port), 10000)
        }
        val ssl = supLanStage(SupLanConnectionStage.TLS) {
          factory.createSocket(tcp, target.host, target.port, true) as SSLSocket
        }
        ssl.use { tls ->
          attach(id, tls)
          tls.soTimeout = 10000
          supLanStage(SupLanConnectionStage.TLS) { SuplaDeviceTls.handshake(tls, target.host, target.port) }
          val input = DataInputStream(tls.inputStream)
          val output = DataOutputStream(tls.outputStream)
          fun send(requestId: Int, call: Int, data: ByteArray) =
            SupLanSrpc.write(output, SupLanSrpcFrame(SupLanServerIdentityWire.PROTOCOL_VERSION, requestId, call, data))
          supLanStage(SupLanConnectionStage.VERSION) {
            send(1, SupLanSrpc.GET_VERSION, ByteArray(0))
            check(SupLanSrpc.serverVersion(SupLanSrpc.read(input)).supportsSupLan)
          }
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
          var accessSent: Long? = null
          var accessPermission = SupLanAccessWire.READ
          val controlBySource = mutableMapOf<Int, Set<Int>>()
          val readBySource = mutableMapOf<Int, Set<Int>>()
          while (true) {
            requireActive(context, target)
            if (synced && accessSent == null) {
              val requested = takeAccess(id)
              if (requested != null) {
                val exists = withTimeoutOrNull(5000) {
                  supWallChannelEntryPoint(context).channelRepository().findObservableList(target.profileId)
                    .firstOrError().await().any { it.remoteId == requested.channelId && it.profileId == target.profileId &&
                      (requested.permission == SupLanAccessWire.READ || it.function.value in setOf(110, 910)) }
                }
                requireActive(context, target)
                if (exists != true) accessFinished(id, "Wybrany kanał nie należy do aktywnego konta")
                else {
                  send(requestId++, SupLanAccessWire.ENSURE,
                    SupLanAccessWire.ensureAccess(requested.channelId, requested.permission, requested.allowApproval))
                  accessPermission = requested.permission
                  accessSent = SystemClock.elapsedRealtime()
                }
              }
            }
            val now = SystemClock.elapsedRealtime()
            if (accessSent?.let { now - it >= 20000L } == true)
              throw IOException("Access response timeout")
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
              SupLanAccessWire.ENSURE_RESULT -> {
                check(accessSent != null)
                val result = SupLanAccessWire.accessResult(frame.data)
                accessSent = null
                val permissionName = if (accessPermission == SupLanAccessWire.CONTROL) "CONTROL" else "READ"
                val message = when {
                  result.granted -> "Cloud przyznał $permissionName • oczekiwanie na klucz lub połączenie LAN"
                  result.result == 0 && result.status == 2 -> "Oczekuje na zatwierdzenie w Cloud"
                  result.status == 3 || result.result == 9 -> "Odmowa dostępu"
                  result.result == 10 -> "Nie znaleziono kanału lub źródła"
                  else -> "Odpowiedź serwera: ${result.result} / ${result.status} / ${result.delivery}"
                }
                accessFinished(id, message)
              }
              SupLanAccessWire.DESTINATION_ASSOCIATION -> {
                try {
                  requireActive(context, target)
                  val result = SupLanDestinationStore.apply(context, target, saved.deviceId, frame.data)
                  send(requestId++, SupLanAccessWire.DESTINATION_RESULT,
                    SupLanAccessWire.destinationResult(frame.data, result.code))
                  if (result.code == SupLanAccessWire.OK) {
                    val sourceId = java.nio.ByteBuffer.wrap(frame.data, 10, 4)
                      .order(java.nio.ByteOrder.LITTLE_ENDIAN).int
                    readBySource[sourceId] = result.readChannels
                    controlBySource[sourceId] = result.controlChannels
                    publishPeers(id, readBySource.values.flatten().toSet(), controlBySource.values.flatten().toSet())
                  } else if (result.code == SupLanAccessWire.PERSISTENCE_ERROR) {
                    throw IOException("Peer persistence error")
                  }
                } finally { frame.data.fill(0) }
              }
              // Source associations and target bindings are not advertised by this receiver.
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
