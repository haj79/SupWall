package org.supla.android.features.supwall

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.Canvas
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.border
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Hub
import androidx.compose.material.icons.filled.Lightbulb
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material.icons.filled.Cable
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material.icons.filled.Devices
import androidx.compose.material3.Icon
import androidx.compose.ui.res.painterResource
import org.supla.android.R
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.clickable
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.RadioButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.sp
import kotlin.math.abs

/** Standalone three-branch Matter mark from the badge on the Cloud socket artwork. */
@Composable
private fun MatterMarkIcon(size: androidx.compose.ui.unit.Dp, color: Color) {
  Canvas(modifier = Modifier.size(size)) {
    val unit = this.size.minDimension / 100f
    val markColor = color
    fun strokePath(path: Path, width: Float = 8f) {
      drawPath(path, markColor, style = Stroke(width = width * unit, cap = StrokeCap.Round))
    }
    // Upright arm and its curved shoulders.
    drawLine(markColor, Offset(50f * unit, 9f * unit),
      Offset(50f * unit, 40f * unit), strokeWidth = 8f * unit, cap = StrokeCap.Round)
    strokePath(Path().apply {
      moveTo(25f * unit, 29f * unit)
      cubicTo(42f * unit, 43f * unit, 58f * unit, 43f * unit, 75f * unit, 29f * unit)
    }, 9f)
    // Three symmetric branching arms, no outer socket or badge ring.
    strokePath(Path().apply {
      moveTo(17f * unit, 52f * unit)
      cubicTo(43f * unit, 60f * unit, 43f * unit, 74f * unit, 43f * unit, 92f * unit)
    }, 10f)
    strokePath(Path().apply {
      moveTo(83f * unit, 52f * unit)
      cubicTo(57f * unit, 60f * unit, 57f * unit, 74f * unit, 57f * unit, 92f * unit)
    }, 10f)
    drawLine(markColor, Offset(9f * unit, 81f * unit),
      Offset(32f * unit, 66f * unit), strokeWidth = 8f * unit, cap = StrokeCap.Round)
    drawLine(markColor, Offset(91f * unit, 81f * unit),
      Offset(68f * unit, 66f * unit), strokeWidth = 8f * unit, cap = StrokeCap.Round)
  }
}

/** Monochrome LED frame with discrete diodes, matching the second approved icon. */
@Composable
private fun PanelLedFrameIcon(size: androidx.compose.ui.unit.Dp) {
  Canvas(modifier = Modifier.size(size)) {
    val unit = this.size.minDimension / 80f
    val black = Color.Black
    val topLeft = Offset(11f * unit, 12f * unit)
    val frameSize = Size(58f * unit, 56f * unit)
    val corner = CornerRadius(4f * unit)
    drawRoundRect(Color.White, topLeft, frameSize, corner)
    drawRoundRect(black, topLeft, frameSize, corner,
      style = Stroke(width = 2.5f * unit))
    drawRoundRect(black, Offset(19f * unit, 20f * unit),
      Size(42f * unit, 40f * unit), CornerRadius(2f * unit),
      style = Stroke(width = 1.5f * unit))
    for (x in listOf(23f, 34f, 45f, 56f)) {
      drawCircle(black, 2.1f * unit, Offset(x * unit, 15.8f * unit))
      drawCircle(black, 2.1f * unit, Offset(x * unit, 64.2f * unit))
    }
    for (y in listOf(27f, 40f, 53f)) {
      drawCircle(black, 2.1f * unit, Offset(14.8f * unit, y * unit))
      drawCircle(black, 2.1f * unit, Offset(65.2f * unit, y * unit))
    }
  }
}

internal object PanelNavigationPrefs {
  private const val PREFS = "local_panel_nav_layout_v1"
  fun isVertical(context: Context): Boolean = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("vertical", false)
  fun setVertical(context: Context, value: Boolean) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("vertical", value).apply()
  fun sidebarWidth(context: Context): Int = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt("sidebar_width", 150).coerceIn(108, 240)
  fun setSidebarWidth(context: Context, width: Int) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putInt("sidebar_width", width.coerceIn(108, 240)).apply()
  fun tileHeight(context: Context): Int = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt("vertical_tile_height", 64).coerceIn(48, 136)
  fun setTileHeight(context: Context, height: Int) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putInt("vertical_tile_height", height.coerceIn(48, 136)).apply()
}

@Composable
internal fun PanelNavigationTabs(
  vertical: Boolean,
  editing: Boolean,
  sidebarWidth: Int,
  tileHeight: Int,
  onSidebarWidthChanged: (Int) -> Unit,
  onTileHeightChanged: (Int) -> Unit,
  order: List<Int>,
  visibleIds: List<Int>,
  selectedPage: Int,
  onSelected: (Int) -> Unit,
  onReorder: (List<Int>) -> Unit
) {
  val density = LocalDensity.current
  val latestSidebarWidth = rememberUpdatedState(sidebarWidth)
  val latestTileHeight = rememberUpdatedState(tileHeight)
  val latestWidthChange = rememberUpdatedState(onSidebarWidthChanged)
  val latestHeightChange = rememberUpdatedState(onTileHeightChanged)
  val names = listOf("GŁÓWNA", "ZIGBEE", "MATTER", "Panel LED", "ALARMY", "KAMERY", "IN/OUT", "RS485")
  val colors = listOf(
    Color(0xFF148B43), Color(0xFFE25A30), Color(0xFF276CB9), Color(0xFFF5A623),
    Color(0xFFAF3344), Color(0xFF177F91), Color(0xFF366F99), Color(0xFF65538D)
  )
  val icons = listOf(
    Icons.Default.Home, Icons.Default.Hub, Icons.Default.Devices, Icons.Default.Lightbulb,
    Icons.Default.Shield, Icons.Default.Videocam, Icons.Default.SwapHoriz, Icons.Default.Cable
  )
  val theme = androidx.compose.material3.MaterialTheme.colorScheme

  // Reordering also works vertically; unlike previous implementation, direction follows the layout.
  val tile: @Composable (Int, Modifier) -> Unit = { index, modifier ->
    val selected = selectedPage == index
    var drag by remember(index, vertical) { mutableStateOf(0f) }
    Box(
      modifier = modifier
        .pointerInput(index, order, visibleIds, vertical) {
          detectDragGesturesAfterLongPress(
            onDragStart = { drag = 0f },
            onDragEnd = { drag = 0f },
            onDragCancel = { drag = 0f },
            onDrag = { change, delta ->
              change.consume()
              drag += if (vertical) delta.y else delta.x
              if (abs(drag) >= 40f) {
                val at = visibleIds.indexOf(index)
                val target = (at + if (drag > 0f) 1 else -1).coerceIn(0, visibleIds.lastIndex)
                if (at >= 0 && target != at) {
                  val newOrder = order.toMutableList()
                  val original = newOrder.indexOf(index)
                  val replacement = newOrder.indexOf(visibleIds[target])
                  if (original >= 0 && replacement >= 0) {
                    newOrder[original] = visibleIds[target]
                    newOrder[replacement] = index
                    onReorder(newOrder)
                  }
                }
                drag = 0f
              }
            }
          )
        }
        .clickable { onSelected(index) }
        .then(if (vertical) Modifier.height(tileHeight.dp) else Modifier.height(64.dp))
        .clip(RoundedCornerShape(12.dp))
        .background(if (selected) colors[index].copy(alpha = .20f) else theme.surface)
        .border(if (selected) 1.6.dp else 0.8.dp,
          if (selected) colors[index] else theme.outline.copy(alpha = .18f),
          RoundedCornerShape(12.dp))
        .padding(horizontal = 4.dp, vertical = if (vertical) 3.dp else 8.dp),
      contentAlignment = Alignment.Center
    ) {
      Column(horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center) {
        if (index == 1 || index == 2) {
          Row(verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(3.dp)) {
            if (index == 1) {
              Icon(painterResource(R.drawable.ic_zigbee_panel), contentDescription = "Zigbee",
                tint = Color.Unspecified, modifier = Modifier.size(23.dp))
            } else {
              MatterMarkIcon(size = 23.dp, color = theme.onSurface)
            }
            Text(if (index == 1) "zigbee" else "MATTER",
              fontSize = 13.sp, fontWeight = FontWeight.Bold,
              color = theme.onSurface, maxLines = 1,
              overflow = TextOverflow.Ellipsis)
          }
        } else {
          if (index == 0 || index == 5) {
            // White silhouettes with a fixed black contour on every theme.
            Icon(
              painterResource(if (index == 0) R.drawable.ic_panel_home_bw
                else R.drawable.ic_panel_camera_bw),
              contentDescription = null,
              tint = Color.Unspecified,
              modifier = Modifier.size(if (vertical) 23.dp else 25.dp)
            )
          } else if (index == 3) {
            PanelLedFrameIcon(size = if (vertical) 23.dp else 25.dp)
          } else {
            Icon(if (index == 4) Icons.Outlined.Shield else icons[index],
              contentDescription = null,
              tint = if (index == 4) theme.onSurface else colors[index],
              modifier = Modifier.size(if (vertical) 23.dp else 25.dp))
          }
          Text(
            names[index], fontSize = 11.sp, fontWeight = FontWeight.Bold,
            maxLines = 1, overflow = TextOverflow.Ellipsis,
            color = theme.onSurface
          )
        }
      }
      if (vertical && editing) {
        Box(
          modifier = Modifier.align(Alignment.BottomEnd)
            .size(23.dp)
            .background(colors[index].copy(alpha = .18f), RoundedCornerShape(6.dp))
            .pointerInput(index) {
              detectDragGestures(
                onDrag = { change, delta ->
                  change.consume()
                  val dx = with(density) { delta.x.toDp().value }
                  val dy = with(density) { delta.y.toDp().value }
                  if (dx != 0f) latestWidthChange.value(
                    (latestSidebarWidth.value + dx).toInt().coerceIn(108, 240))
                  if (dy != 0f) latestHeightChange.value(
                    (latestTileHeight.value + dy).toInt().coerceIn(48, 136))
                }
              )
            },
          contentAlignment = Alignment.Center
        ) { Text("◢", fontSize = 13.sp, color = colors[index]) }
      }
    }
  }

  if (vertical) {
    // All eight tabs share one width and one height. Resizing the rail changes them together.
    Column(modifier = Modifier.width(sidebarWidth.dp).fillMaxHeight()) {
      Column(
        modifier = Modifier.weight(1f).verticalScroll(rememberScrollState())
          .padding(horizontal = 5.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(5.dp)
      ) {
        visibleIds.forEach { index -> tile(index, Modifier.fillMaxWidth()) }
      }

    }
  } else {
    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 10.dp),
      verticalArrangement = Arrangement.spacedBy(6.dp)) {
      visibleIds.chunked(4).forEach { group ->
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
          group.forEach { index -> tile(index, Modifier.weight(1f)) }
        }
      }
    }
  }
}

@Composable
internal fun PanelNavigationSettings(
  vertical: Boolean,
  width: Int,
  onVerticalChanged: (Boolean) -> Unit,
  onWidthChanged: (Int) -> Unit
) {
  Text("Układ zakładek", fontWeight = FontWeight.Bold)
  Row(verticalAlignment = Alignment.CenterVertically) {
    RadioButton(selected = !vertical, onClick = { onVerticalChanged(false) })
    Text("Poziomo")
    RadioButton(selected = vertical, onClick = { onVerticalChanged(true) })
    Text("Pionowo — z lewej")
  }
  if (vertical) {
    Text("Szerokość lewego paska: ${width} dp")
    Slider(value = width.toFloat(), onValueChange = { onWidthChanged(it.toInt()) }, valueRange = 108f..240f)
  }
}


private const val NAV_PREFS = "local_panel_navigation"
private const val NAV_ORDER_KEY = "tab_order_matter_v2"
private val DEFAULT_TAB_ORDER = listOf(0, 1, 2, 3, 4, 5, 7, 6)

internal fun loadTabOrder(context: Context): List<Int> {
  val prefs = context.getSharedPreferences(NAV_PREFS, Context.MODE_PRIVATE)
  val saved = prefs.getString(NAV_ORDER_KEY, null)
    ?.split(",")?.mapNotNull { it.toIntOrNull() }?.filter { it in 0..7 }?.distinct()
  return if (saved.isNullOrEmpty()) DEFAULT_TAB_ORDER else (saved + DEFAULT_TAB_ORDER).distinct()
}

internal fun saveTabOrder(context: Context, order: List<Int>) {
  context.getSharedPreferences(NAV_PREFS, Context.MODE_PRIVATE)
    .edit()
    .putString(NAV_ORDER_KEY, order.joinToString(","))
    .apply()
}
