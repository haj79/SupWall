package org.supla.android.features.localpanel

import io.vertx.core.json.JsonArray
import io.vertx.core.json.JsonObject

/**
 * Device-family engine. A catalog entry selects a family, not a hardcoded model.
 * MQTT events are decoded into neutral Zigbee signals that can later be mapped
 * to SUPLA channels. Unsupported commands are retained, never silently mapped.
 *
 * This layer does NOT register cloud channels or change coordinator firmware.
 */
internal object ZigbeeDeviceEngine {
  enum class Family { REMOTE, SWITCH, LIGHT, CONTACT, MOTION, TEMPERATURE, ENERGY, COVER, THERMOSTAT, UNKNOWN }
  enum class ChannelRole { ACTION_TRIGGER, POWER_SWITCH, LIGHT, CONTACT, MOTION, TEMPERATURE, HUMIDITY, ENERGY, COVER, THERMOSTAT }

  data class Descriptor(
    val family: Family,
    val channels: List<ChannelRole>,
    val catalogDriver: String?,
    val readyForCloud: Boolean = false
  ) {
    fun label(): String = if (channels.isEmpty()) "Nieznane funkcje"
      else channels.joinToString(", ") { it.name }
  }

  data class Signal(
    val endpoint: Int,
    val clusterId: Int,
    val commandId: Int,
    val commandData: String,
    val attributeId: Int? = null,
    val eventKind: String = "command"
  ) {
    fun isAttributeReadOrReport(expectedEndpoint: Int): Boolean =
      endpoint == expectedEndpoint && attributeId != null && (commandId == 0x01 || commandId == 0x0A)

    fun describe(): String =
      "ep $endpoint / cluster 0x${clusterId.toString(16).padStart(4, '0')} / " +
        "${if (eventKind == "attribute") "atrybut" else "komenda"} 0x" +
        "${(attributeId ?: commandId).toString(16).padStart(2, '0')} / ${commandData.take(120)}"
  }

  private fun hasCluster(clusters: String, cluster: String, kind: String = "In"): Boolean =
    runCatching {
      val array = JsonArray(clusters)
      (0 until array.size()).any { i ->
        val item = array.getJsonObject(i)
        item?.getString("clusterId")?.equals(cluster, true) == true &&
          item.getString("clusterType")?.equals(kind, true) == true
      }
    }.getOrDefault(false)

  /** Stable family mapping. Capability guesses are conservative. */
  fun describe(driver: String?, clusterSummary: String): Descriptor {
    val name = driver?.uppercase().orEmpty()
    val family = when {
      hasCluster(clusterSummary, "0x0201") -> Family.THERMOSTAT
      listOf("BUTTON", "REMOTE", "SCENE_SWITCH", "SYMFONISK", "ROTARY").any { it in name } ->
        Family.REMOTE
      listOf("SHUTTER", "CURTAIN", "BLIND", "COVER").any { it in name } -> Family.COVER
      listOf("CONTACT", "DOOR_SENSOR", "WINDOW_SENSOR").any { it in name } -> Family.CONTACT
      listOf("MOTION", "PRESENCE").any { it in name } -> Family.MOTION
      listOf("THERMOSTAT", "TRV").any { it in name } -> Family.THERMOSTAT
      listOf("POWER_METER", "ENERGY_METER", "SMART_PLUG_EM").any { it in name } -> Family.ENERGY
      listOf("TEMPHUMIDITY", "TEMPERATURE", "HUMIDITY").any { it in name } -> Family.TEMPERATURE
      listOf("BULB", "LIGHT_SOURCE", "DIMMER").any { it in name } -> Family.LIGHT
      listOf("RELAY", "SMART_PLUG", "OUTLET", "SWITCH").any { it in name } -> Family.SWITCH
      hasCluster(clusterSummary, "0x0006", "Out") &&
        !hasCluster(clusterSummary, "0x0006", "In") -> Family.REMOTE
      else -> Family.UNKNOWN
    }
    val roles = when (family) {
      Family.REMOTE -> listOf(ChannelRole.ACTION_TRIGGER)
      Family.COVER -> listOf(ChannelRole.COVER)
      Family.CONTACT -> listOf(ChannelRole.CONTACT)
      Family.MOTION -> listOf(ChannelRole.MOTION)
      Family.THERMOSTAT -> listOf(ChannelRole.THERMOSTAT)
      Family.ENERGY -> listOf(ChannelRole.POWER_SWITCH, ChannelRole.ENERGY)
      Family.TEMPERATURE -> listOf(ChannelRole.TEMPERATURE) +
        (if (hasCluster(clusterSummary, "0x0405")) listOf(ChannelRole.HUMIDITY) else emptyList())
      Family.LIGHT -> listOf(ChannelRole.LIGHT)
      Family.SWITCH -> listOf(ChannelRole.POWER_SWITCH)
      Family.UNKNOWN -> emptyList()
    }
    // A channel plan is not the same as a fully implemented cloud codec.
    return Descriptor(family, roles, driver, readyForCloud = false)
  }

  /**
   * Raw OEM zclresponse has clusterId, commandId, commandData, endpoint and
   * clusterSpecific. Some messages instead carry decoded attributeId.
   */
  fun decodeZcl(payload: JsonObject): Signal? {
    val device = payload.getJsonObject("deviceEndpoint") ?: return null
    val endpoint = when (val value = device.getValue("endpoint")) {
      is Number -> value.toInt()
      is String -> value.removePrefix("0x").toIntOrNull(16)
      else -> null
    } ?: return null
    val cluster = parseId(payload.getValue("clusterId")) ?: return null
    val attribute = parseId(payload.getValue("attributeId"))
    val command = parseId(payload.getValue("commandId")) ?: if (attribute != null) 1 else return null
    return Signal(
      endpoint = endpoint,
      clusterId = cluster,
      commandId = command,
      commandData = payload.getString("commandData") ?: payload.getString("attributeBuffer").orEmpty(),
      attributeId = attribute,
      eventKind = if (attribute != null) "attribute" else "command"
    )
  }

  /** IAS Zone Alarm1 is authoritative for a verified contact sensor.
   * Accept the six-byte notification and successful ZoneStatus attribute reports only. */
  fun decodeIasContact(payload: JsonObject, expectedEndpoint: Int): Boolean? {
    if (parseId(payload.getValue("clusterId")) != 0x0500) return null
    val signal = decodeZcl(payload) ?: return null
    if (signal.endpoint != expectedEndpoint || signal.clusterId != 0x0500) return null
    fun bitmap(raw: Any?): Int? = when (raw) {
      is Number -> raw.toInt().takeIf { it.toDouble() == raw.toDouble() }
      is String -> raw.trim().let { value ->
        if (value.startsWith("0x", true)) {
          val hex = value.substring(2)
          if (hex.matches(Regex("[0-9A-Fa-f]{4}")))
            hex.take(2).toInt(16) or (hex.drop(2).toInt(16) shl 8) else null
        } else value.toIntOrNull()
      }
      else -> null
    }
    val status = when {
      payload.getBoolean("clusterSpecific", false) && signal.commandId == 0 && signal.attributeId == null -> {
        val hex = signal.commandData.removePrefix("0x").removePrefix("0X").replace(" ", "")
        if (hex.matches(Regex("[0-9A-Fa-f]{12}"))) bitmap("0x" + hex.take(4)) else null
      }
      !payload.getBoolean("clusterSpecific", false) && signal.attributeId == 0x0002 &&
          signal.isAttributeReadOrReport(expectedEndpoint) &&
          (payload.getValue("status") == null || parseId(payload.getValue("status")) == 0) ->
        bitmap(payload.getValue("attributeBuffer") ?: payload.getValue("value"))
      else -> null
    }?.takeIf { it in 0..65534 } ?: return null
    return (status and 1) != 0
  }

  private fun parseId(value: Any?): Int? = when (value) {
    is Number -> value.toInt()
    is String -> value.trim().let {
      if (it.startsWith("0x", true)) it.substring(2).toIntOrNull(16)
      else it.toIntOrNull()
    }
    else -> null
  }
}
