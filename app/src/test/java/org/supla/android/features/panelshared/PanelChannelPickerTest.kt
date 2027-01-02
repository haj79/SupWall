package org.supla.android.features.panelshared

import org.junit.Assert.assertEquals
import org.junit.Test

class PanelChannelPickerTest {
  private val rows = listOf(
    PanelChannelRow(1, 7, "Markiza tarasowa", "Ogród", 910),
    PanelChannelRow(2, 7, "Roleta salon", "Dół", 110),
    PanelChannelRow(3, 8, "Światło", "Salon", 140),
    PanelChannelRow(4, 9, "Czujnik wilgotności", "", 45)
  )

  @Test fun searchesNameAndLocationWithoutDiacritics() {
    assertEquals(listOf(2), panelFilterChannels(rows, "roleta dol", null).map { it.id })
    assertEquals(listOf(3), panelFilterChannels(rows, "SWIATLO", null).map { it.id })
    assertEquals(listOf(1), panelFilterChannels(rows, "ogrod", null).map { it.id })
  }

  @Test fun keepsAllCategoriesByDefault() {
    assertEquals(setOf(1, 2, 3, 4), panelFilterChannels(rows, "", null).map { it.id }.toSet())
  }

  @Test fun combinesCategoryAndSearch() {
    assertEquals(listOf(2), panelFilterChannels(rows, "salon", PanelChannelCategory.SHADING).map { it.id })
    assertEquals(listOf(3), panelFilterChannels(rows, "salon", PanelChannelCategory.LIGHTS).map { it.id })
  }

  @Test fun locationIsShownInParenthesesOnlyWhenPresent() {
    assertEquals("Markiza tarasowa (Ogród)", rows[0].label)
    assertEquals("Czujnik wilgotności", rows[3].label)
  }
}
