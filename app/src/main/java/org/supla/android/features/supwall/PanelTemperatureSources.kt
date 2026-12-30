package org.supla.android.features.supwall

// SPDX-License-Identifier: GPL-2.0-or-later

import java.util.Locale

/** Stable keys identify individual sensors, independent of display names and transports. */
internal object PanelTemperatureSourceId {
  const val NONE = "none"
  const val TABLET = "tablet"
  const val MQTT = "mqtt-outdoor"
  const val WEATHER = "weather"
  const val LEGACY_OUTDOOR = "outdoor-auto"

  fun supla(profileId: Long, remoteId: Int) = "supla:$profileId:$remoteId"
  fun zigbee(eui: String) = "zigbee:${eui.uppercase(Locale.ROOT)}"
}

internal data class PanelTemperatureSource(val id: String, val label: String, val value: String? = null)

internal data class PanelTemperatureDisplay(
  val indoor: String?,
  val outdoor: String?,
  val showIndoor: Boolean,
  val showOutdoor: Boolean,
  val useWeather: Boolean
)

internal fun panelTemperatureText(value: Double?): String? =
  value?.takeIf { it.isFinite() && it > -273.0 }?.let { String.format(Locale.ROOT, "%.1f", it) }

internal fun panelTemperatureText(value: String?): String? =
  value?.replace(',', '.')?.trim()?.toDoubleOrNull()?.let { panelTemperatureText(it) }

/** Explicit sensor selection never silently substitutes a different reading. */
internal fun resolvePanelTemperatures(
  indoorId: String,
  outdoorId: String,
  sources: List<PanelTemperatureSource>,
  weatherVisible: Boolean
): PanelTemperatureDisplay {
  fun reading(id: String) = sources.firstOrNull { it.id == id }?.value
  val indoor = if (indoorId == PanelTemperatureSourceId.NONE) null else reading(indoorId)
  val outdoor = when (outdoorId) {
    PanelTemperatureSourceId.NONE, PanelTemperatureSourceId.WEATHER -> null
    PanelTemperatureSourceId.LEGACY_OUTDOOR -> reading(PanelTemperatureSourceId.MQTT)
    else -> reading(outdoorId)
  }
  val autoOutdoor = outdoorId == PanelTemperatureSourceId.LEGACY_OUTDOOR
  val useWeather = outdoorId == PanelTemperatureSourceId.WEATHER || (autoOutdoor && weatherVisible)
  return PanelTemperatureDisplay(
    indoor = indoor,
    outdoor = outdoor,
    showIndoor = indoorId != PanelTemperatureSourceId.NONE &&
      (indoor != null || indoorId != PanelTemperatureSourceId.TABLET),
    showOutdoor = outdoorId != PanelTemperatureSourceId.NONE &&
      (!autoOutdoor || outdoor != null || useWeather),
    useWeather = useWeather
  )
}
