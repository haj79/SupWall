package org.supla.android.data.model.general
/*
 Copyright (C) AC SOFTWARE SP. Z O.O.

 This program is free software; you can redistribute it and/or
 modify it under the terms of the GNU General Public License
 as published by the Free Software Foundation; either version 2
 of the License, or (at your option) any later version.

 This program is distributed in the hope that it will be useful,
 but WITHOUT ANY WARRANTY; without even the implied warranty of
 MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 GNU General Public License for more details.

 You should have received a copy of the GNU General Public License
 along with this program; if not, write to the Free Software
 Foundation, Inc., 59 Temple Place - Suite 330, Boston, MA  02111-1307, USA.
 */

import android.content.pm.ActivityInfo
import androidx.annotation.StringRes
import org.supla.android.R

enum class ScreenOrientation(val requestedOrientation: Int, @param:StringRes val labelRes: Int) {
  AUTOMATIC(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED, R.string.settings_screen_orientation_automatic),
  PORTRAIT(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT, R.string.settings_screen_orientation_portrait),
  LANDSCAPE(ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE, R.string.settings_screen_orientation_landscape);

  companion object {
    fun fromPreference(saved: String?, legacyRotation: Boolean?): ScreenOrientation =
      entries.firstOrNull { it.name == saved }
        ?: if (legacyRotation == false) PORTRAIT else AUTOMATIC
  }
}
