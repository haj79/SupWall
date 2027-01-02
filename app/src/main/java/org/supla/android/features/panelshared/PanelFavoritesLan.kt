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
import org.supla.android.features.supwall.SupLanChannelPrefs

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
  val permissions = if (target != null) SupLanLocalReader.permissionSnapshot(context, target,
    rows.mapNotNull { row -> row.sourceId?.takeIf { it > 0 }?.let { it to row.id } }) else emptyMap()
  return rows.associate { row ->
    val source = row.sourceId
    val enabled = target != null && source != null &&
      SupLanChannelPrefs.enabled(context, target, source, row.id)
    val bits = permissions[row.id] ?: 0
    row.id to panelFavoriteGrantFor(bits, enabled, SupLanLocalReader.supportsShading(row.function))
  }
}

internal fun panelFavoriteGrantFor(bits: Int, enabled: Boolean, supportsControl: Boolean): PanelFavoriteGrant =
  PanelFavoriteGrant(
    read = enabled && SupLanAccessWire.permits(bits, SupLanAccessWire.READ),
    control = enabled && supportsControl && SupLanAccessWire.permits(bits, SupLanAccessWire.CONTROL),
    enabled = enabled, supported = bits != 0)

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
