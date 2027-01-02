package org.supla.android.features.supwall

// Port of SUPLA(t)/TouchDashboard.kt; local-only widgets are enabled with their backends.

import android.content.Context
import org.supla.android.features.panelshared.PanelFavoritesPlacement
import org.supla.android.features.panelshared.PanelFavoriteSpan
import android.content.res.Configuration
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.foundation.clickable
import androidx.compose.foundation.border
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.unit.sp
import androidx.compose.material3.Text
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.PowerSettingsNew
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

internal const val DASHBOARD_TILE_PREFS = "local_panel_touch_tiles_v1"
private const val POSITIONS = DASHBOARD_TILE_PREFS
private const val COMPACT_WEATHER_GEOMETRY = "weather_geometry_v3"

internal object DashboardTilePrefs {
  fun alarmsVisible(context: Context): Boolean =
    context.getSharedPreferences(POSITIONS, Context.MODE_PRIVATE).getBoolean("show_alarms", true)

  fun setAlarmsVisible(context: Context, visible: Boolean) {
    context.getSharedPreferences(POSITIONS, Context.MODE_PRIVATE).edit().putBoolean("show_alarms", visible).apply()
  }
}

// The weather card and its draggable bounds use exactly the same geometry.
internal const val WEATHER_WIDE_WIDTH = 480f
internal const val WEATHER_FORECAST_EXTRA = 96f
internal fun weatherWide(width: Float, fontScale: Float): Boolean = width >= WEATHER_WIDE_WIDTH * fontScale
internal fun weatherTileHeight(width: Float, forecast: Boolean, fontScale: Float): Float =
  ((if (weatherWide(width, fontScale)) 104f else 172f) +
    if (forecast) WEATHER_FORECAST_EXTRA else 0f) * fontScale

private data class TileRect(val x: Float, val y: Float, val width: Float, val height: Float)

private fun overlaps(a: TileRect, b: TileRect): Boolean {
  val gap = 4f
  return a.x < b.x + b.width + gap && a.x + a.width + gap > b.x &&
    a.y < b.y + b.height + gap && a.y + a.height + gap > b.y
}

private fun readRect(context: Context, id: String, default: TileRect): TileRect {
  val p = context.getSharedPreferences(POSITIONS, Context.MODE_PRIVATE)
  return TileRect(
    p.getFloat("${id}_x", default.x),
    p.getFloat("${id}_y", default.y),
    p.getFloat("${id}_w", default.width),
    p.getFloat("${id}_h", default.height)
  )
}

private fun saveRect(context: Context, id: String, value: TileRect) {
  context.getSharedPreferences(POSITIONS, Context.MODE_PRIVATE).edit()
    .putFloat("${id}_x", value.x)
    .putFloat("${id}_y", value.y)
    .putFloat("${id}_w", value.width)
    .putFloat("${id}_h", value.height)
    .apply {
      if (id == "weather") putBoolean(COMPACT_WEATHER_GEOMETRY, true)
    }.apply()
}

/**
 * Independent move and resize handles: all Switch/forecast actions remain clickable.
 * Stored values are in dp. The working area is below the alarms, so widgets cannot cover them.
 */
@Composable
private fun MovableTile(
  id: String,
  rect: TileRect,
  boundWidth: Dp,
  boundHeight: Dp,
  minWidth: Dp,
  minHeight: Dp,
  editing: Boolean,
  onRectChanged: (TileRect) -> Unit,
  onRectSaved: () -> Unit,
  minHeightForWidth: ((Float) -> Float)? = null,
  displayYOffset: Dp = 0.dp,
  content: @Composable (Boolean) -> Unit
) {
  val density = LocalDensity.current
  val currentRect = rememberUpdatedState(rect)
  val latestMinHeight = rememberUpdatedState(minHeightForWidth)
  val latestUpdate = rememberUpdatedState(onRectChanged)
  val latestSave = rememberUpdatedState(onRectSaved)
  val maxWidth = boundWidth.value.coerceAtLeast(0f)
  val maxHeight = boundHeight.value
  fun constrain(next: TileRect): TileRect {
    val w = next.width.coerceIn(minWidth.value.coerceAtMost(maxWidth), maxWidth)
    val requiredHeight = latestMinHeight.value?.invoke(w) ?: minHeight.value
    val h = next.height.coerceIn(requiredHeight.coerceAtMost(maxHeight), maxHeight)
    return TileRect(
      next.x.coerceIn(0f, (maxWidth - w).coerceAtLeast(0f)),
      next.y.coerceIn(0f, (maxHeight - h).coerceAtLeast(0f)),
      w, h
    )
  }
  Box(modifier = Modifier
    .offset { IntOffset(with(density) { rect.x.dp.roundToPx() }, with(density) { (rect.y.dp + displayYOffset).roundToPx() }) }
    .width(rect.width.dp).height(rect.height.dp)
    .then(if (!editing) Modifier else Modifier
      .border(1.dp, Color(0xFF23A34C), RoundedCornerShape(12.dp))
      .pointerInput(id, maxWidth, maxHeight) {
        detectDragGestures(
          onDragEnd = { latestSave.value() },
          onDragCancel = { latestSave.value() },
          onDrag = { change, delta ->
            change.consume()
            latestUpdate.value(constrain(currentRect.value.copy(
              x = currentRect.value.x + with(density) { delta.x.toDp().value },
              y = currentRect.value.y + with(density) { delta.y.toDp().value }
            )))
          }
        )
      })
  ) {
    content(rect.width < 350f || rect.height <= 220f)
    if (editing) {
      listOf(
        Triple(Alignment.TopStart, true, true),
        Triple(Alignment.TopEnd, false, true),
        Triple(Alignment.BottomStart, true, false),
        Triple(Alignment.BottomEnd, false, false)
      ).forEach { (corner, left, top) ->
        Box(
          modifier = Modifier.align(corner).size(24.dp)
            .clip(RoundedCornerShape(6.dp))
            .background(Color(0xFF138D42))
            .pointerInput(id, corner, maxWidth, maxHeight) {
              detectDragGestures(
                onDragEnd = { latestSave.value() },
                onDragCancel = { latestSave.value() },
                onDrag = { change, delta ->
                  change.consume()
                  val dx = with(density) { delta.x.toDp().value }
                  val dy = with(density) { delta.y.toDp().value }
                  val next = TileRect(
                    if (left) currentRect.value.x + dx else currentRect.value.x,
                    if (top) currentRect.value.y + dy else currentRect.value.y,
                    currentRect.value.width + (if (left) -dx else dx),
                    currentRect.value.height + (if (top) -dy else dy)
                  )
                  if (next.width >= minWidth.value && next.height >= minHeight.value) {
                    latestUpdate.value(constrain(next))
                  }
                }
              )
            },
          contentAlignment = Alignment.Center
        ) { Text("◢", color = Color.White, fontSize = 14.sp) }
      }
    }
  }
}

@Composable
internal fun TouchDashboard(
  showWeather: Boolean,
  showAlarms: Boolean,
  availableHeight: Dp,
  weatherRefreshToken: Int,
  editMode: Boolean,
  indoorTemperature: String?,
  indoorHumidity: String?,
  outdoorTemperature: String?,
  outdoorHumidity: String?,
  alarmLabel: String?,
  hasActiveAlarm: Boolean,
  hasUnacknowledgedAlarm: Boolean,
  alarmOnline: Boolean,
  onOpenAlarms: () -> Unit
) {
  val context = LocalContext.current
  val portrait = LocalConfiguration.current.orientation == Configuration.ORIENTATION_PORTRAIT
  val widgetPrefs = remember(context) { context.getSharedPreferences(POSITIONS, Context.MODE_PRIVATE) }
  var forecastShown by remember {
    // The compact layout starts collapsed once on upgrade; subsequent choices are retained.
    mutableStateOf(widgetPrefs.getBoolean(COMPACT_WEATHER_GEOMETRY, false) && WeatherService.showForecast(context))
  }
  val fontScale = LocalDensity.current.fontScale.coerceAtLeast(1f)
  // Reserve only enough vertical space for the actual cards, not the old
  // invisible forecast area. On short screens the dashboard can scroll.
  val canvasHeight = availableHeight.coerceAtLeast(
    ((if (showWeather) weatherTileHeight(0f, forecastShown, fontScale) else 0f) +
      (if (showAlarms) 124f else 0f)).coerceAtLeast(200f).dp)
  fun requiredHeight(id: String, width: Float): Float =
    if (id == "weather") weatherTileHeight(width, forecastShown, fontScale) else 105f

  Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(5.dp)) {
    val gridColor = MaterialTheme.colorScheme.outline.copy(alpha = .23f)
    BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
      val maxW = maxWidth
      val space = maxW.value
      val defaults = linkedMapOf(
        "weather" to TileRect(0f, 0f, space, requiredHeight("weather", space)),
        "alarms" to TileRect(0f, 0f, space.coerceAtMost(300f), 120f)
      )
      val active = buildSet {
        if (showWeather) add("weather")
        if (showAlarms) add("alarms")
      }
      // Keep user-defined coordinates across theme changes and composition restarts.
      // The one-time compact weather migration uses the full-width default;
      // other cards retain their saved coordinates unless they overlap.
      val positions = remember(context, space, canvasHeight.value, portrait, fontScale) {
        mutableStateMapOf<String, TileRect>().apply {
          defaults.forEach { (key, default) ->
            val migratingWeather = key == "weather" && !widgetPrefs.getBoolean(COMPACT_WEATHER_GEOMETRY, false)
            val saved = if (migratingWeather) default else readRect(context, key, default)
            val minW = if (key == "weather") 245f else if (key == "alarms") 145f else 135f
            val w = saved.width.coerceIn(minW.coerceAtMost(space), space)
            val minH = requiredHeight(key, w)
            val h = saved.height.coerceIn(minH.coerceAtMost(canvasHeight.value), canvasHeight.value)
            val clamped = TileRect(
              saved.x.coerceIn(0f, (space - w).coerceAtLeast(0f)),
              saved.y.coerceIn(0f, (canvasHeight.value - h).coerceAtLeast(0f)),
              w, h
            )
            val weather = get("weather")
            val result = if (key == "alarms" && !widgetPrefs.contains("alarms_x") &&
              weather != null && showWeather) {
              val right = weather.x + weather.width + 4f
              if (right + w <= space) clamped.copy(x = right, y = weather.y.coerceAtMost(canvasHeight.value - h))
              else clamped.copy(y = (weather.y + weather.height + 4f).coerceAtMost(canvasHeight.value - h))
            } else clamped
            put(key, result)
          }
        }
      }
      // Re-enabling or rotating may cause a collision after bounds are
      // clamped. Keep weather in place; only relocate the alarm if necessary.
      LaunchedEffect(active, space, canvasHeight.value) {
        val migratingWeather = showWeather && space > 0f &&
          !widgetPrefs.getBoolean(COMPACT_WEATHER_GEOMETRY, false)
        if (migratingWeather) {
          forecastShown = false
          positions["weather"] = defaults.getValue("weather").copy(height = weatherTileHeight(space, false, fontScale))
          WeatherService.setShowForecast(context, false)
          saveRect(context, "weather", positions.getValue("weather"))
        }
        listOf("alarms").filter { it in active }.forEach { id ->
          val current = positions[id] ?: return@forEach
          if (positions.any { (other, area) ->
              other != id && other in active && overlaps(area, current)
            }) {
            val step = 4f
            val columns = ((space - current.width).coerceAtLeast(0f) / step).toInt() + 1
            val rows = ((canvasHeight.value - current.height).coerceAtLeast(0f) / step).toInt() + 1
            var found = false
            for (row in 0 until rows) {
              if (found) break
              for (col in 0 until columns) {
                val proposed = current.copy(x = col * step, y = row * step)
                if (positions.none { (other, area) ->
                    other != id && other in active && overlaps(area, proposed)
                  }) {
                  positions[id] = proposed
                  found = true
                  break
                }
              }
            }
          }
        }
      }
      fun update(id: String, next: TileRect) {
        fun isFree(rect: TileRect) = rect.x >= 0f && rect.y >= 0f &&
          rect.x + rect.width <= space && rect.y + rect.height <= canvasHeight.value &&
          positions.none { (other, rectangle) ->
            other != id && other in active && overlaps(rectangle, rect)
          }
        if (isFree(next)) {
          positions[id] = next
        } else {
          // Sliding along a neighbouring tile is smoother than rejecting both axes.
          val previous = positions.getValue(id)
          val horizontal = next.copy(y = previous.y)
          val vertical = next.copy(x = previous.x)
          if (isFree(horizontal)) positions[id] = horizontal
          else if (isFree(vertical)) positions[id] = vertical
        }
      }
      fun saveAligned(id: String) {
        val current = positions.getValue(id)
        fun snap(value: Float) = kotlin.math.round(value / 4f) * 4f
        val width = snap(current.width).coerceAtLeast(if (id == "weather") 245f else 145f)
        val candidate = current.copy(
          x = snap(current.x), y = snap(current.y), width = width,
          height = snap(current.height).coerceAtLeast(requiredHeight(id, width))
        )
        val fits = candidate.x >= 0f && candidate.y >= 0f &&
          candidate.x + candidate.width <= space &&
          candidate.y + candidate.height <= canvasHeight.value &&
          positions.none { (other, area) ->
            other != id && other in active && overlaps(candidate, area)
          }
        if (fits) positions[id] = candidate
        saveRect(context, id, positions.getValue(id))
      }
      // Favorites occupies a full-width insertion slot between existing rows.
      // Its measured height shifts only their display positions.
      val occupied = active.mapNotNull { positions[it] }.maxOfOrNull { it.y + it.height } ?: 0f
      val visibleHeight = if (editMode) canvasHeight else occupied.coerceIn(0f, canvasHeight.value).dp
      val spans = active.mapNotNull { id ->
        positions[id]?.let { PanelFavoriteSpan(id, it.y, it.y + it.height) }
      }
      PanelFavoritesPlacement(visibleHeight, spans, editMode) { physicalHeight, insertAt, shift ->
        fun displayOffset(id: String): Dp =
          if (positions.getValue(id).y >= insertAt.value) shift else 0.dp
        Box(Modifier.fillMaxWidth().height(physicalHeight)
          .drawBehind {
          if (editMode) {
            val step = 16.dp.toPx()
            var x = step
            while (x < size.width) {
              drawLine(gridColor, Offset(x, 0f), Offset(x, size.height), 0.7.dp.toPx())
              x += step
            }
            var y = step
            while (y < size.height) {
              drawLine(gridColor, Offset(0f, y), Offset(size.width, y), 0.7.dp.toPx())
              y += step
            }
          }
        }) {
          if (showAlarms) {
            MovableTile("alarms", positions.getValue("alarms"), maxW, canvasHeight, 145.dp, 105.dp, editMode,
              displayYOffset = displayOffset("alarms"),
              onRectChanged = { update("alarms", it) }, onRectSaved = { saveAligned("alarms") }
            ) {
              DashboardAlarmSummary(alarmLabel, hasActiveAlarm, hasUnacknowledgedAlarm, alarmOnline,
                if (editMode) null else onOpenAlarms)
            }
          }
          if (showWeather) {
            MovableTile("weather", positions.getValue("weather"), maxW, canvasHeight, 245.dp, 104.dp, editMode,
              displayYOffset = displayOffset("weather"),
              onRectChanged = { update("weather", it) },
              onRectSaved = { saveAligned("weather") },
              minHeightForWidth = { requiredHeight("weather", it) }
            ) {
              WeatherContent(weatherRefreshToken, forecastShown, indoorTemperature, indoorHumidity,
                outdoorTemperature, outdoorHumidity,
                onToggleForecast = {
                  val current = positions.getValue("weather")
                  val nextShown = !forecastShown
                  val extra = WEATHER_FORECAST_EXTRA * fontScale
                  val newHeight = if (nextShown) current.height + extra else
                    (current.height - extra).coerceAtLeast(weatherTileHeight(current.width, false, fontScale))
                  val next = current.copy(height = newHeight)
                  val fits = !nextShown || (next.y + next.height <= canvasHeight.value &&
                    positions.none { (id, rect) -> id != "weather" && id in active && overlaps(next, rect) })
                  if (fits) {
                    forecastShown = nextShown
                    positions["weather"] = next
                    saveRect(context, "weather", next)
                    WeatherService.setShowForecast(context, nextShown)
                  }
                  fits
                })
            }
          }
        }
      }
    }
  }
}

@Composable
private fun DashboardAlarmSummary(
  alarmLabel: String?,
  hasActiveAlarm: Boolean,
  hasUnacknowledgedAlarm: Boolean,
  online: Boolean,
  onOpen: (() -> Unit)?
) {
  // A past, unacknowledged alarm stays red even after the active state clears.
  val warning = hasActiveAlarm || hasUnacknowledgedAlarm
  val dark = MaterialTheme.colorScheme.background.luminance() < 0.5f
  val color = if (!warning && !online) MaterialTheme.colorScheme.onSurfaceVariant else if (dark) {
    if (warning) Color(0xFFFF858A) else Color(0xFF65D997)
  } else {
    if (warning) Color(0xFFB5262D) else Color(0xFF137E3E)
  }
  // Normal state matches the other dashboard cards in both themes.
  // Alarm warnings retain a distinct red background.
  val bg = if (!warning) (if (dark) Color(0xFF2B3035) else MaterialTheme.colorScheme.surface)
    else if (dark) Color(0xFF44272D) else Color(0xFFF9E1E3)
  Card(
    modifier = Modifier.fillMaxSize().then(if (onOpen != null) Modifier.clickable { onOpen() } else Modifier),
    colors = CardDefaults.cardColors(containerColor = bg),
    elevation = CardDefaults.cardElevation(defaultElevation = 4.dp)
  ) {
    Row(
      modifier = Modifier.fillMaxSize().padding(12.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
      Box(modifier = Modifier.size(48.dp), contentAlignment = Alignment.Center) {
        Icon(
          imageVector = Icons.Default.Shield,
          contentDescription = if (warning) "Alarm" else if (online) "Brak aktywnych alarmów" else "Brak połączenia",
          tint = color, modifier = Modifier.fillMaxSize()
        )
        Text(if (warning) "!" else if (online) "✓" else "–", color = Color.White,
          fontSize = 23.sp, fontWeight = FontWeight.Bold)
      }
      Column(modifier = Modifier.weight(1f),
        verticalArrangement = Arrangement.Center) {
        Text("ALARMY", style = MaterialTheme.typography.titleLarge,
          fontWeight = FontWeight.Bold, color = color)
        Text(
          when {
            hasActiveAlarm -> "Alarm aktywny!"
            hasUnacknowledgedAlarm -> "Alarm do potwierdzenia"
            !online -> "Brak nasłuchu"
            else -> "OK"
          },
          style = MaterialTheme.typography.bodyMedium,
          fontWeight = FontWeight.Bold, color = color)
        if (warning && alarmLabel != null) {
          Text(alarmLabel, style = MaterialTheme.typography.bodySmall,
            color = color, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
      }
    }
  }
}
