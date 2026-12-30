package org.supla.android.data.model.general

import android.content.pm.ActivityInfo
import org.assertj.core.api.Assertions.assertThat
import org.junit.Test

class ScreenOrientationTest {
  @Test
  fun `new installation defaults to automatic`() {
    assertThat(ScreenOrientation.fromPreference(null, null)).isEqualTo(ScreenOrientation.AUTOMATIC)
  }

  @Test
  fun `explicit legacy rotation choice is preserved`() {
    assertThat(ScreenOrientation.fromPreference(null, true)).isEqualTo(ScreenOrientation.AUTOMATIC)
    assertThat(ScreenOrientation.fromPreference(null, false)).isEqualTo(ScreenOrientation.PORTRAIT)
  }

  @Test
  fun `saved selection overrides legacy setting`() {
    ScreenOrientation.entries.forEach { mode ->
      assertThat(ScreenOrientation.fromPreference(mode.name, false)).isEqualTo(mode)
    }
  }

  @Test
  fun `orientation settings map to Android constants`() {
    assertThat(ScreenOrientation.AUTOMATIC.requestedOrientation).isEqualTo(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED)
    assertThat(ScreenOrientation.PORTRAIT.requestedOrientation).isEqualTo(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT)
    assertThat(ScreenOrientation.LANDSCAPE.requestedOrientation).isEqualTo(ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE)
  }
}
