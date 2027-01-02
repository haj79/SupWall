package org.supla.android.features.panelshared

import org.junit.Assert.assertEquals
import org.junit.Test

class PanelFavoritesPlacementTest {
  @Test fun noTilesMeansSingleSlot() {
    assertEquals(listOf(PanelFavoriteSlot("end", 0f)), panelFavoriteSlots(emptyList()))
  }

  @Test fun verticalRowsCanBeSeparated() {
    val slots = panelFavoriteSlots(listOf(
      PanelFavoriteSpan("weather", 0f, 104f),
      PanelFavoriteSpan("alarms", 108f, 228f)
    ))
    assertEquals(listOf(PanelFavoriteSlot("top", 0f), PanelFavoriteSlot("before:alarms", 108f),
      PanelFavoriteSlot("end", 228f)), slots)
  }

  @Test fun sideBySideAndOverlappingRowsStayTogether() {
    val slots = panelFavoriteSlots(listOf(
      PanelFavoriteSpan("weather", 0f, 104f),
      PanelFavoriteSpan("alarms", 50f, 150f),
      PanelFavoriteSpan("relay", 110f, 210f),
      PanelFavoriteSpan("other", 214f, 300f)
    ))
    assertEquals(listOf(PanelFavoriteSlot("top", 0f), PanelFavoriteSlot("before:other", 214f),
      PanelFavoriteSlot("end", 300f)), slots)
  }
}
