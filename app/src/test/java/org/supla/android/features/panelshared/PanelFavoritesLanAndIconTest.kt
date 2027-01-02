package org.supla.android.features.panelshared

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.supla.android.features.supwall.SupLanAccessWire

class PanelFavoritesLanAndIconTest {
  @Test fun offDisablesLocalReadAndControlButKeepsCapability() {
    val value = panelFavoriteGrantFor(SupLanAccessWire.CONTROL, false, true)
    assertFalse(value.read)
    assertFalse(value.control)
    assertFalse(value.enabled)
    assertTrue(value.supported)
  }

  @Test fun onlySupportedShadingMayUseControl() {
    val bits = SupLanAccessWire.CONTROL
    assertTrue(panelFavoriteGrantFor(bits, true, true).control)
    assertFalse(panelFavoriteGrantFor(bits, true, false).control)
    assertTrue(panelFavoriteGrantFor(bits, true, false).read)
    assertFalse(panelFavoriteGrantFor(SupLanAccessWire.READ, true, true).control)
  }

  @Test fun pictogramsMatchRepresentativeFunctions() {
    assertEquals(FavoritePictogram.GARAGE, favoritePictogram(30))
    assertEquals(FavoritePictogram.AWNING, favoritePictogram(910))
    assertEquals(FavoritePictogram.SHUTTER, favoritePictogram(110))
    assertEquals(FavoritePictogram.LIGHT, favoritePictogram(140))
    assertEquals(FavoritePictogram.PRESSURE, favoritePictogram(260))
    assertEquals(FavoritePictogram.TEMP, favoritePictogram(45))
    assertEquals(FavoritePictogram.VALVE, favoritePictogram(500))
  }
}
