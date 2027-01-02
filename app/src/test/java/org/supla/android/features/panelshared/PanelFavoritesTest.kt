package org.supla.android.features.panelshared

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class PanelFavoritesTest {
  @Test fun channelIdentityIncludesDeviceFunctionAndType() {
    val original = panelFavoriteKey(51, 10, 110, 2)
    assertNotEquals(original, panelFavoriteKey(51, 11, 110, 2))
    assertNotEquals(original, panelFavoriteKey(51, 10, 910, 2))
    assertNotEquals(original, panelFavoriteKey(51, 10, 110, 3))
    assertEquals(original, panelFavoriteKey(51, 10, 110, 2))
  }

  @Test fun unavailableFavoritesSurviveEditingVisibleChannels() {
    assertEquals(setOf("not-synced", "new"),
      mergePanelFavoriteSelection(setOf("not-synced", "old"), setOf("old", "new"), setOf("new")))
  }

  @Test fun deselectionOnlyRemovesAvailableChannels() {
    assertEquals(setOf("offline"),
      mergePanelFavoriteSelection(setOf("offline", "light"), setOf("light"), emptySet()))
  }
}
