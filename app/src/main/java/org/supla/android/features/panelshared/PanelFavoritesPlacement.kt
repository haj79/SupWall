package org.supla.android.features.panelshared

// SPDX-License-Identifier: GPL-2.0-or-later

import android.content.Context
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlin.math.roundToInt

internal data class PanelFavoriteSpan(val id: String, val top: Float, val bottom: Float)
internal data class PanelFavoriteSlot(val anchor: String, val y: Float)

/** Treat tiles that occupy overlapping vertical bands as one row. A full-width
 * favorites card can be inserted between rows without covering any tile.
 * Existing tile coordinates remain in the original (unshifted) canvas. */
internal fun panelFavoriteSlots(spans: List<PanelFavoriteSpan>): List<PanelFavoriteSlot> {
  val ordered = spans.filter { it.bottom > it.top }.sortedWith(compareBy({ it.top }, { it.id }))
  if (ordered.isEmpty()) return listOf(PanelFavoriteSlot("end", 0f))
  val slots = mutableListOf(PanelFavoriteSlot("top", 0f))
  var bottom = ordered.first().bottom
  for (span in ordered.drop(1)) {
    if (span.top >= bottom) {
      // The next row is entirely below the preceding row. Anchor to its
      // stable tile ID, rather than a pixel displacement or a row index.
      slots.add(PanelFavoriteSlot("before:${span.id}", span.top))
    }
    bottom = maxOf(bottom, span.bottom)
  }
  slots.add(PanelFavoriteSlot("end", bottom))
  return slots
}

/** The measured favorite height is added only to the displayed canvas. It is
 * never persisted as a tile height, and no existing tile's x/y is overwritten. */
@Composable
internal fun PanelFavoritesPlacement(
  baseHeight: Dp,
  spans: List<PanelFavoriteSpan>,
  editing: Boolean,
  canvas: @Composable (physicalHeight: Dp, insertAt: Dp, shift: Dp) -> Unit
) {
  val context = LocalContext.current
  val prefs = remember(context) { context.getSharedPreferences("local_panel_touch_tiles_v1", Context.MODE_PRIVATE) }
  var anchor by remember(prefs) { mutableStateOf(prefs.getString("favorites_anchor_v1", "end") ?: "end") }
  val slots = remember(spans) { panelFavoriteSlots(spans) }
  val index = slots.indexOfFirst { it.anchor == anchor }.takeIf { it >= 0 } ?: slots.lastIndex
  val current = slots[index]
  val move: (Int) -> Unit = { delta ->
    val next = (index + delta).coerceIn(0, slots.lastIndex)
    if (next != index) {
      anchor = slots[next].anchor
      prefs.edit().putString("favorites_anchor_v1", anchor).apply()
    }
  }

  SubcomposeLayout(Modifier.fillMaxWidth()) { constraints ->
    val width = constraints.maxWidth
    val favorite = subcompose("favorites") {
      Box(Modifier.fillMaxWidth()) {
        PanelFavorites(editing = editing, moveControls = if (editing) {
          { PanelFavoriteMoveControls(index > 0, index < slots.lastIndex, move) }
        } else null)
      }
    }.single().measure(Constraints(minWidth = width, maxWidth = width))
    val gap = if (favorite.height > 0) 5.dp.roundToPx() else 0
    val shiftPx = if (favorite.height > 0) favorite.height + gap * 2 else 0
    val basePx = baseHeight.roundToPx().coerceAtLeast(0)
    val insertPx = current.y.dp.roundToPx().coerceIn(0, basePx)
    val total = basePx + shiftPx
    val back = subcompose("canvas") {
      canvas(total.toDp(), current.y.dp, shiftPx.toDp())
    }.single().measure(Constraints.fixed(width, total))
    layout(width, constraints.constrainHeight(total)) {
      back.placeRelative(0, 0)
      favorite.placeRelative(0, insertPx + gap)
    }
  }
}

@Composable
private fun PanelFavoriteMoveControls(canUp: Boolean, canDown: Boolean, onMove: (Int) -> Unit) {
  val latestMove by rememberUpdatedState(onMove)
  val density = LocalDensity.current
  Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.SpaceBetween) {
    TextButton(enabled = canUp, onClick = { onMove(-1) }) { Text("↑ Wyżej") }
    Box(modifier = Modifier.size(width = 64.dp, height = 48.dp)
      .semantics { contentDescription = "Przeciągnij Ulubione w górę lub w dół" }
      .pointerInput(density) {
        var distance = 0f
        detectVerticalDragGestures(
          onDragStart = { distance = 0f },
          onDragEnd = {
            val threshold = with(density) { 40.dp.toPx() }
            if (abs(distance) >= threshold) {
              val rows = (abs(distance) / threshold).roundToInt().coerceAtLeast(1)
              latestMove(if (distance < 0) -rows else rows)
            }
          },
          onDragCancel = { distance = 0f },
          onVerticalDrag = { change, amount -> change.consume(); distance += amount })
      }, contentAlignment = Alignment.Center) {
      Text("↕", style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.primary)
    }
    TextButton(enabled = canDown, onClick = { onMove(1) }) { Text("Niżej ↓") }
  }
}
