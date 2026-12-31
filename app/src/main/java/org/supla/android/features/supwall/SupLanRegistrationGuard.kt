package org.supla.android.features.supwall

// SPDX-License-Identifier: GPL-2.0-or-later
// Existing registration/slot schema from SUPLA(t)/SuplaDeviceController.kt.

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

internal data class SupLanReservedSlot(val slot: Int, val key: String, val retired: Boolean = false)

/** Preserve the original registration indices: fixed channels precede the Zigbee ledger. */
internal object SupLanRegistrationGuard {
  private val dynamicTypes = setOf("AT", "SWITCH", "LIGHT", "ENERGY", "HVAC", "HUMIDITY",
    "TEMP_HUMIDITY", "CONTACT", "TRV_TEMP")

  fun proposedSlots(
    relay1: Boolean,
    relay2: Boolean,
    led: Boolean,
    matter: Boolean,
    reservations: List<SupLanReservedSlot>
  ): Map<Int, String>? {
    if (reservations.any { reservation ->
        val parts = reservation.key.split(':')
        reservation.slot !in 0 until 40 || parts.size != 2 ||
          !parts[0].matches(Regex("[0-9A-F]{16}")) || parts[1] !in dynamicTypes
      } || reservations.map { it.slot }.distinct().size != reservations.size ||
      reservations.map { it.key }.distinct().size != reservations.size) return null

    val fixed = buildList {
      if (relay1) add("RELAY:1")
      if (relay2) add("RELAY:2")
      if (led) add("LED")
      if (matter) {
        add("MATTER_SWITCH")
        add("MATTER_ENERGY")
      }
    }
    return linkedMapOf<Int, String>().apply {
      fixed.forEachIndexed { index, key -> put(index, key) }
      reservations.filterNot { it.retired }.forEach { put(fixed.size + it.slot, it.key) }
    }
  }

  /** For takeover, even a missing or newly added slot requires explicit review. */
  fun matchesConfirmedSlots(confirmed: Map<Int, String>, proposed: Map<Int, String>): Boolean =
    confirmed.isNotEmpty() && confirmed.keys.all { it in 0..255 } &&
      confirmed.values.all { it.isNotBlank() } &&
      confirmed.values.distinct().size == confirmed.size && confirmed == proposed
}

internal enum class SupLanRegistrationCheck {
  MISSING_IDENTITY, INVALID_IDENTITY, MISSING_CONFIRMED_SLOTS, MISSING_ZIGBEE_LEDGER,
  INVALID_SLOTS, SLOT_MISMATCH, MATCHED
}

internal data class SupLanRegistrationStatus(val check: SupLanRegistrationCheck, val channelCount: Int = 0)

/**
 * Reads transferred data from Lite's own private storage only.
 * Never creates a GUID/AuthKey, copies credentials across packages, changes a
 * reservation, contacts Cloud or prints/returns a device secret.
 */
internal object SupLanExistingRegistration {
  fun inspect(context: Context): SupLanRegistrationStatus {
    fun result(check: SupLanRegistrationCheck, count: Int = 0) = SupLanRegistrationStatus(check, count)
    return try {
      val config = context.getSharedPreferences("supla_device_config", Context.MODE_PRIVATE)
      val host = config.getString("host", "").orEmpty().trim()
      val email = config.getString("email", "").orEmpty().trim()
      val guid = config.getString("guid", "").orEmpty().uppercase(Locale.ROOT)
      val authKey = config.getString("authKey", "").orEmpty()
      if (host.isEmpty() || email.isEmpty() || guid.isEmpty() || authKey.isEmpty()) {
        return result(SupLanRegistrationCheck.MISSING_IDENTITY)
      }
      val hex128 = Regex("[0-9A-Fa-f]{32}")
      if (!guid.matches(hex128) || !authKey.matches(hex128) ||
        guid.all { it == '0' } || authKey.all { it == '0' } ||
        config.getInt("port", 2016) !in 1..65535) {
        return result(SupLanRegistrationCheck.INVALID_IDENTITY)
      }
      // The private controller stores its last SERVER-confirmed slots under host|GUID.
      val identity = host.lowercase(Locale.ROOT) + "|" + guid
      val raw = context.getSharedPreferences("suplat_cloud_confirmed_slots", Context.MODE_PRIVATE)
        .getString(identity, null) ?: return result(SupLanRegistrationCheck.MISSING_CONFIRMED_SLOTS)
      val json = JSONObject(raw)
      val confirmed = json.keys().asSequence().associate { key ->
        val number = key.toInt()
        require(number in 0..255 && number.toString() == key)
        number to json.getString(key)
      }
      if (confirmed.isEmpty()) return result(SupLanRegistrationCheck.MISSING_CONFIRMED_SLOTS)

      val ledger = context.getSharedPreferences("suplat_zigbee_cloud_channels_v1", Context.MODE_PRIVATE)
        .getString("reserved_channels_v2", null) ?: return result(SupLanRegistrationCheck.MISSING_ZIGBEE_LEDGER)
      val array = JSONArray(ledger)
      if (array.length() > 40) return result(SupLanRegistrationCheck.INVALID_SLOTS)
      val reservations = (0 until array.length()).map { index ->
        val entry = array.getJSONObject(index)
        SupLanReservedSlot(entry.getInt("slot"),
          entry.getString("eui64").uppercase(Locale.ROOT) + ":" + entry.getString("type"),
          entry.optBoolean("retired", false))
      }
      // The old application derives Matter presence from its fabric, not from a
      // static checkbox. Preserve both slots only if the confirmed map contains
      // them. This is a layout check, not a claim that Lite implements Matter.
      val matter = "MATTER_SWITCH" in confirmed.values || "MATTER_ENERGY" in confirmed.values
      val proposed = SupLanRegistrationGuard.proposedSlots(
        config.getBoolean("includeRelay1", true),
        config.getBoolean("includeRelay2", true),
        config.getBoolean("includeLed", false),
        matter, reservations
      ) ?: return result(SupLanRegistrationCheck.INVALID_SLOTS)
      result(if (SupLanRegistrationGuard.matchesConfirmedSlots(confirmed, proposed))
        SupLanRegistrationCheck.MATCHED else SupLanRegistrationCheck.SLOT_MISMATCH, confirmed.size)
    } catch (_: Exception) {
      // No raw exceptions or preference contents in diagnostic output.
      result(SupLanRegistrationCheck.INVALID_SLOTS)
    }
  }
}
