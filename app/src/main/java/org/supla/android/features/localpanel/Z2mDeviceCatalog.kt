package org.supla.android.features.localpanel

import org.json.JSONArray
import android.content.Context

/** The public Zigbee2MQTT device index is generated JSON embedded in Markdown.
 * Keep only declarative features; do not evaluate JavaScript or infer OEM aliases.
 */
internal object Z2mDeviceCatalog {
  const val SOURCE = "https://raw.githubusercontent.com/Koenkk/zigbee2mqtt.io/master/docs/supported-devices/README.md"
  const val KEY = "z2m_device_features_v1"
  private const val MARKER = "window.ZIGBEE2MQTT_SUPPORTED_DEVICES = "
  private var lastSource: String? = null
  private var index: Map<Pair<String, String>, Set<String>> = emptyMap()

  fun parse(source: String): String {
    val start = source.indexOf(MARKER)
    require(start >= 0)
    val end = source.indexOf("\n", start + MARKER.length)
    require(end > start)
    val rows = JSONArray(source.substring(start + MARKER.length, end).trim().removeSuffix(";"))
    require(rows.length() >= 1000)
    val compact = JSONArray()
    for (i in 0 until rows.length()) {
      val row = rows.getJSONObject(i)
      val model = row.optString("model").trim()
      val vendor = row.optString("vendor").trim()
      val exposed = row.optJSONArray("exposes") ?: continue
      if (model.isNotBlank() && vendor.isNotBlank())
        compact.put(JSONArray().put(model).put(vendor).put(exposed))
    }
    require(compact.length() >= 1000)
    return compact.toString()
  }

  @Synchronized fun features(context: Context, model: String, manufacturer: String): Set<String> {
    val source = context.applicationContext.getSharedPreferences("suplat_z2s_device_catalog_v1", Context.MODE_PRIVATE)
      .getString(KEY, null) ?: return emptySet()
    if (source != lastSource) {
      index = runCatching {
        val array = JSONArray(source)
        val rows = (0 until array.length()).map { i ->
          val row = array.getJSONArray(i)
          val features = row.getJSONArray(2)
          (row.getString(0).uppercase() to row.getString(1).uppercase()) to
            (0 until features.length()).map { features.getString(it) }.toSet()
        }
        // Ambiguous labels are not authorized to enable an actuator.
        rows.groupBy({ it.first }, { it.second }).mapNotNull { (key, values) ->
          values.distinct().singleOrNull()?.let { key to it }
        }.toMap()
      }.getOrDefault(emptyMap())
      lastSource = source
    }
    return index[model.trim().uppercase() to manufacturer.trim().uppercase()].orEmpty()
  }
}
