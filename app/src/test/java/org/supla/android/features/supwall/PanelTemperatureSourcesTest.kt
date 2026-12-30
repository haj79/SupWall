package org.supla.android.features.supwall

import org.junit.Assert.*
import org.junit.Test

class PanelTemperatureSourcesTest {
  @Test fun selectedSourceNeverFallsBackToAnotherChannel() {
    val first = PanelTemperatureSourceId.supla(1L, 3)
    val second = PanelTemperatureSourceId.supla(2L, 3)
    val sources = listOf(PanelTemperatureSource(second, "Other profile", "24.5"))
    val display = resolvePanelTemperatures(first, PanelTemperatureSourceId.NONE, sources, true)
    assertNull(display.indoor)
    assertTrue(display.showIndoor)
    assertFalse(display.showOutdoor)
    assertFalse(display.useWeather)
  }

  @Test fun independentSourcesAndWeather() {
    val first = PanelTemperatureSourceId.supla(1L, 3)
    val sources = listOf(PanelTemperatureSource(first, "Thermometer", "22.3"))
    val display = resolvePanelTemperatures(first, PanelTemperatureSourceId.WEATHER, sources, true)
    assertEquals("22.3", display.indoor)
    assertTrue(display.showOutdoor)
    assertTrue(display.useWeather)
  }

  @Test fun nightIntervalWrapsMidnight() {
    assertTrue(panelNightActive(23 * 60, true, 23 * 60, 5 * 60))
    assertTrue(panelNightActive(2 * 60, true, 23 * 60, 5 * 60))
    assertFalse(panelNightActive(5 * 60, true, 23 * 60, 5 * 60))
    assertFalse(panelNightActive(23 * 60, false, 23 * 60, 5 * 60))
    assertFalse(panelNightActive(23 * 60, true, 23 * 60, 23 * 60))
  }
}
