package org.supla.android.features.supwall

// Port of SUPLA(t)/TouchDashboard.kt; local-only widgets are enabled with their backends.

import android.content.Context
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
import androidx.compose.material3.Checkbox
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

private const val POSITIONS = "local_panel_touch_tiles_v1"

private data class TileRect(val x: Float, val y: Float, val width: Float, val height: Float)

private fun overlaps(a: TileRect, b: TileRect): Boolean {
  val gap = 6f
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
    .apply()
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
  content: @Composable (Boolean) -> Unit
) {
  val density = LocalDensity.current
  val currentRect = rememberUpdatedState(rect)
  val maxWidth = boundWidth.value.coerceAtLeast(0f)
  val maxHeight = boundHeight.value
  fun constrain(next: TileRect): TileRect {
    val w = next.width.coerceIn(minWidth.value.coerceAtMost(maxWidth), maxWidth)
    val h = next.height.coerceIn(minHeight.value.coerceAtMost(maxHeight), maxHeight)
    return TileRect(
      next.x.coerceIn(0f, (maxWidth - w).coerceAtLeast(0f)),
      next.y.coerceIn(0f, (maxHeight - h).coerceAtLeast(0f)),
      w, h
    )
  }
  Box(modifier = Modifier
    .offset { IntOffset(with(density) { rect.x.dp.roundToPx() }, with(density) { rect.y.dp.roundToPx() }) }
    .width(rect.width.dp).height(rect.height.dp)
    .then(if (!editing) Modifier else Modifier
      .border(1.dp, Color(0xFF23A34C), RoundedCornerShape(12.dp))
      .pointerInput(id, maxWidth, maxHeight) {
        detectDragGestures(
          onDragEnd = onRectSaved,
          onDragCancel = onRectSaved,
          onDrag = { change, delta ->
            change.consume()
            onRectChanged(constrain(currentRect.value.copy(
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
            .pointerInput(id, corner) {
              detectDragGestures(
                onDragEnd = onRectSaved,
                onDragCancel = onRectSaved,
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
                    onRectChanged(constrain(next))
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
  // Hardware IN/OUT stays in Pro; the alarm summary is a real Lite widget.
  val allowed = listOf("weather", "alarms")
  var shown by remember {
    mutableStateOf(allowed.filter { widgetPrefs.getBoolean("show_$it", true) }.toSet())
  }
  // New alarm tiles must not cover an existing, resized weather tile.
  val initialAlarmSpace = if ("alarms" in shown && showWeather && "weather" in shown &&
    !widgetPrefs.contains("alarms_x")) {
    widgetPrefs.getFloat("weather_y", 0f) +
      widgetPrefs.getFloat("weather_h", if (portrait) 200f else 300f) + 128f
  } else 200f
  val canvasHeight = availableHeight.coerceAtLeast(initialAlarmSpace.dp)
  fun setShown(id: String, enabled: Boolean) {
    shown = if (enabled) shown + id else shown - id
    widgetPrefs.edit().putBoolean("show_$id", enabled).apply()
  }

  Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(5.dp)) {
    if (editMode) {
      Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        allowed.forEach { id ->
          val name = when(id) {
            "weather" -> "Pogoda"
            "alarms" -> "Alarmy"
            "relay_1" -> "OUT1"
            else -> "OUT2"
          }
          Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.weight(1f)) {
            Checkbox(checked = id in shown, onCheckedChange = { setShown(id, it) })
            Text(name, style = MaterialTheme.typography.labelSmall)
          }
        }
      }
    }
    val gridColor = MaterialTheme.colorScheme.outline.copy(alpha = .23f)
    BoxWithConstraints(modifier = Modifier.fillMaxWidth().height(canvasHeight)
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
      val maxW = maxWidth
      val space = maxW.value
      val weatherWidth = space.coerceAtMost(600f)
      val defaults = linkedMapOf(
        "weather" to TileRect(0f, 0f, weatherWidth, if (portrait) 200f else 300f),
        "alarms" to TileRect(0f, 0f, space.coerceAtMost(300f), 120f)
      )
      val active = shown.filter { it != "weather" || showWeather }.toSet()
      // Keep user-defined coordinates across theme changes and composition restarts.
      // Only clamp to real canvas bounds; never auto-rearrange or persist a new
      // position when the UI is recreated (e.g. dark/light mode switch).
      val positions = remember(context, space, canvasHeight.value, portrait) {
        mutableStateMapOf<String, TileRect>().apply {
          defaults.forEach { (key, default) ->
            val saved = readRect(context, key, default)
            val minW = if (key == "weather") 245f else if (key == "alarms") 145f else 135f
            val minH = if (key == "weather") 170f else if (key == "alarms") 105f else 110f
            val w = saved.width.coerceIn(minW.coerceAtMost(space), space)
            val h = saved.height.coerceIn(minH.coerceAtMost(canvasHeight.value), canvasHeight.value)
            val clamped = TileRect(
              saved.x.coerceIn(0f, (space - w).coerceAtLeast(0f)),
              saved.y.coerceIn(0f, (canvasHeight.value - h).coerceAtLeast(0f)),
              w, h
            )
            val weather = get("weather")
            val result = if (key == "alarms" && !widgetPrefs.contains("alarms_x") &&
              weather != null && showWeather && "weather" in shown) {
              val right = weather.x + weather.width + 8f
              if (right + w <= space) clamped.copy(x = right, y = weather.y.coerceAtMost(canvasHeight.value - h))
              else clamped.copy(y = (weather.y + weather.height + 8f).coerceAtMost(canvasHeight.value - h))
            } else clamped
            put(key, result)
          }
        }
      }
      // Re-enabling a previously hidden tile may require a temporary free
      // location. Do not run this on initial composition / theme recreation,
      // and do not overwrite the user's saved arrangement.
      var previousActive by remember { mutableStateOf(active) }
      LaunchedEffect(active) {
        val newlyShown = active - previousActive
        previousActive = active
        newlyShown.forEach { id ->
          val current = positions[id] ?: return@forEach
          if (positions.any { (other, area) ->
              other != id && other in active && overlaps(area, current)
            }) {
            val step = 8f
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
        fun isFree(rect: TileRect) = positions.none { (other, rectangle) ->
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
        fun snap(value: Float) = kotlin.math.round(value / 8f) * 8f
        val candidate = current.copy(
          x = snap(current.x), y = snap(current.y),
          width = snap(current.width).coerceAtLeast(if (id == "weather") 245f else if (id == "alarms") 145f else 135f),
          height = snap(current.height).coerceAtLeast(if (id == "weather") 170f else if (id == "alarms") 105f else 110f)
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
      if ("alarms" in shown) {
        MovableTile("alarms", positions.getValue("alarms"), maxW, canvasHeight, 145.dp, 105.dp, editMode,
          onRectChanged = { update("alarms", it) }, onRectSaved = { saveAligned("alarms") }
        ) {
          DashboardAlarmSummary(alarmLabel, hasActiveAlarm, hasUnacknowledgedAlarm, alarmOnline,
            if (editMode) null else onOpenAlarms)
        }
      }
      if (showWeather && "weather" in shown) {
        MovableTile("weather", positions.getValue("weather"), maxW, canvasHeight, 245.dp, 170.dp, editMode,
          onRectChanged = { update("weather", it) },
          onRectSaved = { saveAligned("weather") }
        ) { compact ->
          WeatherContent(weatherRefreshToken, compact, indoorTemperature, indoorHumidity,
            outdoorTemperature, outdoorHumidity)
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
