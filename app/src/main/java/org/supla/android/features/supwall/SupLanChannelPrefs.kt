package org.supla.android.features.supwall

// SPDX-License-Identifier: GPL-2.0-or-later

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** A local routing choice, not a Cloud ACL. Existing grants are retained when OFF. */
internal object SupLanChannelPrefs {
  private const val PREFS = "supwall_suplan_channel_enabled_v1"
  private val mutableRevision = MutableStateFlow(0L)
  val revision = mutableRevision.asStateFlow()

  private fun key(target: SupLanAccountTarget, sourceId: Int, channelId: Int): String =
    "${target.accountKey}:$sourceId:$channelId"

  fun enabled(context: Context, target: SupLanAccountTarget, sourceId: Int, channelId: Int): Boolean {
    if (sourceId <= 0 || channelId <= 0) return false
    return context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
      .getBoolean(key(target, sourceId, channelId), true)
  }

  fun setEnabled(context: Context, target: SupLanAccountTarget, sourceId: Int, channelId: Int, enabled: Boolean) {
    require(sourceId > 0 && channelId > 0)
    val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    val key = key(target, sourceId, channelId)
    if (prefs.getBoolean(key, true) != enabled) {
      // A missing value retains the behavior of already granted channels on upgrade.
      prefs.edit().apply { if (enabled) remove(key) else putBoolean(key, false) }.apply()
      mutableRevision.update { it + 1 }
    }
  }
}
