package org.supla.android.features.supwall

import androidx.compose.material3.CardColors
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance

/** The local panel's tile palette; the original SUPLA theme is untouched. */
@Composable
internal fun panelTileColors(lightContainer: Color): CardColors =
  if (MaterialTheme.colorScheme.background.luminance() < 0.5f)
    CardDefaults.cardColors(containerColor = Color(0xFF2B3035), contentColor = MaterialTheme.colorScheme.onSurface)
  else CardDefaults.cardColors(containerColor = lightContainer)
