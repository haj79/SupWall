package org.supla.android.features.panelshared

// SPDX-License-Identifier: GPL-2.0-or-later

import android.content.Context
import kotlinx.coroutines.CancellationException
import org.supla.android.features.supwall.SupLanAccessWire
import org.supla.android.features.supwall.SupLanLocalReader
import org.supla.android.features.supwall.SupLanLocalWire
import org.supla.android.features.supwall.SupLanAccountTarget
import org.supla.android.features.supwall.SupLanAccountIdentityStore
import org.supla.android.features.supwall.SupLanAccountIdentityStatus
import org.supla.android.features.supwall.SupLanDiscovery

/** The dashboard consumes existing grants only. No registration or access request here. */
private suspend fun activeFavoriteLan(context: Context, profileId: Long): SupLanAccountTarget? {
  return try {
    if (!SupLanDiscovery.state.value.enabled) return null
    val preparation = SupLanAccountIdentityStore.inspectActive(context)
    if (preparation.status != SupLanAccountIdentityStatus.READY) return null
    preparation.target?.takeIf { it.profileId == profileId }
  } catch (e: CancellationException) {
    throw e
  } catch (_: Exception) { null }
}

internal suspend fun panelFavoriteLanGrants(
  context: Context, profileId: Long, rows: List<PanelChannelRow>
): Map<Int, PanelFavoriteGrant> {
  if (rows.isEmpty()) return emptyMap()
  val target = activeFavoriteLan(context, profileId)
  return rows.associate { row ->
    val source = row.sourceId
    val bits = if (target != null && source != null && source > 0) {
      SupLanLocalReader.permissions(context, target, source, row.id)
    } else 0
    row.id to PanelFavoriteGrant(
      read = SupLanAccessWire.permits(bits, SupLanAccessWire.READ),
      control = SupLanLocalReader.supportsShading(row.function) &&
        SupLanAccessWire.permits(bits, SupLanAccessWire.CONTROL))
  }
}

internal suspend fun panelFavoriteLanRead(
  context: Context, profileId: Long, channel: PanelFavoriteChannel
): String {
  val target = activeFavoriteLan(context, profileId) ?: return "SupLAN niedostępny"
  val source = channel.entity.channelEntity.deviceId ?: return "Brak urządzenia SupLAN"
  if (!channel.shading || source <= 0) return "Brak odczytu SupLAN"
  return SupLanLocalReader.read(context, target, source, channel.entity.remoteId,
    channel.entity.function.value, channel.entity.channelEntity.type)
}

internal suspend fun panelFavoriteLanControl(
  context: Context, profileId: Long, channel: PanelFavoriteChannel, action: PanelFavoriteAction
): String {
  val target = activeFavoriteLan(context, profileId) ?: return "SupLAN niedostępny; polecenie nie zostało wysłane"
  val source = channel.entity.channelEntity.deviceId ?: return "Brak urządzenia SupLAN"
  if (source <= 0 || !channel.shading) return "Kanał nie obsługuje tego sterowania SupLAN"
  val command = when (action) {
    PanelFavoriteAction.OPEN -> SupLanLocalWire.ShadingAction.OPEN
    PanelFavoriteAction.STOP -> SupLanLocalWire.ShadingAction.STOP
    PanelFavoriteAction.CLOSE -> SupLanLocalWire.ShadingAction.CLOSE
    else -> return "Nieobsługiwane polecenie SupLAN"
  }
  return SupLanLocalReader.control(context, target, source, channel.entity.remoteId,
    channel.entity.function.value, channel.entity.channelEntity.type, command)
}
