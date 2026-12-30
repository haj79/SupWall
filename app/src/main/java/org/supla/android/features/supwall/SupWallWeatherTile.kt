package org.supla.android.features.supwall

// SPDX-License-Identifier: GPL-2.0-or-later

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.supla.android.R
import kotlin.math.roundToInt

@Composable
internal fun SupWallWeatherTile() {
  val context = LocalContext.current
  val uriHandler = LocalUriHandler.current
  var place by remember { mutableStateOf(SupWallWeatherService.load(context)) }
  var editingPlace by remember { mutableStateOf(false) }
  var reload by remember { mutableStateOf(0) }
  var reading by remember(place) { mutableStateOf<WeatherReading?>(null) }
  var failed by remember(place) { mutableStateOf(false) }
  var loading by remember(place) { mutableStateOf(false) }

  LaunchedEffect(place, reload) {
    val selected = place ?: return@LaunchedEffect
    while (true) {
      loading = true
      try {
        reading = SupWallWeatherService.fetch(selected)
        failed = false
      } catch (e: CancellationException) {
        throw e
      } catch (_: Exception) {
        failed = true
      } finally {
        loading = false
      }
      delay(if (failed) 5 * 60_000L else 30 * 60_000L)
    }
  }

  Column(
    modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(10.dp),
    verticalArrangement = Arrangement.spacedBy(5.dp)
  ) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
      Text(place?.name ?: stringResource(R.string.supwall_weather),
        modifier = Modifier.weight(1f), fontWeight = FontWeight.Bold,
        maxLines = 1, overflow = TextOverflow.Ellipsis)
      if (place != null) {
        TextButton(onClick = { reload++ }, enabled = !loading) { Text("↻") }
      }
      TextButton(onClick = { editingPlace = true }) { Text(stringResource(R.string.supwall_weather_place)) }
    }
    if (place == null) {
      Text(stringResource(R.string.supwall_weather_choose))
    } else {
      val data = reading
      if (data != null) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
          Text(weatherSymbol(data.code), style = MaterialTheme.typography.headlineLarge)
          Text(data.temperature.roundToInt().toString() + "°C",
            style = MaterialTheme.typography.headlineLarge, fontWeight = FontWeight.Bold)
        }
        Text(stringResource(R.string.supwall_weather_details, data.feelsLike.roundToInt(), data.humidity))
        Text(stringResource(R.string.supwall_weather_conditions, data.pressure.roundToInt(), data.wind.roundToInt(), data.rain))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(3.dp)) {
          data.days.forEach { day ->
            Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
              Text(day.date.takeLast(5), style = MaterialTheme.typography.labelSmall)
              Text(weatherSymbol(day.code))
              Text(day.max.roundToInt().toString() + "° / " + day.min.roundToInt() + "°",
                style = MaterialTheme.typography.bodySmall, maxLines = 1)
            }
          }
        }
      }
      if (loading && data == null) Text(stringResource(R.string.supwall_weather_loading))
      if (failed) Text(stringResource(if (data == null) R.string.supwall_weather_error else R.string.supwall_weather_stale),
        color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
      Text(
        "Open-Meteo · CC BY 4.0",
        modifier = Modifier.clickable { uriHandler.openUri("https://open-meteo.com/") },
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.primary
      )
    }
  }

  if (editingPlace) {
    WeatherPlaceDialog(
      onDismiss = { editingPlace = false },
      onSelect = {
        SupWallWeatherService.save(context, it)
        place = it
        editingPlace = false
      }
    )
  }
}

@Composable
private fun WeatherPlaceDialog(onDismiss: () -> Unit, onSelect: (WeatherPlace) -> Unit) {
  var query by remember { mutableStateOf("") }
  var results by remember { mutableStateOf<List<WeatherPlace>>(emptyList()) }
  var searched by remember { mutableStateOf(false) }
  var error by remember { mutableStateOf(false) }
  var busy by remember { mutableStateOf(false) }
  val scope = rememberCoroutineScope()
  AlertDialog(
    onDismissRequest = onDismiss,
    title = { Text(stringResource(R.string.supwall_weather_choose)) },
    text = {
      Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(
          value = query,
          onValueChange = { query = it; searched = false; error = false; results = emptyList() },
          label = { Text(stringResource(R.string.supwall_weather_place)) },
          enabled = !busy, singleLine = true, modifier = Modifier.fillMaxWidth()
        )
        Button(enabled = query.trim().length >= 2 && !busy, onClick = {
          busy = true
          error = false
          scope.launch {
            try {
              results = SupWallWeatherService.search(query)
              searched = true
            } catch (e: CancellationException) {
              throw e
            } catch (_: Exception) {
              error = true
            } finally {
              busy = false
            }
          }
        }) { Text(stringResource(if (busy) R.string.supwall_weather_loading else R.string.supwall_search)) }
        if (error) Text(stringResource(R.string.supwall_weather_error))
        if (searched && results.isEmpty()) Text(stringResource(R.string.supwall_weather_no_places))
        Column(Modifier.heightIn(max = 220.dp).verticalScroll(rememberScrollState())) {
          results.forEach { result ->
            OutlinedButton(onClick = { onSelect(result) }, modifier = Modifier.fillMaxWidth()) {
              Column(Modifier.fillMaxWidth()) {
                Text(result.name)
                if (result.region.isNotBlank()) Text(result.region, style = MaterialTheme.typography.bodySmall)
              }
            }
          }
        }
      }
    },
    confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.supwall_cancel)) } }
  )
}

private fun weatherSymbol(code: Int): String = when (code) {
  0 -> "☀️"
  1, 2 -> "⛅"
  3 -> "☁️"
  45, 48 -> "🌫️"
  in 51..67, in 80..82 -> "🌧️"
  in 71..77, 85, 86 -> "❄️"
  in 95..99 -> "⛈️"
  else -> "☁️"
}
