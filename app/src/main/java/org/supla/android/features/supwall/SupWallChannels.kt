package org.supla.android.features.supwall

// SPDX-License-Identifier: GPL-2.0-or-later
// SupWall uses the existing SUPLA channel database and action use cases.

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import io.reactivex.rxjava3.android.schedulers.AndroidSchedulers
import io.reactivex.rxjava3.schedulers.Schedulers
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.rx3.await
import kotlinx.coroutines.rx3.awaitFirstOrNull
import kotlinx.coroutines.withContext
import org.supla.android.core.networking.suplaclient.SuplaClientProvider
import org.supla.android.core.shared.invoke
import org.supla.android.data.source.ChannelRepository
import org.supla.android.data.source.local.entity.complex.ChannelDataEntity
import org.supla.android.data.source.local.entity.complex.shareable
import org.supla.android.usecases.channel.ButtonType
import org.supla.android.usecases.channel.ChannelActionUseCase
import org.supla.android.usecases.channel.GetChannelValueUseCase
import org.supla.android.usecases.client.ExecuteRgbwActionUseCase
import org.supla.android.lib.actions.SubjectType
import org.supla.core.shared.data.model.general.SuplaFunction
import org.supla.core.shared.usecase.GetCaptionUseCase
import timber.log.Timber

@EntryPoint
@InstallIn(SingletonComponent::class)
interface SupWallChannelEntryPoint {
  fun channelRepository(): ChannelRepository
  fun channelAction(): ChannelActionUseCase
  fun rgbwAction(): ExecuteRgbwActionUseCase
  fun suplaClientProvider(): SuplaClientProvider
  fun captionUseCase(): GetCaptionUseCase
  fun channelValue(): GetChannelValueUseCase
}

internal fun supWallChannelEntryPoint(context: Context): SupWallChannelEntryPoint =
  EntryPointAccessors.fromApplication(context.applicationContext, SupWallChannelEntryPoint::class.java)

internal data class SupWallChannel(val entity: ChannelDataEntity, val name: String) {
  val widgetId: String get() = "channel:${entity.profileId}:${entity.remoteId}"
  val location: String get() = entity.locationCaption
  val online: Boolean get() = entity.status.online
  val relay: Boolean get() = entity.function in setOf(
    SuplaFunction.POWER_SWITCH, SuplaFunction.LIGHTSWITCH, SuplaFunction.STAIRCASE_TIMER,
    SuplaFunction.PUMP_SWITCH, SuplaFunction.HEAT_OR_COLD_SOURCE_SWITCH
  )
  val white: Boolean get() = entity.function in setOf(
    SuplaFunction.DIMMER, SuplaFunction.DIMMER_CCT, SuplaFunction.DIMMER_AND_RGB_LIGHTING, SuplaFunction.DIMMER_CCT_AND_RGB
  )
  val cct: Boolean get() = entity.function in setOf(SuplaFunction.DIMMER_CCT, SuplaFunction.DIMMER_CCT_AND_RGB)
  val rgb: Boolean get() = entity.function in setOf(
    SuplaFunction.RGB_LIGHTING, SuplaFunction.DIMMER_AND_RGB_LIGHTING, SuplaFunction.DIMMER_CCT_AND_RGB
  )
  val light: Boolean get() = white || rgb
  val lightValue get() = entity.channelValueEntity.asRgbwwValue()
  val on: Boolean get() = if (light) {
    (white && lightValue.brightness > 0) || (rgb && lightValue.colorBrightness > 0)
  } else entity.channelValueEntity.asRelayValue().on
}

@Composable
internal fun rememberSupWallChannels(active: Boolean, profileId: Long? = null): List<SupWallChannel> {
  val context = LocalContext.current.applicationContext
  val entryPoint = remember(context) { supWallChannelEntryPoint(context) }
  var channels by remember(entryPoint, active, profileId) { mutableStateOf(emptyList<SupWallChannel>()) }
  DisposableEffect(entryPoint, active, profileId) {
    val subscription = if (active) (profileId?.let { entryPoint.channelRepository().findObservableList(it) }
      ?: entryPoint.channelRepository().findObservableList())
      .subscribeOn(Schedulers.io())
      .map { list ->
        list.map { channel ->
          val name = runCatching { entryPoint.captionUseCase().invoke(channel.shareable)(context) }.getOrDefault(channel.caption)
          SupWallChannel(channel, name.ifBlank { "Kanał #${channel.remoteId}" })
        }
      }
      .distinctUntilChanged()
      .observeOn(AndroidSchedulers.mainThread())
      .subscribe({ channels = it }, { error ->
        Timber.w(error, "Unable to observe SupWall channels")
        channels = emptyList()
      }) else null
    onDispose { subscription?.dispose() }
  }
  return channels
}

/** Recheck the active account and channel immediately before sending a command. */
internal suspend fun SupWallChannelEntryPoint.requireCurrent(channel: SupWallChannel): ChannelDataEntity {
  val current = channelRepository().findChannelDataEntity(channel.entity.remoteId).awaitFirstOrNull()
  check(current != null && current.profileId == channel.entity.profileId &&
    current.function == channel.entity.function && current.status.online &&
    suplaClientProvider().provide()?.registered() == true)
  return current
}

internal suspend fun SupWallChannelEntryPoint.setRelay(channel: SupWallChannel, on: Boolean) = withContext(Dispatchers.IO) {
  check(channel.relay)
  requireCurrent(channel)
  channelAction()(channel.entity.remoteId, if (on) ButtonType.RIGHT else ButtonType.LEFT).await()
}

internal suspend fun SupWallChannelEntryPoint.setLightPower(channel: SupWallChannel, on: Boolean) = withContext(Dispatchers.IO) {
  check(channel.light)
  requireCurrent(channel)
  channelAction()(channel.entity.remoteId, if (on) ButtonType.RIGHT else ButtonType.LEFT).await()
}

internal suspend fun SupWallChannelEntryPoint.setLightValues(
  channel: SupWallChannel, brightness: Int? = null, cct: Int? = null,
  rgbBrightness: Int? = null, color: Long? = null
) = withContext(Dispatchers.IO) {
  check(channel.light && (brightness == null || channel.white) &&
    (cct == null || channel.cct) && (rgbBrightness == null && color == null || channel.rgb))
  requireCurrent(channel)
  rgbwAction()(
    type = SubjectType.CHANNEL, remoteId = channel.entity.remoteId, color = color,
    brightness = brightness?.coerceIn(0, 100)?.toShort(),
    colorBrightness = rgbBrightness?.coerceIn(0, 100)?.toShort(),
    cct = cct?.coerceIn(0, 100)?.toShort()
  ).await()
}
