package org.supla.android.features.supwall

// SPDX-License-Identifier: GPL-2.0-or-later

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.TextButton
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Card
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import org.supla.android.R
import kotlin.math.roundToInt

internal const val MAX_GRID_ROWS = 12
internal data class GridRect(val x: Int, val y: Int, val w: Int, val h: Int) {
  val bottom get() = y + h
  fun intersects(other: GridRect): Boolean =
    x < other.x + other.w && other.x < x + w && y < other.y + other.h && other.y < y + h
}

internal data class DashboardWidget(
  val id: String,
  val title: String,
  val minWidth: Int,
  val minHeight: Int,
  val defaultWidth: Int,
  val defaultHeight: Int,
  val content: @Composable (Boolean) -> Unit
)

private class GridStore(context: Context) {
  private val prefs = context.getSharedPreferences("supwall_dashboard_v1", Context.MODE_PRIVATE)
  fun enabled(id: String) = prefs.getBoolean("enabled_" + id, id == "weather")
  fun setEnabled(id: String, enabled: Boolean) {
    prefs.edit().putBoolean("enabled_" + id, enabled).apply()
  }
  private fun key(id: String, columns: Int) = "rect_" + columns + "_" + id
  fun load(id: String, columns: Int): GridRect? {
    val values = prefs.getString(key(id, columns), null)?.split(',') ?: return null
    if (values.size != 4) return null
    val numbers = values.map { it.toIntOrNull() ?: return null }
    return GridRect(numbers[0], numbers[1], numbers[2], numbers[3])
  }
  fun save(id: String, columns: Int, rect: GridRect) {
    prefs.edit().putString(key(id, columns), listOf(rect.x, rect.y, rect.w, rect.h).joinToString(",")).apply()
  }
}

private fun valid(rect: GridRect, widget: DashboardWidget, columns: Int): Boolean =
  rect.x >= 0 && rect.y >= 0 && rect.w in widget.minWidth.coerceAtMost(columns)..columns &&
    rect.h in widget.minHeight..MAX_GRID_ROWS && rect.x <= columns - rect.w &&
    rect.y <= MAX_GRID_ROWS - rect.h

private fun firstFree(widget: DashboardWidget, columns: Int, occupied: Collection<GridRect>): GridRect? {
  val w = widget.defaultWidth.coerceIn(widget.minWidth.coerceAtMost(columns), columns)
  val h = widget.defaultHeight.coerceIn(widget.minHeight, MAX_GRID_ROWS)
  for (y in 0..MAX_GRID_ROWS - h) {
    for (x in 0..columns - w) {
      val rect = GridRect(x, y, w, h)
      if (occupied.none { rect.intersects(it) }) return rect
    }
  }
  return null
}

@Composable
internal fun SupWallDashboard(
  modifier: Modifier = Modifier, channels: List<SupWallChannel> = emptyList(), onSaverSettings: () -> Unit = {}
) {
  val context = LocalContext.current
  val store = remember(context) { GridStore(context.applicationContext) }
  val widgets = listOf(DashboardWidget("weather", stringResource(R.string.supwall_weather), 2, 3, 2, 3) { SupWallWeatherTile() }) +
    channels.filter { it.relay || it.light }.map { channel ->
      DashboardWidget(channel.widgetId, channel.name, 1, 2, 1, 2) { editing ->
        if (channel.relay) SupWallRelayTile(channel, editing) else SupWallLightTile(channel, editing)
      }
    }
  val widgetIds = widgets.map { it.id }
  var editing by rememberSaveable { mutableStateOf(false) }
  var choosingChannel by rememberSaveable { mutableStateOf(false) }
  val enabled = remember(store, widgetIds) {
    mutableStateMapOf<String, Boolean>().apply { widgets.forEach { put(it.id, store.enabled(it.id)) } }
  }

  BoxWithConstraints(modifier.fillMaxSize().padding(8.dp)) {
    val columns = if (maxWidth >= 600.dp) 4 else 2
    val cellWidth = maxWidth / columns
    val rowHeight = 104.dp
    val gap = 6.dp
    val density = LocalDensity.current
    val cellWidthPx = with(density) { cellWidth.toPx() }.coerceAtLeast(1f)
    val rowHeightPx = with(density) { rowHeight.toPx() }
    // Keep layouts independent between narrow and wide screens.
    val positions = remember(store, columns, widgetIds) {
      mutableStateMapOf<String, GridRect>().apply {
        widgets.filter { enabled[it.id] == true }.forEach { widget ->
          val saved = store.load(widget.id, columns)
          val rect = saved?.takeIf { valid(it, widget, columns) && values.none(it::intersects) }
            ?: firstFree(widget, columns, values)
          if (rect != null) put(widget.id, rect)
        }
      }
    }

    Column(modifier = Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
      Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
        TextButton(onClick = onSaverSettings) { Text(stringResource(R.string.supwall_saver)) }
        Button(onClick = { editing = !editing }) {
          Text(stringResource(if (editing) R.string.supwall_done else R.string.supwall_edit))
        }
      }
      if (editing) {
        widgets.filter { it.id == "weather" && (enabled[it.id] != true || positions[it.id] == null) }.forEach { widget ->
          val free = store.load(widget.id, columns)?.takeIf {
            valid(it, widget, columns) && positions.values.none(it::intersects)
          } ?: firstFree(widget, columns, positions.values)
          Button(
            enabled = free != null,
            onClick = {
              val rect = free ?: return@Button
              enabled[widget.id] = true
              positions[widget.id] = rect
              store.setEnabled(widget.id, true)
              store.save(widget.id, columns, rect)
            }
          ) { Text(stringResource(R.string.supwall_add_widget, widget.title)) }
        }
      }
      if (editing) {
        val choices = widgets.filter { it.id != "weather" && (enabled[it.id] != true || positions[it.id] == null) }
        Button(onClick = { choosingChannel = true }, enabled = choices.isNotEmpty()) {
          Text(stringResource(R.string.supwall_add_channel))
        }
        if (choosingChannel) {
          AlertDialog(
            onDismissRequest = { choosingChannel = false },
            title = { Text(stringResource(R.string.supwall_add_channel)) },
            text = {
              LazyColumn {
                items(choices, key = { it.id }) { widget ->
                  val free = store.load(widget.id, columns)?.takeIf {
                    valid(it, widget, columns) && positions.values.none(it::intersects)
                  } ?: firstFree(widget, columns, positions.values)
                  val channel = channels.firstOrNull { it.widgetId == widget.id }
                  TextButton(
                    enabled = free != null,
                    onClick = {
                      free?.let {
                        enabled[widget.id] = true
                        positions[widget.id] = it
                        store.setEnabled(widget.id, true)
                        store.save(widget.id, columns, it)
                      }
                      choosingChannel = false
                    }
                  ) {
                    Column(Modifier.fillMaxWidth()) {
                      Text(widget.title)
                      channel?.location?.takeIf { it.isNotBlank() }?.let {
                        Text(it, style = MaterialTheme.typography.bodySmall)
                      }
                    }
                  }
                }
              }
            },
            confirmButton = { TextButton(onClick = { choosingChannel = false }) { Text(stringResource(R.string.supwall_cancel)) } }
          )
        }
      }
      if (positions.isEmpty() && !editing) {
        Text(stringResource(R.string.supwall_no_modules), style = MaterialTheme.typography.bodyMedium)
      }

      val gridColor = MaterialTheme.colorScheme.outlineVariant
      val rows = maxOf(positions.values.maxOfOrNull { it.bottom } ?: 1, if (editing) 6 else 1)
      Column(modifier = Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState())) {
        Box(
          modifier = Modifier.fillMaxWidth().height(rowHeight * rows)
            .drawBehind {
              if (editing) {
                for (col in 0..columns) {
                  val x = col * cellWidthPx
                  drawLine(gridColor, Offset(x, 0f), Offset(x, size.height))
                }
                for (row in 0..rows) {
                  val y = row * rowHeightPx
                  drawLine(gridColor, Offset(0f, y), Offset(size.width, y))
                }
              }
            }
        ) {
          widgets.forEach { widget ->
            val rect = positions[widget.id] ?: return@forEach
            val update: (GridRect) -> Unit = { candidate ->
              if (valid(candidate, widget, columns) &&
                positions.none { (id, other) -> id != widget.id && candidate.intersects(other) }) {
                positions[widget.id] = candidate
              }
            }
            val commit: () -> Unit = {
              positions[widget.id]?.let { store.save(widget.id, columns, it) }
            }
            Card(
              modifier = Modifier
                .offset(x = cellWidth * rect.x + gap / 2, y = rowHeight * rect.y + gap / 2)
                .width((cellWidth * rect.w - gap).coerceAtLeast(1.dp))
                .height(rowHeight * rect.h - gap)
                .then(if (editing) Modifier.border(1.dp, MaterialTheme.colorScheme.primary, RoundedCornerShape(12.dp)) else Modifier)
            ) {
              Column(Modifier.fillMaxSize()) {
                if (editing) {
                  Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                  ) {
                    GridHandle(
                      label = stringResource(R.string.supwall_move),
                      symbol = "⠿", rect = rect, resize = false, cellWidthPx = cellWidthPx,
                      rowHeightPx = rowHeightPx, onUpdate = update, onCommit = commit
                    )
                    Text(widget.title, modifier = Modifier.weight(1f),
                      style = MaterialTheme.typography.labelLarge)
                    GridHandle(
                      label = stringResource(R.string.supwall_resize),
                      symbol = "⤢", rect = rect, resize = true, cellWidthPx = cellWidthPx,
                      rowHeightPx = rowHeightPx, onUpdate = update, onCommit = commit
                    )
                    IconButton(onClick = {
                      commit()
                      enabled[widget.id] = false
                      positions.remove(widget.id)
                      store.setEnabled(widget.id, false)
                    }, modifier = Modifier.semantics {
                      contentDescription = context.getString(R.string.supwall_remove)
                    }) { Text("×") }
                  }
                }
                Box(modifier = Modifier.weight(1f).fillMaxWidth()) { widget.content(editing) }
              }
            }
          }
        }
      }
    }
  }
}

@Composable
private fun GridHandle(
  label: String,
  symbol: String,
  rect: GridRect,
  resize: Boolean,
  cellWidthPx: Float,
  rowHeightPx: Float,
  onUpdate: (GridRect) -> Unit,
  onCommit: () -> Unit
) {
  val latestRect by rememberUpdatedState(rect)
  val latestUpdate by rememberUpdatedState(onUpdate)
  val latestCommit by rememberUpdatedState(onCommit)
  Box(
    modifier = Modifier.size(44.dp)
      .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(8.dp))
      .semantics { contentDescription = label }
      .pointerInput(resize, cellWidthPx, rowHeightPx) {
        var origin = latestRect
        var accumulated = Offset.Zero
        detectDragGestures(
          onDragStart = { origin = latestRect; accumulated = Offset.Zero },
          onDragEnd = { latestCommit() },
          onDragCancel = { latestUpdate(origin) }
        ) { change, amount ->
          change.consume()
          accumulated += amount
          val dx = (accumulated.x / cellWidthPx).roundToInt()
          val dy = (accumulated.y / rowHeightPx).roundToInt()
          latestUpdate(
            if (resize) origin.copy(w = origin.w + dx, h = origin.h + dy)
            else origin.copy(x = origin.x + dx, y = origin.y + dy)
          )
        }
      },
    contentAlignment = Alignment.Center
  ) { Text(symbol, style = MaterialTheme.typography.titleLarge) }
}
