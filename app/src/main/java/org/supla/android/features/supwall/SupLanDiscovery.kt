package org.supla.android.features.supwall

// SPDX-License-Identifier: GPL-2.0-or-later

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.SystemClock
import java.io.IOException
import java.net.DatagramPacket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.util.Collections
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * SupLAN v1 discovery diagnostic only.
 * Wire format: SUPLA/supla-device src/suplan/suplan_wire.cpp (LOCATE).
 * Multicast endpoint: extras/porting/linux/suplan_udp_linux.cpp.
 * No provisioned peer key is available yet, so a matching frame is NOT
 * authenticated and must never be treated as a channel or device identity.
 */
internal object SupLanDiscoveryPacket {
  const val GROUP = "239.255.201.6"
  const val PORT = 2016

  fun isLocate(data: ByteArray, offset: Int, length: Int): Boolean =
    length == 50 && offset >= 0 && offset <= data.size - length &&
      data[offset] == 1.toByte() && data[offset + 1] == 1.toByte()
}

internal enum class SupLanDiscoveryPhase { OFF, STARTING, WAITING_FOR_NETWORK, LISTENING, ERROR }

internal data class SupLanDiscoveryState(
  val enabled: Boolean = false,
  val phase: SupLanDiscoveryPhase = SupLanDiscoveryPhase.OFF,
  val locateFrames: Long = 0,
  val lastSource: String? = null,
  val error: String? = null
)

/** One opt-in listener per app process; no polling of addresses or outgoing control commands. */
internal object SupLanDiscovery {
  private const val PREFS = "supwall_suplan_v1"
  private const val ENABLED = "enabled"
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private val mutableState = MutableStateFlow(SupLanDiscoveryState())
  val state = mutableState.asStateFlow()

  private var initialized = false
  private var generation = 0L
  private var job: Job? = null
  private var activeSocket: MulticastSocket? = null

  @Synchronized
  fun initialize(context: Context) {
    if (initialized) return
    initialized = true
    val enabled = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(ENABLED, false)
    restart(context.applicationContext, enabled)
  }

  @Synchronized
  fun setEnabled(context: Context, enabled: Boolean) {
    initialized = true
    context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(ENABLED, enabled).apply()
    if (!enabled) SupLanReceiverController.stop()
    if (mutableState.value.enabled == enabled && (job?.isActive == true || !enabled)) return
    restart(context.applicationContext, enabled)
  }

  // Called under the monitor lock; a new generation fences off late socket events.
  private fun restart(context: Context, enabled: Boolean) {
    generation++
    val id = generation
    job?.cancel()
    activeSocket?.close()
    activeSocket = null
    job = null
    mutableState.value = SupLanDiscoveryState(
      enabled = enabled,
      phase = if (enabled) SupLanDiscoveryPhase.STARTING else SupLanDiscoveryPhase.OFF
    )
    if (enabled) job = scope.launch { monitor(context, id) }
  }

  @Synchronized
  private fun attach(id: Long, socket: MulticastSocket): Boolean {
    if (id != generation) return false
    activeSocket = socket
    return true
  }

  @Synchronized
  private fun detach(id: Long, socket: MulticastSocket) {
    if (id == generation && activeSocket === socket) activeSocket = null
  }

  @Synchronized
  private fun publish(id: Long, transform: (SupLanDiscoveryState) -> SupLanDiscoveryState) {
    if (id == generation) mutableState.value = transform(mutableState.value)
  }

  private data class LocalLink(val name: String, val wifi: Boolean)

  // Do not require Internet/VALIDATED: the point of SupLAN is local operation.
  // Limit discovery to Wi-Fi/Ethernet, never cellular or VPN interfaces.
  private fun localLinks(context: Context): List<LocalLink> {
    val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return emptyList()
    return manager.allNetworks.mapNotNull { network ->
      val caps = manager.getNetworkCapabilities(network) ?: return@mapNotNull null
      val wifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
      if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) ||
        (!wifi && !caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))) return@mapNotNull null
      val name = manager.getLinkProperties(network)?.interfaceName ?: return@mapNotNull null
      val iface = NetworkInterface.getByName(name) ?: return@mapNotNull null
      if (!iface.isUp || iface.isLoopback || !iface.supportsMulticast() ||
        Collections.list(iface.inetAddresses).none { it is Inet4Address && !it.isLoopbackAddress }) return@mapNotNull null
      LocalLink(name, wifi)
    }.distinctBy { it.name }.sortedBy { it.name }
  }

  private suspend fun monitor(context: Context, id: Long) {
    while (currentCoroutineContext().isActive) {
      try {
        val links = localLinks(context)
        if (links.isEmpty()) {
          publish(id) { it.copy(phase = SupLanDiscoveryPhase.WAITING_FOR_NETWORK, error = null) }
          delay(2000)
          continue
        }
        listen(context, id, links)
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        publish(id) {
          it.copy(phase = SupLanDiscoveryPhase.ERROR, error = e.localizedMessage ?: e.javaClass.simpleName)
        }
        delay(3000)
      }
    }
  }

  private suspend fun listen(context: Context, id: Long, links: List<LocalLink>) {
    val socket = MulticastSocket(null)
    if (!attach(id, socket)) {
      socket.close()
      return
    }
    var multicastLock: WifiManager.MulticastLock? = null
    try {
      if (links.any { it.wifi }) {
        val wifi = context.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        multicastLock = wifi?.createMulticastLock("SupWall.SupLAN")?.apply {
          setReferenceCounted(false)
          acquire()
        }
      }
      socket.reuseAddress = true
      socket.bind(InetSocketAddress(SupLanDiscoveryPacket.PORT))
      socket.soTimeout = 1000
      val group = InetSocketAddress(InetAddress.getByName(SupLanDiscoveryPacket.GROUP), SupLanDiscoveryPacket.PORT)
      var joined = 0
      var joinError: Exception? = null
      for (link in links) {
        try {
          val iface = NetworkInterface.getByName(link.name) ?: continue
          socket.joinGroup(group, iface)
          joined++
        } catch (e: Exception) {
          joinError = e
        }
      }
      if (joined == 0) throw IOException("Nie udało się dołączyć do grupy SupLAN", joinError)
      publish(id) { it.copy(phase = SupLanDiscoveryPhase.LISTENING, error = null) }

      val buffer = ByteArray(1500)
      val packet = DatagramPacket(buffer, buffer.size)
      var nextLinkCheck = SystemClock.elapsedRealtime() + 5000
      var nextPublish = SystemClock.elapsedRealtime()
      var pending = 0L
      var source: String? = null
      while (currentCoroutineContext().isActive) {
        packet.length = buffer.size
        try {
          socket.receive(packet)
          if (SupLanDiscoveryPacket.isLocate(packet.data, packet.offset, packet.length)) {
            pending++
            source = packet.address.hostAddress
          }
        } catch (_: SocketTimeoutException) {
          // A timeout also allows network changes to be noticed without traffic.
        }
        val now = SystemClock.elapsedRealtime()
        if (pending > 0 && now >= nextPublish) {
          val count = pending
          val lastSource = source
          publish(id) { it.copy(locateFrames = it.locateFrames + count, lastSource = lastSource) }
          pending = 0
          nextPublish = now + 500
        }
        if (now >= nextLinkCheck) {
          if (localLinks(context) != links) break
          nextLinkCheck = now + 5000
        }
      }
    } finally {
      socket.close()
      detach(id, socket)
      multicastLock?.let { lock -> if (lock.isHeld) lock.release() }
    }
  }
}
