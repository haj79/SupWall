package org.supla.android.features.localpanel

import io.vertx.core.json.JsonArray

/**
 * Protocol-neutral description of a locally commissioned Zigbee or Matter device.
 *
 * The adapter for each network is responsible for translating protocol data to
 * capability facts. The SUPLA layer consumes this common plan, never a Zigbee
 * cluster ID or a Matter SDK-specific class directly.
 *
 * Descriptive roles are separate from executable channel recipes. Only recipes
 * with a matching registration and runtime codec may be published to Cloud.
 */
internal object DeviceCapabilityEngine {
  enum class Protocol { ZIGBEE, MATTER }
  enum class Role {
    ACTION_TRIGGER, POWER_SWITCH, LIGHT, CONTACT, MOTION,
    TEMPERATURE, HUMIDITY, ENERGY, COVER, THERMOSTAT
  }

  data class DeviceKey(val protocol: Protocol, val stableId: String, val endpoint: Int)

  data class Capability(
    val role: Role,
    val endpoint: Int,
    val source: String
  )

  data class CloudRecipe(val type: String, val driver: String, val role: Role)

  data class Plan(
    val device: DeviceKey,
    val capabilities: List<Capability>,
    val recognizedBy: String,
    val cloudRecipes: List<CloudRecipe> = emptyList()
  ) {
    val cloudReady: Boolean get() = cloudRecipes.isNotEmpty()

    fun summary(): String =
      if (capabilities.isEmpty()) "Nieznane funkcje"
      else capabilities.map { it.role.name }.distinct().joinToString(", ")
  }

  /** Zigbee adapter uses the existing Z2S-backed family classifier. */
  fun fromZigbee(eui64: String, endpoint: Int, driver: String?, clusterSummary: String): Plan {
    val desc = ZigbeeDeviceEngine.describe(driver, clusterSummary)
    return Plan(
      device = DeviceKey(Protocol.ZIGBEE, eui64.uppercase(), endpoint),
      capabilities = desc.channels.mapNotNull { role ->
        runCatching { Role.valueOf(role.name) }.getOrNull()
          ?.let { Capability(it, endpoint, "Z2S:${driver ?: "cluster-fallback"}") }
      },
      recognizedBy = driver ?: "Zigbee clusters"
    )
  }

  val registeredTypes = setOf("AT", "SWITCH", "LIGHT", "ENERGY", "HVAC", "TRV_TEMP", "HUMIDITY", "TEMP_HUMIDITY", "CONTACT")

  fun isActionTriggerDriver(driver: String): Boolean =
    driver in setOf("TUYA_SMART_BUTTON_5F", "TUYA_SMART_BUTTON_3F", "TUYA_SMART_BUTTON_2F")

  fun hasServerCluster(device: ZigbeeDevice, id: String): Boolean =
    hasServerCluster(device.endpointClusters[device.endpointId] ?: device.clusterSummary, id)

  fun hasServerCluster(summary: String, id: String): Boolean = runCatching {
    val clusters = JsonArray(summary)
    (0 until clusters.size()).any { i ->
      val item = clusters.getJsonObject(i)
      item?.getString("clusterId")?.equals(id, true) == true &&
        item.getString("clusterType")?.equals("In", true) == true
    }
  }.getOrDefault(false)

  /**
   * IAS Zone is also used by motion, smoke and leak sensors. Only verified
   * contact identity or catalog features may turn its Alarm1 bit into a window channel.
   */
  fun isIasContact(device: ZigbeeDevice): Boolean {
    if (!hasServerCluster(device, "0x0500")) return false
    val knownContact = listOf("CONTACT", "DOOR_SENSOR", "WINDOW_SENSOR").any {
      device.z2sDriver?.contains(it, true) == true
    } || device.z2mFeatures.any { it.equals("contact", true) }
    // Known standard IAS contact models remain usable before either catalog
    // has been refreshed (including the new SenseGuard DW Gen2).
    val knownSonoff = device.manufacturerName?.trim().equals("SONOFF", true) &&
      device.modelId?.trim()?.uppercase() in setOf("SNZB-04", "SNZB-04P", "SNZB-04PR2")
    return knownContact || knownSonoff
  }

  /** One source of truth for both the displayed device and Cloud registration. */
  fun fromZigbee(device: ZigbeeDevice): Plan {
    val plan = fromZigbee(device.eui64, device.endpointId, device.z2sDriver, device.endpointClusters[device.endpointId] ?: device.clusterSummary)
    if (device.modelId.isNullOrBlank() || device.manufacturerName.isNullOrBlank() ||
        device.endpointId !in 1..240 || !device.eui64.matches(Regex("[0-9A-Fa-f]{16}"))) return plan
    val driver = device.z2sDriver.orEmpty()
    val recipes = buildList {
      if (device.isThermostat) {
        val trvDriver = driver.ifBlank { if (device.isTrvGen2) "SONOFF_TRV_ZBT" else "ZCL_THERMOSTAT" }
        if (device.supportsHeating) {
          add(CloudRecipe("HVAC", trvDriver, Role.THERMOSTAT))
          add(CloudRecipe("TRV_TEMP", trvDriver, Role.TEMPERATURE))
        }
      } else {
        val temperature = !device.isThermostat && hasServerCluster(device, "0x0402")
        val humidity = hasServerCluster(device, "0x0405")
        if (temperature && humidity)
          add(CloudRecipe("TEMP_HUMIDITY", driver.ifBlank { "ZCL_TEMP_HUMIDITY" }, Role.TEMPERATURE))
        else if (temperature)
          add(CloudRecipe("TRV_TEMP", "TRV_EXTERNAL_SENSOR", Role.TEMPERATURE))
        else if (humidity)
          add(CloudRecipe("HUMIDITY", driver.ifBlank { "ZCL_HUMIDITY" }, Role.HUMIDITY))
        if (device.isTrvWindowSensor)
          add(CloudRecipe("CONTACT", driver.ifBlank { "ZCL_IAS_CONTACT" }, Role.CONTACT))
        // Preserve the approved remote/actuator paths; a cluster alone cannot
        // distinguish a button from a relay or define a proprietary datapoint.
        if (isActionTriggerDriver(driver) && device.kind == "remote")
          add(CloudRecipe("AT", driver, Role.ACTION_TRIGGER))
        else if ((driver.isNotBlank() || device.z2mFeatures.any { it == "switch" || it == "light" }) && device.kind == "actuator" && device.canToggle &&
            hasServerCluster(device, "0x0006")) {
          if (hasServerCluster(device, "0x0008") && hasServerCluster(device, "0x0300"))
            add(CloudRecipe("LIGHT", driver.ifBlank { "Z2M_LIGHT" }, Role.LIGHT))
          else {
            add(CloudRecipe("SWITCH", driver.ifBlank { "Z2M_SWITCH" }, Role.POWER_SWITCH))
          }
        }
        if (ZigbeeMetering.supports(device))
          add(CloudRecipe("ENERGY", driver.ifBlank { "ZCL_ELECTRICAL_METER" }, Role.ENERGY))
      }
    }
    return plan.copy(
      capabilities = (plan.capabilities + recipes.map {
        Capability(it.role, device.endpointId, "Cloud:" + it.type)
      }).distinctBy { it.role },
      cloudRecipes = recipes
    )
  }

  /**
   * Matter adapter uses verified functionality, not guessed capabilities from
   * a device name. Electrical meters are optional and reported separately.
   */
  fun fromMatter(
    nodeId: Long,
    endpoint: Int,
    onOffSupported: Boolean,
    energySupported: Boolean
  ): Plan {
    val capabilities = buildList {
      if (onOffSupported) add(Capability(Role.POWER_SWITCH, endpoint, "Matter OnOff 0x0006"))
      if (energySupported) add(Capability(Role.ENERGY, endpoint, "Matter ElectricalEnergyMeasurement 0x0091"))
    }
    return Plan(
      device = DeviceKey(Protocol.MATTER, nodeId.toString(), endpoint),
      capabilities = capabilities,
      recognizedBy = "Matter"
    )
  }
}
