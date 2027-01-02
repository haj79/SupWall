package org.supla.android.features.supwall

// SPDX-License-Identifier: GPL-2.0-or-later

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.SystemClock
import java.net.DatagramPacket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.security.SecureRandom
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.rx3.await
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext

internal data class SupLanLocalObservation(val message: String, val closingPercent: Int?, val available: Boolean)

/** Local diagnostic and telemetry; never send an action through Cloud. */
internal object SupLanLocalReader {
  private val mutex = Mutex()
  private val random = SecureRandom()

  private class ReadFailure(message: String) : Exception(message)
  private data class Datagram(val sender: InetSocketAddress, val data: ByteArray)

  fun supportsShading(function: Int): Boolean = function in setOf(110, 910)

  private suspend fun existingIdentity(context: Context, target: SupLanAccountTarget): SupLanReceiverIdentity {
    val creds = SupLanAccountIdentityStore.credentialsForActive(context, target)
      ?: throw ReadFailure("Brak zapisanej tożsamości odbiornika")
    return try {
      SupLanReceiverIdentityStore.existing(context, target, creds.guid)
        ?: throw ReadFailure("Brak potwierdzonego ID odbiornika")
    } finally { creds.guid.fill(0); creds.authKey.fill(0) }
  }

  /** For presentation only. Every command independently rechecks the persisted grant. */
  suspend fun permissions(context: Context, target: SupLanAccountTarget, sourceId: Int, channelId: Int): Int =
    permissionSnapshot(context, target, listOf(sourceId to channelId))[channelId] ?: 0

  /** Scan the cached channel list without decrypting the receiver identity once per row. */
  suspend fun permissionSnapshot(context: Context, target: SupLanAccountTarget,
                                 channels: List<Pair<Int, Int>>): Map<Int, Int> = withContext(Dispatchers.IO) {
    try {
      checkActive(context, target)
      val identity = existingIdentity(context, target)
      val result = mutableMapOf<Int, Int>()
      for ((sourceId, channelId) in channels) {
        currentCoroutineContext().ensureActive()
        if (sourceId <= 0 || channelId <= 0) continue
        val bits = try {
          val saved = SupLanDestinationStore.readPeer(context, target, identity.deviceId, sourceId, channelId)
          if (saved == null) 0 else try {
            val value = saved.resources.firstOrNull { it.type == 1 && it.id == channelId }?.permissions ?: 0
            if (SupLanAccessWire.permits(value, SupLanAccessWire.CONTROL))
              SupLanAccessWire.READ or SupLanAccessWire.CONTROL else SupLanAccessWire.READ
          } finally { saved.key?.fill(0) }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { 0 }
        result[channelId] = bits
      }
      checkActive(context, target)
      result
    } catch (e: CancellationException) { throw e }
    catch (_: Exception) { emptyMap() }
  }

  suspend fun read(
    context: Context, target: SupLanAccountTarget,
    sourceId: Int, channelId: Int, function: Int, channelType: Int
  ): String = execute(context, target, sourceId, channelId, function, channelType, null, -1)

  /** Keep a single authenticated READ-only session while the chosen channel is visible.
   * Each refresh has its own sequence numbers; no movement is ever sent here.
   */
  suspend fun observe(
    context: Context, target: SupLanAccountTarget,
    sourceId: Int, channelId: Int, function: Int, channelType: Int,
    onReading: suspend (SupLanLocalObservation) -> Unit
  ): String = execute(context, target, sourceId, channelId, function, channelType, null, -1, onReading)

  suspend fun control(
    context: Context, target: SupLanAccountTarget,
    sourceId: Int, channelId: Int, function: Int, channelType: Int,
    action: SupLanLocalWire.ShadingAction, position: Int = -1
  ): String = execute(context, target, sourceId, channelId, function, channelType, action, position)

  private suspend fun execute(
    context: Context, target: SupLanAccountTarget,
    sourceId: Int, channelId: Int, function: Int, channelType: Int,
    action: SupLanLocalWire.ShadingAction?, position: Int,
    onReading: (suspend (SupLanLocalObservation) -> Unit)? = null
  ): String = withContext(Dispatchers.IO) {
    // STOP can wait for an explicitly cancelled operation to release its socket.
    // Other operations are not queued and can never execute after a later STOP.
    if (action == SupLanLocalWire.ShadingAction.STOP) mutex.lock()
    else if (!mutex.tryLock()) return@withContext "Operacja lokalna już trwa"
    try {
      checkActive(context, target)
      checkChannelEnabled(context, target, sourceId, channelId)
      val identity = existingIdentity(context, target)
      val required = if (action == null) SupLanAccessWire.READ else SupLanAccessWire.CONTROL
      val name = if (action == null) "READ" else "CONTROL"
      if (action != null) {
        if (!supportsShading(function)) throw ReadFailure("Ten typ kanału nie obsługuje testowego CONTROL")
        SupLanLocalWire.shadingApplication(channelId, action, position) // validate without sending
        requireCurrentShading(context, target, sourceId, channelId, function, channelType)
      }
      val snapshot = SupLanDestinationStore.readPeer(context, target, identity.deviceId, sourceId, channelId, required)
        ?: throw ReadFailure("Brak zapisanego dostępu $name dla tego kanału")
      val key = checkNotNull(snapshot.key)
      try {
        val activeCheck: suspend () -> Unit = {
          checkActive(context, target)
          checkChannelEnabled(context, target, sourceId, channelId)
          val saved = SupLanDestinationStore.readPeer(context, target, identity.deviceId, sourceId, channelId, required)
            ?: throw ReadFailure("Uprawnienia $name zostały zmienione")
          try {
            if (saved.context != snapshot.context || saved.revision != snapshot.revision ||
              !MessageDigest.isEqual(key, saved.key)) throw ReadFailure("Uprawnienia $name zostały zmienione")
          } finally { saved.key?.fill(0) }
        }
        withSession(context, snapshot, key, activeCheck) { socket, endpoint, session ->
          if (action == null) {
            var nextSequence = 0
            var message: String
            do {
              val state = receiveState(socket, endpoint, session, channelId, channelType, activeCheck, nextSequence)
              val observed = try {
                activeCheck()
                describeState(state, function)
              } finally { state.fill(0) }
              message = observed.message
              if (onReading != null) {
                onReading(observed)
                nextSequence += 3
                delay(1000)
              }
              // Periodic renewal is bounded; the UI reopens only a READ session.
            } while (onReading != null && nextSequence < 900)
            message
          } else {
            // Check the authenticated physical channel before any movement.
            // STOP must not depend on fresh telemetry: it is allowed even if READ times out.
            if (action != SupLanLocalWire.ShadingAction.STOP) {
              val state = receiveState(socket, endpoint, session, channelId, channelType, activeCheck)
              try {
                checkShadingState(state, function, action)
              } finally { state.fill(0) }
            }
            requireCurrentShading(context, target, sourceId, channelId, function, channelType)
            activeCheck()
            // READ used sequences 0..2. CONTROL always uses 3, with only one
            // byte-identical transport retry; never initiate a new session or
            // issue a new action if delivery is uncertain.
            sendControl(socket, endpoint, session, channelId, action, position, activeCheck)
          }
        }
      } finally { key.fill(0) }
    } catch (e: CancellationException) {
      throw e
    } catch (e: ReadFailure) {
      e.message ?: "Błąd lokalnej operacji"
    } catch (_: Exception) {
      if (action == null) "SupLAN • błąd sieci lub uwierzytelnienia lokalnego"
      else "SupLAN • błąd CONTROL; nie potwierdzono wykonania. Sprawdź stan."
    } finally { mutex.unlock() }
  }

  private fun describeState(state: ByteArray, function: Int): SupLanLocalObservation {
    val offline = state[21].toInt() and 255
    val position = state[26].toInt()
    val shading = function in setOf(110, 115, 900, 910, 920, 930)
    val available = offline == 0
    return when {
      !available -> SupLanLocalObservation("Kanał niedostępny (status $offline)", null, false)
      shading && position in 0..100 ->
        SupLanLocalObservation("$position% zamknięcia", position, true)
      shading -> SupLanLocalObservation("Pozycja nieznana", null, true)
      else -> SupLanLocalObservation("Stan odczytany lokalnie", null, true)
    }
  }

  private suspend fun requireCurrentShading(
    context: Context, target: SupLanAccountTarget, sourceId: Int, channelId: Int, function: Int, channelType: Int
  ) {
    checkActive(context, target)
    // Room cache, not a cloud connection. Fail closed if the selected channel changed.
    val valid = withTimeoutOrNull(2000L) {
      supWallChannelEntryPoint(context).channelRepository().findObservableList(target.profileId)
        .firstOrError().await().any {
          it.profileId == target.profileId && it.remoteId == channelId && it.channelEntity.deviceId == sourceId &&
            it.function.value == function && it.channelEntity.type == channelType
        }
    }
    if (valid != true) throw ReadFailure("SupLAN • wybrany kanał lub jego funkcja uległy zmianie")
  }

  private fun checkShadingState(state: ByteArray, function: Int, action: SupLanLocalWire.ShadingAction) {
    val b = ByteBuffer.wrap(state).order(ByteOrder.LITTLE_ENDIAN)
    val mask = if (function == 910) 0x00200000 else 0x10
    if (b.getInt(9) != function && (b.getInt(5) and mask) == 0)
      throw ReadFailure("SupLAN • urządzenie nie potwierdziło funkcji rolety/markizy")
    if (state[21] != 0.toByte())
      throw ReadFailure("SupLAN • stan kanału niedostępny; ruch nie został wysłany")
    if (action == SupLanLocalWire.ShadingAction.POSITION && state[26].toInt() !in 0..100)
      throw ReadFailure("SupLAN • pozycja nieznana; ustawienie procentowe niedostępne")
  }

  private fun checkChannelEnabled(context: Context, target: SupLanAccountTarget, sourceId: Int, channelId: Int) {
    if (!SupLanChannelPrefs.enabled(context, target, sourceId, channelId))
      throw ReadFailure("SupLAN wyłączony dla tego kanału")
  }

  private suspend fun checkActive(context: Context, target: SupLanAccountTarget) {
    currentCoroutineContext().ensureActive()
    if (!SupLanDiscovery.state.value.enabled || !SupLanAccountIdentityStore.isActive(context, target))
      throw ReadFailure("SupLAN wyłączony lub zmieniono konto")
  }

  private suspend fun <T> withSession(
    context: Context, snapshot: SupLanDestinationSnapshot, key: ByteArray,
    activeCheck: suspend () -> Unit,
    operation: suspend (MulticastSocket, InetSocketAddress, SupLanLocalWire.Session) -> T
  ): T {
    val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    // Permit LAN without internet validation, but never cellular/VPN.
    val links = manager.allNetworks.sortedByDescending { it == manager.activeNetwork }.mapNotNull { network ->
      val caps = manager.getNetworkCapabilities(network) ?: return@mapNotNull null
      if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) ||
        (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
          !caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))) return@mapNotNull null
      val props = manager.getLinkProperties(network) ?: return@mapNotNull null
      val iface = props.interfaceName?.let { NetworkInterface.getByName(it) } ?: return@mapNotNull null
      val address = props.linkAddresses.firstOrNull { it.address is Inet4Address &&
        !it.address.isLoopbackAddress && !it.address.isLinkLocalAddress }?.address ?: return@mapNotNull null
      if (!iface.isUp || !iface.supportsMulticast()) return@mapNotNull null
      Triple(network, iface, address)
    }.distinctBy { it.second.name }
    if (links.isEmpty()) throw ReadFailure("SupLAN • brak Wi-Fi lub Ethernet")
    val c = snapshot.context
    SupLanLocalWire.Peer(SupLanLocalWire.context(c.sourceId, c.destinationId, c.rootEpoch, c.generation), key).use { peer ->
      for ((network, iface, address) in links) {
        activeCheck()
        MulticastSocket(null).use socketUse@{ socket ->
          socket.bind(InetSocketAddress(address, 0))
          network.bindSocket(socket)
          socket.networkInterface = iface
          socket.timeToLive = 1
          val nonce = ByteArray(16).also { random.nextBytes(it) }
          val locate = peer.locate(nonce)
          val group = InetSocketAddress(InetAddress.getByName(SupLanDiscoveryPacket.GROUP), SupLanDiscoveryPacket.PORT)
          val located = exchange(socket, group, locate, 450, activeCheck) {
            peer.validLocateReply(it.data, nonce)
          } ?: return@socketUse
          val endpoint = located.sender
          val ni = ByteArray(16).also { random.nextBytes(it) }
          val init = peer.init(ni, 30)
          val accepted = exchange(socket, endpoint, init, 450, activeCheck) {
            it.sender == endpoint && peer.validAccept(init, it.data)
          } ?: throw ReadFailure("SupLAN • wykryto urządzenie, brak potwierdzenia sesji")
          peer.session(key, init, accepted.data).use { session ->
            return operation(socket, endpoint, session)
          }
        }
      }
    }
    throw ReadFailure("SupLAN • urządzenie nie odpowiedziało na LOCATE")
  }

  private suspend fun receiveState(
    socket: MulticastSocket, endpoint: InetSocketAddress, session: SupLanLocalWire.Session,
    channelId: Int, channelType: Int, activeCheck: suspend () -> Unit, initialSequence: Int = 0
  ): ByteArray {
    var acknowledged = false
    var latest: ByteArray? = null
    try {
      for (seq in initialSequence..initialSequence + 2) {
        activeCheck()
        send(socket, endpoint, session.read(channelId, seq))
        val end = SystemClock.elapsedRealtime() + 700
        while (SystemClock.elapsedRealtime() < end) {
          val datagram = receive(socket, end) ?: break
          currentCoroutineContext().ensureActive()
          if (datagram.sender != endpoint) continue
          val app = session.receive(datagram.data) ?: continue
          try {
            val ack = SupLanLocalWire.ack(app, initialSequence, seq)
            if (ack == 3) acknowledged = true
            else if (ack >= 0) throw ReadFailure("SupLAN • READ odrzucony (kod $ack)")
            rejectSession(app)
            SupLanLocalWire.state(app, channelId, channelType)?.let {
              latest?.fill(0)
              latest = it
            }
            val result = latest
            if (acknowledged && result != null) {
              latest = null
              return result
            }
          } finally { app.fill(0) }
        }
      }
      throw ReadFailure(if (acknowledged) "SupLAN • READ potwierdzony, brak stanu kanału"
        else "SupLAN • sesja potwierdzona, brak odpowiedzi READ")
    } finally { latest?.fill(0) }
  }

  private suspend fun sendControl(
    socket: MulticastSocket, endpoint: InetSocketAddress, session: SupLanLocalWire.Session,
    channelId: Int, action: SupLanLocalWire.ShadingAction, position: Int, activeCheck: suspend () -> Unit
  ): String {
    val sequence = 3
    val frame = session.shading(channelId, sequence, action, position)
    repeat(2) {
      activeCheck()
      send(socket, endpoint, frame)
      val end = SystemClock.elapsedRealtime() + 450
      while (SystemClock.elapsedRealtime() < end) {
        val datagram = receive(socket, end) ?: break
        currentCoroutineContext().ensureActive()
        if (datagram.sender != endpoint) continue
        val app = session.receive(datagram.data) ?: continue
        try {
          rejectSession(app)
          val ack = SupLanLocalWire.controlAck(app, sequence)
          if (ack == 3) return "SupLAN • polecenie CONTROL przyjęte przez urządzenie."
          if (ack >= 0) throw ReadFailure("SupLAN • CONTROL odrzucony (kod $ack)")
        } finally { app.fill(0) }
      }
    }
    throw ReadFailure("SupLAN • brak potwierdzenia CONTROL. Polecenie mogło zostać wykonane; sprawdź stan.")
  }

  private fun rejectSession(app: ByteArray) {
    if (app.size == 7 && app[0] == 2.toByte() && app[4] == 2.toByte() &&
      app[1] == 0.toByte() && app[2] == 0.toByte() && app[3] == 0.toByte())
      throw ReadFailure("SupLAN • urządzenie odrzuciło sesję")
  }

  private suspend fun exchange(
    socket: MulticastSocket, endpoint: InetSocketAddress, frame: ByteArray, timeout: Long,
    activeCheck: suspend () -> Unit, match: (Datagram) -> Boolean
  ): Datagram? {
    repeat(3) {
      activeCheck()
      send(socket, endpoint, frame)
      val end = SystemClock.elapsedRealtime() + timeout
      while (SystemClock.elapsedRealtime() < end) {
        val packet = receive(socket, end) ?: break
        currentCoroutineContext().ensureActive()
        if (match(packet)) return packet
      }
    }
    return null
  }

  private fun send(socket: MulticastSocket, endpoint: InetSocketAddress, data: ByteArray) {
    socket.send(DatagramPacket(data, data.size, endpoint))
  }

  private fun receive(socket: MulticastSocket, deadline: Long): Datagram? {
    val remaining = deadline - SystemClock.elapsedRealtime()
    if (remaining <= 0) return null
    socket.soTimeout = remaining.coerceIn(1, 1000).toInt()
    val buffer = ByteArray(251)
    val packet = DatagramPacket(buffer, buffer.size)
    return try {
      socket.receive(packet)
      Datagram(InetSocketAddress(packet.address, packet.port), buffer.copyOf(packet.length))
    } catch (_: SocketTimeoutException) { null }
  }
}
