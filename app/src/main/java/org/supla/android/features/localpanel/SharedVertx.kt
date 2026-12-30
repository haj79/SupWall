package org.supla.android.features.localpanel

import io.vertx.core.Vertx
import io.vertx.core.VertxOptions
import io.vertx.core.dns.AddressResolverOptions

/**
 * A single, shared Vert.x instance for all of the local panel's MQTT-based
 * controllers (Zigbee, WiFi alarms, SUPLA Cloud watcher). Each Vertx
 * instance spins up its own pool of event-loop worker threads - creating
 * one per controller (as we used to) needlessly multiplies memory and CPU
 * usage for no benefit, since they don't need isolation from each other.
 */
object SharedVertx {
  val instance: Vertx by lazy {
    // Vert.x's own DNS resolver (used by the MQTT client) tries Google's
    // IPv6 DNS server by default, which fails outright with "Network is
    // unreachable" on networks without real IPv6 connectivity (common on
    // many home routers) - unlike Android's own DNS resolution (used by
    // plain java.net.Socket elsewhere in this app), which already knows
    // to skip IPv6 here. Pointing this resolver at plain IPv4 DNS servers
    // avoids it ever attempting that IPv6 query at all.
    val addressResolverOptions = AddressResolverOptions()
      .addServer("8.8.8.8")
      .addServer("1.1.1.1")
    Vertx.vertx(VertxOptions().setAddressResolverOptions(addressResolverOptions))
  }
}
