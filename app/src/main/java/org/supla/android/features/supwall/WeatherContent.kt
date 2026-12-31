package org.supla.android.features.supwall

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.res.stringResource
import org.supla.android.R
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.text.SimpleDateFormat
import java.util.Locale
import kotlinx.coroutines.delay

/** Pure weather content; dragging and resizing belong to the surrounding dashboard tile. */
@Composable
internal fun WeatherContent(
  refreshToken: Int,
  forecastShown: Boolean,
  indoorTemperature: String?,
  indoorHumidity: String?,
  outdoorTemperature: String?,
  outdoorHumidity: String?,
  modifier: Modifier = Modifier,
  onToggleForecast: () -> Boolean
) {
  val context = LocalContext.current
  val location = remember(refreshToken) { WeatherService.location(context) }
  var weather by remember { mutableStateOf<WeatherSnapshot?>(null) }
  var loading by remember { mutableStateOf(true) }
  var status by remember { mutableStateOf<String?>(null) }
  var reload by remember { mutableStateOf(0) }
  var forecastDialog by remember { mutableStateOf(false) }
  val fontScale = LocalDensity.current.fontScale.coerceAtLeast(1f)

  LaunchedEffect(location, reload) {
    weather = null
    if (location == null) {
      loading = false
      status = "Wybierz miejscowość w ustawieniach"
      return@LaunchedEffect
    }
    while (true) {
      loading = true
      try {
        weather = WeatherService.fetch(location)
        status = null
      } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
      } catch (e: Exception) {
        android.util.Log.e("SuplaWeather", "Open-Meteo request failed", e)
        status = "Open-Meteo: " + (e.localizedMessage ?: e.javaClass.simpleName)
      } finally {
        loading = false
      }
      // Retry failures sooner; successful readings keep the existing 30-minute interval.
      delay(if (status == null) 30L * 60_000L else 2L * 60_000L)
    }
  }

  val data = weather
  val sensors = buildList {
    if (indoorTemperature != null || indoorHumidity != null) {
      add(WeatherField("Salon", indoorTemperature ?: "—", "💧 ${indoorHumidity ?: "—"}"))
    }
    add(WeatherField("Na zewnątrz", outdoorTemperature ?: "—", "💧 ${outdoorHumidity ?: "—"}"))
    add(WeatherField("Open-Meteo", data?.let { "${it.temperature.toInt()}°C" } ?: "—",
      "💧 " + (data?.let { "${it.humidity}%" } ?: "—")))
  }
  val metrics = listOf(
    WeatherField("Ciśnienie", data?.pressure?.toInt()?.toString() ?: "—", "hPa"),
    WeatherField("Opady", data?.let { "%.1f".format(Locale("pl", "PL"), it.precipitation) } ?: "—", "mm"),
    WeatherField("Wiatr", data?.wind?.toInt()?.toString() ?: "—", "km/h")
  )
  Card(
    modifier = modifier.fillMaxSize(),
    colors = panelTileColors(MaterialTheme.colorScheme.surface),
    elevation = CardDefaults.cardElevation(defaultElevation = 3.dp)
  ) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
      val wide = weatherWide(maxWidth.value, fontScale)
      Column(
        modifier = Modifier.fillMaxSize().padding(6.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)
      ) {
        Row(
          modifier = Modifier.fillMaxWidth().height((22f * fontScale).dp),
          horizontalArrangement = Arrangement.spacedBy(8.dp),
          verticalAlignment = Alignment.CenterVertically
        ) {
          val title = when {
            location == null -> "Pogoda • ustaw miejscowość"
            data == null && loading -> "Pogoda • pobieranie…"
            data == null -> "Pogoda • brak danych"
            status != null -> "Pogoda • ostatni odczyt"
            else -> "Pogoda"
          }
          Text(title, fontSize = 14.sp, color = MaterialTheme.colorScheme.onSurface,
            fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f),
            maxLines = 1, overflow = TextOverflow.Ellipsis)
          Text(
            if (forecastShown) "Prognoza ▾" else "Prognoza ▸",
            modifier = Modifier.clickable(enabled = data != null) {
              // Expanding inline reserves the real new tile bounds.
              // If a neighbouring card blocks that area, use a detail dialog.
              if (!onToggleForecast()) forecastDialog = true
            }.padding(vertical = 3.dp),
            color = MaterialTheme.colorScheme.primary,
            fontSize = 12.sp,
            fontWeight = FontWeight.Bold,
            maxLines = 1
          )
          Text("↻", modifier = Modifier.clickable(enabled = !loading) { reload++ }.padding(horizontal = 4.dp),
            color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 20.sp)
        }
        if (wide) {
          WeatherFieldRow(sensors + metrics, fontScale)
        } else {
          // A narrow tablet or manually narrowed tile retains every value.
          // Only the arrangement changes to two rows; nothing is clipped.
          WeatherFieldRow(sensors, fontScale)
          WeatherFieldRow(metrics, fontScale)
        }
        if (forecastShown && data != null) {
          WeatherForecastContent(data, fontScale)
        }
      }
    }
  }
  if (forecastDialog && data != null) {
    PanelFormAlertDialog(
      onDismissRequest = { forecastDialog = false },
      title = { Text("Prognoza 3 dni") },
      text = { WeatherForecastContent(data, fontScale) },
      confirmButton = {
        Button(colors = panelFormActionColors(), onClick = { forecastDialog = false }) {
          Text("Zamknij")
        }
      }
    )
  }
}

private data class WeatherField(val label: String, val value: String, val detail: String)

/** Identical slots for all five fields: labels, readings and units/humidity share their baselines. */
@Composable
private fun WeatherFieldRow(fields: List<WeatherField>, fontScale: Float) {
  Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
    fields.forEach { field ->
      BoxWithConstraints(
        Modifier.weight(1f).height((64f * fontScale).dp)
          .background(if (MaterialTheme.colorScheme.background.luminance() < 0.5f)
            Color(0xFF20252B) else MaterialTheme.colorScheme.surfaceVariant)
          .padding(horizontal = 2.dp)
      ) {
        val fieldWidth = maxWidth.value / fontScale
        val valueSize = when {
          fieldWidth < 78f -> 18.sp
          fieldWidth < 92f -> 20.sp
          else -> 24.sp
        }
        val labelSize = if (fieldWidth < 84f) 10.sp else 12.sp
        val detailSize = if (fieldWidth < 80f) 11.sp else 13.sp
        Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally,
          verticalArrangement = Arrangement.Center) {
          Box(Modifier.fillMaxWidth().height((17f * fontScale).dp), contentAlignment = Alignment.Center) {
            Text(field.label, fontSize = labelSize, lineHeight = 16.sp, fontWeight = FontWeight.Bold,
              color = MaterialTheme.colorScheme.primary, maxLines = 1, overflow = TextOverflow.Ellipsis)
          }
          Box(Modifier.fillMaxWidth().height((29f * fontScale).dp), contentAlignment = Alignment.Center) {
            Text(field.value, fontSize = valueSize, lineHeight = 28.sp, fontWeight = FontWeight.Bold,
              color = MaterialTheme.colorScheme.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
          }
          Box(Modifier.fillMaxWidth().height((18f * fontScale).dp), contentAlignment = Alignment.Center) {
            Text(field.detail, fontSize = detailSize, lineHeight = 17.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
              maxLines = 1, overflow = TextOverflow.Ellipsis)
          }
        }
      }
    }
  }
}

@Composable
private fun WeatherForecastContent(data: WeatherSnapshot, fontScale: Float) {
  Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(3.dp)) {
    Text("${weatherSymbol(data.code)} ${weatherDescription(data.code)} • Odczuwalna ${data.feelsLike.toInt()}°C",
      fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
      maxLines = 1, overflow = TextOverflow.Ellipsis)
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
      data.days.forEach { day ->
        val label = runCatching {
          val date = SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).parse(day.date)
          SimpleDateFormat("EEE dd.MM", Locale("pl", "PL")).format(date!!)
        }.getOrDefault(day.date)
        Column(Modifier.weight(1f).height((65f * fontScale).dp),
          horizontalAlignment = Alignment.CenterHorizontally,
          verticalArrangement = Arrangement.Center) {
          Text(label, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
          Text(weatherSymbol(day.code), fontSize = 20.sp)
          Text("${day.max.toInt()}°/${day.min.toInt()}°", fontSize = 15.sp,
            color = MaterialTheme.colorScheme.onSurface, maxLines = 1)
        }
      }
    }
  }
}

/** Only location and show/hide belong in settings. Size, position and forecast are touch controlled. */
@Composable
internal fun WeatherSettingsContent(
  onSettingsChanged: () -> Unit,
  afterVisibility: @Composable () -> Unit = {}
) {
  val context = LocalContext.current
  var city by remember { mutableStateOf(WeatherService.location(context)?.name.orEmpty()) }
  var message by remember { mutableStateOf("") }
  var busy by remember { mutableStateOf(false) }
  var visible by remember { mutableStateOf(WeatherService.visible(context)) }
  var searchRequest by remember { mutableStateOf(0) }
  var results by remember { mutableStateOf<List<WeatherLocation>>(emptyList()) }
  val noPlaces = stringResource(R.string.supwall_weather_no_places)
  val searchError = stringResource(R.string.supwall_weather_error)

  LaunchedEffect(searchRequest) {
    if (searchRequest == 0) return@LaunchedEffect
    busy = true
    message = ""
    results = emptyList()
    try {
      results = WeatherService.searchLocations(city.trim())
      if (results.isEmpty()) message = noPlaces
    } catch (e: kotlinx.coroutines.CancellationException) {
      throw e
    } catch (_: Exception) {
      message = searchError
    } finally {
      busy = false
    }
  }
  Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
      Switch(checked = visible, onCheckedChange = {
        visible = it
        WeatherService.setVisible(context, it)
        onSettingsChanged()
      })
      Text("Pokazuj pogodę")
    }
    afterVisibility()
    OutlinedTextField(
      value = city,
      onValueChange = { city = it; results = emptyList(); message = "" },
      enabled = !busy,
      label = { Text(stringResource(R.string.supwall_weather_place)) },
      singleLine = true,
      modifier = Modifier.fillMaxWidth()
    )
    Button(
      colors = panelFormActionColors(),
      onClick = { busy = true; searchRequest++ },
      enabled = !busy && city.trim().length >= 2
    ) {
      Text(stringResource(if (busy) R.string.supwall_weather_loading else R.string.supwall_search))
    }
    if (results.isNotEmpty()) {
      Column(
        modifier = Modifier.heightIn(max = 300.dp).verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(4.dp)
      ) {
        results.forEach { place ->
          OutlinedButton(
            onClick = {
              WeatherService.setLocation(context, place)
              city = place.name
              results = emptyList()
              message = "Zapisano miejscowość: ${place.name}"
              onSettingsChanged()
            },
            modifier = Modifier.fillMaxWidth()
          ) {
            Column(Modifier.fillMaxWidth()) {
              Text(place.name, style = MaterialTheme.typography.titleMedium)
              if (place.region.isNotBlank()) {
                Text(place.region, style = MaterialTheme.typography.bodySmall)
              }
            }
          }
        }
      }
    }
    if (message.isNotBlank()) Text(message, style = MaterialTheme.typography.bodySmall)
  }
}

private fun weatherSymbol(code: Int): String = when (code) {
  0 -> "☀️"
  1, 2 -> "🌤️"
  3 -> "☁️"
  45, 48 -> "🌫️"
  51, 53, 55, 56, 57 -> "🌦️"
  61, 63, 65, 66, 67, 80, 81, 82 -> "🌧️"
  71, 73, 75, 77, 85, 86 -> "🌨️"
  95, 96, 99 -> "⛈️"
  else -> "🌡️"
}

private fun weatherDescription(code: Int): String = when (code) {
  0 -> "Bezchmurnie"
  1, 2 -> "Częściowe zachmurzenie"
  3 -> "Pochmurno"
  45, 48 -> "Mgła"
  51, 53, 55, 56, 57 -> "Mżawka"
  61, 63, 65, 66, 67, 80, 81, 82 -> "Deszcz"
  71, 73, 75, 77, 85, 86 -> "Śnieg"
  95, 96, 99 -> "Burza"
  else -> "Zmienna pogoda"
}
