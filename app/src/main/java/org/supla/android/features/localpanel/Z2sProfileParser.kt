package org.supla.android.features.localpanel

/**
 * Declarative Z2S profiles. The C++ header is parsed as text, never executed.
 * Unknown symbols and vendor flags remain metadata until a supported codec exists.
 */
internal object Z2sProfileParser {
  data class Report(val cluster: String, val attribute: String, val type: String,
    val min: Int?, val max: Int?, val delta: Long?, val manufacturer: String)
  data class Descriptor(val id: String, val clusters: List<String>, val flags: String,
    val reportingSet: String, val reports: List<Report>)
  data class Endpoint(val id: Int, val descriptor: Descriptor?, val reports: List<Report>)
  data class Profile(val model: String, val manufacturer: String, val driver: String,
    val descriptor: Descriptor?, val endpoints: List<Endpoint>, val endpointCount: Int?,
    val deviceFlags: String, val energyProfile: String) {
    fun reportsFor(ep: Int): List<Report> =
      endpoints.firstOrNull { it.id == ep }?.reports ?: if (endpoints.isEmpty()) descriptor?.reports.orEmpty() else emptyList()
  }
  data class StandardReport(val cluster: Int, val attribute: Int, val type: Int,
    val min: Int, val max: Int, val delta: String)

  private fun number(s: String): Long? =
    if (s.startsWith("0x", true)) s.substring(2).toLongOrNull(16) else s.toLongOrNull()

  // Balanced braces, respecting C++ quoted strings (including escapes).
  private fun close(s: String, start: Int): Int {
    var depth = 0
    var quote = false
    var i = start
    while (i < s.length) {
      val c = s[i]
      if (quote && c == '\\') { i += 2; continue }
      if (c == '"') quote = !quote
      else if (!quote) {
        if (c == '{') depth++
        if (c == '}') { depth--; if (depth == 0) return i }
      }
      i++
    }
    error("Niepełny profil Z2S")
  }

  private fun rows(s: String): List<String> {
    val result = mutableListOf<String>()
    var i = 0
    while (i < s.length) {
      val start = s.indexOf('{', i)
      if (start < 0) break
      val end = close(s, start)
      result.add(s.substring(start + 1, end))
      i = end + 1
    }
    return result
  }

  private fun array(s: String, name: String): String? {
    val declaration = Regex("""\b""" + Regex.escape(name) + """\s*\[[^\]]*\][^=;]*=\s*\{""").find(s) ?: return null
    val start = declaration.range.last
    return s.substring(start + 1, close(s, start))
  }

  private fun scalar(s: String, key: String): String =
    Regex("""\.\s*""" + Regex.escape(key) + """\s*=\s*("[^"]*"|[^,{}]+)""")
      .find(s)?.groupValues?.get(1)?.trim()?.removeSurrounding("\"").orEmpty()

  private fun initializer(s: String, key: String): String? {
    val m = Regex("""\.\s*""" + Regex.escape(key) + """\s*=\s*\{""").find(s) ?: return null
    return s.substring(m.range.last + 1, close(s, m.range.last))
  }

  // Strip comments with the same quote-aware parser as identification.
  fun parse(source: String): Map<Pair<String, String>, Profile> {
    val s = Z2sCatalogParser.stripComments(source)
    val reporting = rows(array(s, "Z2S_REPORTING_SETS_DESC").orEmpty()).groupBy { scalar(it, "z2s_reporting_set_id") }
      .mapValues { (_, entries) -> entries.map { row ->
        val delta = listOf("z2s_delta_value", "z2s_delta_value_8", "z2s_delta_value_32", "z2s_delta_value_64")
          .firstNotNullOfOrNull { number(scalar(row, it)) }
        Report(scalar(row, "z2s_cluster_id"), scalar(row, "z2s_attribute_id"),
          scalar(row, "z2s_attribute_type"), number(scalar(row, "z2s_min_interval_value"))?.toInt(),
          number(scalar(row, "z2s_max_interval_value"))?.toInt(), delta, scalar(row, "z2s_manufacturer_code"))
      } }
    val descriptions = rows(array(s, "Z2S_DEVICES_DESC").orEmpty()).associate { row ->
      val id = scalar(row, "z2s_device_desc_id")
      val set = scalar(row, "z2s_reporting_set_id")
      id to Descriptor(id, initializer(row, "z2s_device_clusters").orEmpty().split(',').map { it.trim() }.filter { it.isNotBlank() },
        scalar(row, "z2s_device_config_flags"), set, reporting[set].orEmpty())
    }
    require(descriptions.isNotEmpty() && reporting.isNotEmpty()) { "Brak opisów lub raportów Z2S" }
    return rows(array(s, "Z2S_DEVICES_LIST").orEmpty()).mapNotNull { row ->
      val driver = scalar(row, "z2s_device_desc_id")
      if (driver.isBlank() || driver == "Z2S_DEVICE_DESC_NULL") return@mapNotNull null
      val endpointText = initializer(row, "z2s_device_endpoints")
        ?: scalar(row, "z2s_device_endpoints_ext").takeIf { it.isNotBlank() }?.let { array(s, it) }
      val endpointTokens = endpointText.orEmpty().replace("{", "").replace("}", "").split(',').map { it.trim() }.filter { it.isNotBlank() }
      val endpoints = if (endpointTokens.size % 4 != 0) emptyList() else endpointTokens.chunked(4).mapNotNull endpoint@ { tokens ->
        val endpoint = number(tokens[0])?.toInt()?.takeIf { it in 1..240 } ?: return@endpoint null
        val desc = descriptions[tokens[3]]
        Endpoint(endpoint, desc, (desc?.reports.orEmpty() + reporting[tokens[2]].orEmpty()).distinctBy { it.cluster to it.attribute })
      }
      val model = scalar(row, "model_name")
      val manufacturer = scalar(row, "manufacturer_name")
      (model to manufacturer) to Profile(model, manufacturer, driver.removePrefix("Z2S_DEVICE_DESC_"),
        descriptions[driver], endpoints, number(scalar(row, "z2s_device_endpoints_count"))?.toInt(),
        scalar(row, "z2s_device_flags"), scalar(row, "z2s_device_profile_id"))
    }.toMap()
  }

  // Only documented numeric standard ZCL values are translated into commands.
  private val clusters = mapOf("TEMP_MEASUREMENT" to 0x0402, "REL_HUMIDITY_MEASUREMENT" to 0x0405,
    "POWER_CONFIG" to 1, "ON_OFF" to 6, "THERMOSTAT" to 0x0201,
    "ELECTRICAL_MEASUREMENT" to 0x0B04, "METERING" to 0x0702, "IAS_ZONE" to 0x0500)
  private val attributes = mapOf("TEMP_MEASUREMENT_VALUE_ID" to 0, "REL_HUMIDITY_MEASUREMENT_VALUE_ID" to 0,
    "POWER_CONFIG_BATTERY_PERCENTAGE_REMAINING_ID" to 0x21, "POWER_CONFIG_BATTERY_VOLTAGE_ID" to 0x20,
    "ON_OFF_ON_OFF_ID" to 0, "THERMOSTAT_LOCAL_TEMPERATURE_ID" to 0, "THERMOSTAT_OCCUPIED_HEATING_SETPOINT_ID" to 0x12,
    "THERMOSTAT_SYSTEM_MODE_ID" to 0x1C, "THERMOSTAT_THERMOSTAT_RUNNING_STATE_ID" to 0x29,
    "ELECTRICAL_MEASUREMENT_RMSVOLTAGE_ID" to 0x0505, "ELECTRICAL_MEASUREMENT_RMSCURRENT_ID" to 0x0508,
    "ELECTRICAL_MEASUREMENT_ACTIVE_POWER_ID" to 0x050B, "METERING_CURRENT_SUMMATION_DELIVERED_ID" to 0,
    "IAS_ZONE_ZONESTATUS_ID" to 2)
  private val types = mapOf("BOOL" to 0x10, "U8" to 0x20, "U16" to 0x21, "S16" to 0x29,
    "U48" to 0x25, "8BIT_ENUM" to 0x30, "16BITMAP" to 0x19)

  fun standard(report: Report): StandardReport? {
    if (number(report.manufacturer) != 0L) return null
    val cluster = clusters[report.cluster.removePrefix("ESP_ZB_ZCL_CLUSTER_ID_")] ?: return null
    val attribute = attributes[report.attribute.removePrefix("ESP_ZB_ZCL_ATTR_")] ?: return null
    val type = types[report.type.removePrefix("ESP_ZB_ZCL_ATTR_TYPE_")] ?: return null
    val min = report.min ?: return null
    val max = report.max ?: return null
    // Do not disable reporting, or copy a manufacturer-specific schedule.
    if (min !in 0..3600 || max !in 1..3600 || min > max) return null
    val width = when(type) { 0x20 -> 1; 0x21, 0x29 -> 2; 0x25 -> 6; else -> 0 }
    val delta = report.delta ?: 0L
    if (width > 0 && delta !in 0L until (1L shl (8 * width))) return null
    val bytes = (0 until width).joinToString(" ") { ((delta shr (8 * it)) and 255).toString(16).padStart(2, '0') }
    return StandardReport(cluster, attribute, type, min, max, bytes)
  }
}
