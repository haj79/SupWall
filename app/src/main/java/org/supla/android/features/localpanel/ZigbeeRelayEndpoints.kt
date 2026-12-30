package org.supla.android.features.localpanel

import java.util.Locale

internal fun ZigbeeDevice.tileSwitchEndpoints(): List<Int> {
  if (kind != "actuator" || !canToggle) return emptyList()
  val clusters = endpointClusters.ifEmpty { mapOf(endpointId to clusterSummary) }
  return clusters.entries.filter { (endpoint, summary) ->
    endpoint in 1..240 && runCatching {
      val array = io.vertx.core.json.JsonArray(summary)
      (0 until array.size()).any { i ->
        val item = array.getJsonObject(i)
        item?.getString("clusterId")?.lowercase(Locale.ROOT) in setOf("0x0006", "0x6", "6") &&
          item?.getString("clusterType")?.trim()?.equals("in", true) == true
      }
    }.getOrDefault(false)
  }.map { it.key }.sorted().take(4)
}

internal fun ZigbeeDevice.tileRelayEndpoints(): List<Int> {
  val summary = endpointClusters[endpointId] ?: clusterSummary
  val light = summary.contains("0x0300", true) || z2sDriver?.contains("LIGHT", true) == true ||
    z2sDriver?.contains("BULB", true) == true
  return if (light || modelId.equals("SWV-ZF2E", true)) emptyList() else tileSwitchEndpoints()
}
