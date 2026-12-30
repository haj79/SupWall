package org.supla.android.features.localpanel

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * Append-only, persistent SUPLA channel reservations for Zigbee devices.
 *
 * Never renumber an existing Cloud channel because a sleepy Zigbee device
 * temporarily vanishes from the coordinator's device snapshot.
 * Only recipes approved by DeviceCapabilityEngine are enabled.
 */
internal object ZigbeeCloudRegistry {
  private const val PREFS = "suplat_zigbee_cloud_channels_v1"
  private const val KEY = "reserved_action_triggers"
  private const val KEY_CHANNELS = "reserved_channels_v2"
  private const val MAX_CHANNELS = 40

  /** Append-only ordering shared by remote Action Triggers and mains actuators. */
  data class ChannelReservation(
    val eui64: String, val model: String, val manufacturer: String,
    val driver: String, val type: String, val slot: Int = -1, val retired: Boolean = false
  )
  private const val MAX_ACTION_TRIGGERS = 20

  data class Remote(val eui64: String, val model: String, val manufacturer: String, val driver: String)

  fun load(context: Context): List<Remote> {
    val raw = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
      .getString(KEY, "[]") ?: "[]"
    return runCatching {
      val array = JSONArray(raw)
      (0 until array.length()).mapNotNull { i ->
        val item = array.optJSONObject(i) ?: return@mapNotNull null
        val eui = item.optString("eui64").uppercase()
        val driver = item.optString("driver")
        if (!eui.matches(Regex("[0-9A-F]{16}")) || !isSupportedDriver(driver)) null
        else Remote(eui, item.optString("model"), item.optString("manufacturer"), driver)
      }.distinctBy { it.eui64 }.take(MAX_ACTION_TRIGGERS)
    }.getOrDefault(emptyList())
  }

  private fun isSupportedDriver(driver: String): Boolean = DeviceCapabilityEngine.isActionTriggerDriver(driver)

  /** Returns true only if a new channel reservation was persisted. */
  @Synchronized fun discover(context: Context, devices: List<ZigbeeDevice>): Boolean {
    val p = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    val existing = load(context)
    val added = devices.mapNotNull { d ->
      if (d.modelId.isNullOrBlank() || d.manufacturerName.isNullOrBlank() ||
          !isSupportedDriver(d.z2sDriver.orEmpty())) null
      else Remote(d.eui64.uppercase(), d.modelId, d.manufacturerName,
        d.z2sDriver.orEmpty())
    }.filterNot { candidate -> existing.any { it.eui64 == candidate.eui64 } }
      .distinctBy { it.eui64 }
      .take((MAX_ACTION_TRIGGERS - existing.size).coerceAtLeast(0))
    if (added.isEmpty()) return false
    val array = JSONArray()
    (existing + added).forEach {
      array.put(JSONObject().put("eui64", it.eui64).put("model", it.model)
        .put("manufacturer", it.manufacturer).put("driver", it.driver))
    }
    return p.edit().putString(KEY, array.toString()).commit()
  }

  /**
   * Migrate previously registered remote channels into an ordered ledger
   * before appending actuators. Subsequent discovery never reorders entries.
   */
  @Synchronized fun loadChannels(context: Context): List<ChannelReservation> = loadLedger(context).filterNot { it.retired }

  private fun loadLedger(context: Context): List<ChannelReservation> {
    val p = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    val raw = p.getString(KEY_CHANNELS, null)
    if (raw == null) {
      val migrated = load(context).mapIndexed { index, it ->
        ChannelReservation(it.eui64, it.model, it.manufacturer, it.driver, "AT", index)
      }
      saveChannels(context, migrated)
      return migrated
    }
    return runCatching {
      val array = JSONArray(raw)
      (0 until array.length()).mapNotNull { i ->
        val item = array.optJSONObject(i) ?: return@mapNotNull null
        val eui = item.optString("eui64").uppercase()
        val type = item.optString("type")
        val driver = item.optString("driver")
        if (!eui.matches(Regex("[0-9A-F]{16}")) ||
            (type !in DeviceCapabilityEngine.registeredTypes) ||
            (type == "AT" && !isSupportedDriver(driver))) null
        else ChannelReservation(eui, item.optString("model"),
          item.optString("manufacturer"), driver, type, item.optInt("slot", i), item.optBoolean("retired", false))
      }.distinctBy { it.eui64 to it.type }.also { entries ->
        check(entries.size == array.length() && entries.all { it.slot in 0 until MAX_CHANNELS } && entries.map { it.slot }.distinct().size == entries.size)
      }.take(MAX_CHANNELS)
    }.getOrThrow()
  }

  private fun saveChannels(context: Context, entries: List<ChannelReservation>): Boolean {
    val array = JSONArray()
    entries.forEach {
      array.put(JSONObject().put("eui64", it.eui64)
        .put("model", it.model).put("manufacturer", it.manufacturer)
        .put("driver", it.driver).put("type", it.type).put("slot", it.slot).put("retired", it.retired))
    }
    return context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
      .edit().putString(KEY_CHANNELS, array.toString()).commit()
  }

  /**
   * Reserve channels from the shared capability plan, maintaining the original
   * numbered slots and deletion tombstones across catalogue refreshes.
   */
  @Synchronized fun discoverChannels(context: Context, devices: List<ZigbeeDevice>): Boolean {
    val existing = loadLedger(context)
    val blocked = blockedKeys(context)
    // Keep the original remote registry for Action Trigger decoding.
    discover(context, devices)
    val updated = existing.toMutableList()
    for (device in devices) {
      val model = device.modelId?.takeIf { it.isNotBlank() } ?: continue
      val manufacturer = device.manufacturerName?.takeIf { it.isNotBlank() } ?: continue
      val eui = device.eui64.uppercase()
      val recipes = DeviceCapabilityEngine.fromZigbee(device).cloudRecipes
      fun reserve(recipe: DeviceCapabilityEngine.CloudRecipe) {
        if ("$eui:${recipe.type}" in blocked) return
        // Cloud channel types cannot be silently replaced in reserved slots.
        // Wait until all old split climate channels have been explicitly deleted
        // in Cloud and retirement confirmed. New devices get one combined channel.
        if (recipe.type == "TEMP_HUMIDITY" && updated.any {
            it.eui64 == eui && it.type in setOf("TRV_TEMP", "HUMIDITY")
          }) return
        if (recipe.type in setOf("TRV_TEMP", "HUMIDITY") && !device.isThermostat &&
            updated.any { it.eui64 == eui && it.type == "TEMP_HUMIDITY" }) return
        val index = updated.indexOfFirst { it.eui64 == eui && it.type == recipe.type }
        if (index >= 0) {
          // A catalogue refresh can update metadata, not type, slot or tombstone.
          val old = updated[index]
          if (!old.retired && recipe.type in setOf("AT", "SWITCH", "LIGHT", "ENERGY"))
            updated[index] = old.copy(model = model, manufacturer = manufacturer, driver = recipe.driver)
          return
        }
        // A different primary actuator type needs explicit Cloud deletion.
        val primary = setOf("AT", "SWITCH", "LIGHT")
        if (recipe.type in primary && updated.any { it.eui64 == eui && it.type in primary }) return
        val free = (0 until MAX_CHANNELS).firstOrNull { n -> updated.none { it.slot == n } } ?: return
        updated.add(ChannelReservation(eui, model, manufacturer, recipe.driver, recipe.type, free))
      }
      // HVAC and its thermometer are an atomic reservation. Neither is
      // registered on its own if the required slots have been blocked.
      if (recipes.any { it.type == "HVAC" }) {
        val missing = recipes.count { recipe -> updated.none { it.eui64 == eui && it.type == recipe.type } }
        if (recipes.none { "$eui:${it.type}" in blocked } &&
            updated.none { entry -> entry.eui64 == eui && entry.retired && recipes.any { it.type == entry.type } } &&
            updated.size + missing <= MAX_CHANNELS) recipes.forEach(::reserve)
      } else recipes.forEach(::reserve)
    }
    return if (updated != existing) saveChannels(context, updated) else false
  }


  private fun blockedKeys(context: Context): Set<String> =
    context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
      .getStringSet("cloud_deleted_channels", emptySet()).orEmpty().toSet()

  /** Drop from registration only after an authoritative Cloud conflict report.
   * Keep the numbered slots reserved until a successful follow-up registration.
   */
  @Synchronized fun retire(context: Context, identity: String, keys: Set<String>): Boolean {
    val preferences = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    val pendingIdentity = preferences.getString("cloud_retirement_identity", null)
    if (pendingIdentity != null && pendingIdentity != identity) return false
    val ledger = loadLedger(context)
    val matched = ledger.filter { !it.retired && "${it.eui64}:${it.type}" in keys }
    if (matched.size != keys.size || matched.isEmpty()) return false
    val array = JSONArray()
    ledger.map { if (it in matched) it.copy(retired = true) else it }.forEach {
      array.put(JSONObject().put("eui64", it.eui64).put("model", it.model)
        .put("manufacturer", it.manufacturer).put("driver", it.driver)
        .put("type", it.type).put("slot", it.slot).put("retired", it.retired))
    }
    return context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
      .putString(KEY_CHANNELS, array.toString())
      .putStringSet("cloud_deleted_channels", blockedKeys(context) + keys)
      .putString("cloud_retirement_identity", identity).commit()
  }

  @Synchronized fun releaseConfirmed(context: Context, identity: String) {
    val preferences = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    if (preferences.getString("cloud_retirement_identity", null) != identity) return
    val ledger = loadLedger(context)
    if (saveChannels(context, ledger.filterNot { it.retired }))
      preferences.edit().remove("cloud_retirement_identity").commit()
  }

  // A deliberate fresh pairing may restore channels for the same IEEE address.
  @Synchronized fun allowFreshPairing(context: Context, eui64: String) {
    val old = blockedKeys(context)
    val next = old.filterNot { it.startsWith(eui64.uppercase() + ":") }.toSet()
    if (old != next) context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
      .edit().putStringSet("cloud_deleted_channels", next).commit()
  }

  /** For the 5F Z2S profile: press, double press, hold and two rotations. */
  fun actionCaps(driver: String): Int = when (driver) {
    "TUYA_SMART_BUTTON_5F" -> (1 shl 11) or (1 shl 12) or (1 shl 10) or (1 shl 14) or (1 shl 15)
    "TUYA_SMART_BUTTON_3F" -> (1 shl 11) or (1 shl 12) or (1 shl 10)
    "TUYA_SMART_BUTTON_2F" -> (1 shl 11) or (1 shl 12)
    else -> 0
  }
}
