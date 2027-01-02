package org.supla.android.features.panelshared

// SPDX-License-Identifier: GPL-2.0-or-later
// Original filled pictograms for the SupWall favorites list. No external icon assets.

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.unit.dp

internal enum class FavoritePictogram { GARAGE, GATE, SHUTTER, AWNING, LIGHT, PLUG, VALVE, HEAT, TEMP, HUMIDITY, PRESSURE, WIND, RAIN, SENSOR, OTHER }

internal fun favoritePictogram(function: Int): FavoritePictogram = when (function) {
  30, 950 -> FavoritePictogram.GARAGE
  10, 20, 90 -> FavoritePictogram.GATE
  910 -> FavoritePictogram.AWNING
  110, 115, 900, 920, 930, 940 -> FavoritePictogram.SHUTTER
  140, 180, 185, 190, 200, 205, 300 -> FavoritePictogram.LIGHT
  130, 960 -> FavoritePictogram.PLUG
  500, 510 -> FavoritePictogram.VALVE
  410, 420, 422, 426, 430, 970 -> FavoritePictogram.HEAT
  40, 45 -> FavoritePictogram.TEMP
  42 -> FavoritePictogram.HUMIDITY
  260 -> FavoritePictogram.PRESSURE
  250 -> FavoritePictogram.WIND
  270, 1000 -> FavoritePictogram.RAIN
  else -> if (PanelChannelCategory.from(function) == PanelChannelCategory.SENSORS)
    FavoritePictogram.SENSOR else FavoritePictogram.OTHER
}

@Composable
internal fun PanelFavoriteIcon(channel: PanelFavoriteChannel, status: String, localRead: Boolean) {
  val kind = favoritePictogram(channel.entity.function.value)
  val dark = MaterialTheme.colorScheme.background.luminance() < 0.5f
  val surface = MaterialTheme.colorScheme.surface
  val neutral = if (dark) Color(0xFF91A0AE) else Color(0xFF536473)
  val available = if (localRead) status.contains("% zamknięcia") else
    channel.entity.status.online && status != "Cloud offline"
  val palette = when (kind) {
    FavoritePictogram.LIGHT -> if (dark) Color(0xFFFFCF59) else Color(0xFFB36C00)
    FavoritePictogram.PLUG, FavoritePictogram.VALVE, FavoritePictogram.GARAGE, FavoritePictogram.GATE ->
      if (dark) Color(0xFF50D995) else Color(0xFF087D56)
    FavoritePictogram.HEAT -> if (dark) Color(0xFFFF9872) else Color(0xFFCC542A)
    FavoritePictogram.AWNING -> if (dark) Color(0xFF6FD6D6) else Color(0xFF087C88)
    else -> if (dark) Color(0xFF89C9FF) else Color(0xFF2167A0)
  }
  val switchedOff = (channel.relay || channel.light) && !channel.on
  val ink = if (!available || switchedOff) neutral else palette
  Canvas(Modifier.size(30.dp)) {
    scale(size.width / 32f, size.height / 32f, pivot = Offset.Zero) {
      drawFavoritePictogram(kind, ink, surface)
    }
  }
}

private fun DrawScope.drawFavoritePictogram(kind: FavoritePictogram, ink: Color, cut: Color) {
  fun rounded(x: Float, y: Float, w: Float, h: Float, radius: Float = 1.6f, color: Color = ink) =
    drawRoundRect(color, topLeft = Offset(x, y), size = Size(w, h), cornerRadius = CornerRadius(radius, radius))
  fun line(x1: Float, y1: Float, x2: Float, y2: Float, width: Float = 2.4f, color: Color = ink) =
    drawLine(color, Offset(x1, y1), Offset(x2, y2), width, cap = StrokeCap.Round)
  fun shape(block: Path.() -> Unit) = drawPath(Path().apply(block), ink)
  when (kind) {
    FavoritePictogram.GARAGE -> {
      shape {
        moveTo(3f, 13f); lineTo(16f, 3f); lineTo(29f, 13f); lineTo(29f, 28f)
        lineTo(24f, 28f); lineTo(24f, 14f); lineTo(8f, 14f)
        lineTo(8f, 28f); lineTo(3f, 28f); close()
      }
      for (y in 15..27 step 4) rounded(10f, y.toFloat(), 12f, 2.5f, .8f)
    }
    FavoritePictogram.GATE -> {
      rounded(3f, 6f, 3f, 23f); rounded(26f, 6f, 3f, 23f)
      rounded(7f, 11f, 18f, 3f); rounded(7f, 24f, 18f, 3f)
      for (x in 8..24 step 4) rounded(x.toFloat(), 15f, 2f, 8f, .5f)
    }
    FavoritePictogram.SHUTTER -> {
      drawRoundRect(ink, Offset(5f, 3f), Size(22f, 26f), CornerRadius(3f), style = Stroke(3f))
      for (y in 7..23 step 4) rounded(8f, y.toFloat(), 16f, 2.6f, .8f)
    }
    FavoritePictogram.AWNING -> {
      rounded(4f, 4f, 24f, 3.5f)
      shape {
        moveTo(7f, 9f); lineTo(25f, 9f); lineTo(30f, 20f)
        quadraticBezierTo(26f, 25f, 22f, 20f); quadraticBezierTo(16f, 25f, 11f, 20f)
        quadraticBezierTo(6f, 25f, 2f, 20f); close()
      }
      line(9f, 9f, 6f, 20f, 1.8f, cut); line(21f, 9f, 26f, 20f, 1.8f, cut)
      line(7f, 24f, 7f, 28f); line(25f, 24f, 25f, 28f)
    }
    FavoritePictogram.LIGHT -> {
      shape {
        moveTo(16f, 3f)
        cubicTo(9f, 3f, 6f, 8f, 7f, 13f); cubicTo(8f, 17f, 12f, 19f, 12f, 23f)
        lineTo(20f, 23f); cubicTo(20f, 19f, 24f, 17f, 25f, 13f)
        cubicTo(26f, 8f, 23f, 3f, 16f, 3f); close()
      }
      rounded(12f, 25f, 8f, 2.5f); line(14f, 30f, 18f, 30f, 2f)
      drawPath(Path().apply { moveTo(11f, 12f); quadraticBezierTo(11f, 8f, 15f, 7f) },
        cut, style = Stroke(1.7f, cap = StrokeCap.Round))
    }
    FavoritePictogram.PLUG -> {
      rounded(10f, 3f, 3.7f, 9f); rounded(18f, 3f, 3.7f, 9f)
      shape {
        moveTo(7f, 12f); lineTo(25f, 12f); lineTo(25f, 16f)
        quadraticBezierTo(25f, 24f, 19f, 24f); lineTo(19f, 26f)
        lineTo(13f, 26f); lineTo(13f, 24f); quadraticBezierTo(7f, 24f, 7f, 16f); close()
      }
      line(16f, 26f, 16f, 30f, 3f)
    }
    FavoritePictogram.VALVE -> {
      rounded(3f, 15f, 26f, 9f, 2f)
      rounded(12f, 9f, 8f, 8f, 1.6f)
      rounded(7f, 5f, 18f, 3f)
      rounded(14.5f, 3f, 3f, 8f, 1f)
      drawCircle(cut, 3f, Offset(16f, 19.5f))
    }
    FavoritePictogram.HEAT -> {
      shape {
        moveTo(16f, 2f); cubicTo(20f, 9f, 28f, 12f, 27f, 21f)
        cubicTo(27f, 28f, 21f, 30f, 16f, 30f); cubicTo(5f, 30f, 2f, 21f, 8f, 13f)
        quadraticBezierTo(10f, 18f, 12f, 14f); quadraticBezierTo(16f, 8f, 16f, 2f); close()
      }
      drawPath(Path().apply {
        moveTo(16f, 15f); quadraticBezierTo(23f, 22f, 18f, 27f)
        quadraticBezierTo(11f, 29f, 11f, 22f); close()
      }, cut)
    }
    FavoritePictogram.TEMP -> {
      rounded(11f, 3f, 10f, 21f, 5f); drawCircle(ink, 7f, Offset(16f, 24f))
      line(16f, 9f, 16f, 24f, 3.5f, cut); drawCircle(cut, 3f, Offset(16f, 24f))
    }
    FavoritePictogram.HUMIDITY, FavoritePictogram.RAIN -> {
      shape {
        moveTo(16f, 3f); cubicTo(12f, 10f, 5f, 17f, 5f, 22f)
        cubicTo(5f, 34f, 27f, 34f, 27f, 22f); cubicTo(27f, 17f, 20f, 10f, 16f, 3f); close()
      }
      drawPath(Path().apply { moveTo(10f, 21f); quadraticBezierTo(10f, 25f, 14f, 26f) },
        cut, style = Stroke(2f, cap = StrokeCap.Round))
    }
    FavoritePictogram.PRESSURE -> {
      shape {
        moveTo(3f, 25f); lineTo(3f, 18f); cubicTo(3f, 1f, 29f, 1f, 29f, 18f)
        lineTo(29f, 25f); quadraticBezierTo(29f, 28f, 26f, 28f)
        lineTo(6f, 28f); quadraticBezierTo(3f, 28f, 3f, 25f); close()
      }
      line(16f, 20f, 22f, 10f, 2.8f, cut); drawCircle(cut, 2.3f, Offset(16f, 20f))
    }
    FavoritePictogram.WIND -> {
      drawPath(Path().apply { moveTo(3f, 10f); lineTo(23f, 10f); cubicTo(30f, 10f, 29f, 3f, 24f, 3f) },
        ink, style = Stroke(3f, cap = StrokeCap.Round))
      line(3f, 16f, 27f, 16f, 3f)
      drawPath(Path().apply { moveTo(3f, 22f); lineTo(18f, 22f); cubicTo(26f, 22f, 25f, 29f, 20f, 29f) },
        ink, style = Stroke(3f, cap = StrokeCap.Round))
    }
    FavoritePictogram.SENSOR -> {
      rounded(4f, 5f, 24f, 22f, 7f); drawCircle(cut, 6f, Offset(16f, 16f))
      drawCircle(ink, 3.5f, Offset(16f, 16f))
    }
    FavoritePictogram.OTHER -> {
      rounded(5f, 5f, 22f, 22f, 6f)
      line(11f, 16f, 21f, 16f, 3f, cut); line(16f, 11f, 16f, 21f, 3f, cut)
    }
  }
}
