package org.supla.android.features.supwall

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.ui.draw.alpha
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
  compact: Boolean,
  indoorTemperature: String?,
  indoorHumidity: String?,
  outdoorTemperature: String?,
  outdoorHumidity: String?,
  modifier: Modifier = Modifier
) {
  val context = LocalContext.current
  val location = remember(refreshToken) { WeatherService.location(context) }
  var weather by remember { mutableStateOf<WeatherSnapshot?>(null) }
  var loading by remember { mutableStateOf(true) }
  var status by remember { mutableStateOf<String?>(null) }
  var reload by remember { mutableStateOf(0) }
  var forecastShown by remember { mutableStateOf(WeatherService.showForecast(context)) }
  val weatherMotion = rememberInfiniteTransition(label = "weather-motion")
  val animatedWeatherAlpha by weatherMotion.animateFloat(
    initialValue = 0.72f, targetValue = 1f,
    animationSpec = infiniteRepeatable(animation = tween(2600), repeatMode = RepeatMode.Reverse),
    label = "weather-symbol-alpha"
  )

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

  Card(
    modifier = modifier.fillMaxWidth(),
    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    elevation = CardDefaults.cardElevation(defaultElevation = 3.dp)
  ) {
    Column(
      modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
        .padding(if (compact) 7.dp else 12.dp),
      verticalArrangement = Arrangement.spacedBy(if (compact) 5.dp else 8.dp)
    ) {
      Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
        Text(location?.name ?: "Pogoda", fontSize = 15.sp,
          color = MaterialTheme.colorScheme.onSurface, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
        Text("↻", modifier = Modifier.clickable(enabled = !loading) { reload++ }.padding(5.dp),
          color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.titleMedium)
      }
      val data = weather
      Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        if (indoorTemperature != null || indoorHumidity != null) {
          WeatherSource("Salon", "Czujnik tabletu", indoorTemperature, indoorHumidity, compact, Modifier.weight(1f))
        }
        WeatherSource("Na zewnątrz", "Czujnik MQTT", outdoorTemperature, outdoorHumidity, compact, Modifier.weight(1f))
        WeatherSource("Open-Meteo", "Pogoda online",
          data?.let { "${it.temperature.toInt()}°C" },
          data?.let { "${it.humidity}%" }, compact, Modifier.weight(1f))
      }
      if (data == null) {
        Text(if (loading) "Pobieranie pogody…" else status ?: "Brak danych",
          style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
      } else {
        if (!compact) {
          Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(weatherSymbol(data.code), modifier = Modifier.alpha(animatedWeatherAlpha), fontSize = 30.sp)
            Text("${weatherDescription(data.code)} • Odczuwalna ${data.feelsLike.toInt()}°C",
              style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
          }
        }
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(3.dp)) {
          WeatherMetric("Ciśnienie", "${data.pressure.toInt()} hPa", compact, Modifier.weight(1f))
          WeatherMetric("Opady", "%.1f mm".format(Locale("pl", "PL"), data.precipitation), compact, Modifier.weight(1f))
          WeatherMetric("Wiatr", "${data.wind.toInt()} km/h", compact, Modifier.weight(1f))
        }
        Text(
          if (forecastShown) "▾ Prognoza 3 dni" else "▸ Prognoza 3 dni",
          modifier = Modifier.clickable {
            forecastShown = !forecastShown
            WeatherService.setShowForecast(context, forecastShown)
          },
          color = MaterialTheme.colorScheme.primary,
          style = MaterialTheme.typography.bodySmall,
          fontWeight = FontWeight.Bold
        )
        if (forecastShown) {
          Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
            data.days.forEach { day ->
              val label = runCatching {
                val date = SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).parse(day.date)
                SimpleDateFormat("EEE dd.MM", Locale("pl", "PL")).format(date!!)
              }.getOrDefault(day.date)
              Column(modifier = Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                Text(label, fontSize = if (compact) 13.sp else 15.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                Text(weatherSymbol(day.code), fontSize = if (compact) 20.sp else 27.sp)
                Text("${day.max.toInt()}°/${day.min.toInt()}°", fontSize = if (compact) 14.sp else 17.sp,
                  color = MaterialTheme.colorScheme.onSurface, maxLines = 1)
              }
            }
          }
        }
        if (status != null) Text("${status} — wyświetlam ostatni odczyt",
          style = MaterialTheme.typography.bodySmall, color = Color(0xFFB71C1C))
      }
    }
  }
}

@Composable
private fun WeatherSource(
  title: String, source: String, temperature: String?, humidity: String?,
  compact: Boolean, modifier: Modifier = Modifier
) {
  Column(
    modifier = modifier.background(MaterialTheme.colorScheme.surfaceVariant)
      .padding(if (compact) 5.dp else 9.dp),
    horizontalAlignment = Alignment.CenterHorizontally,
    verticalArrangement = Arrangement.spacedBy(2.dp)
  ) {
    Text(title, fontWeight = FontWeight.Bold, fontSize = if (compact) 12.sp else 15.sp,
      maxLines = 1, color = MaterialTheme.colorScheme.primary)
    Text(temperature ?: "—", fontSize = if (compact) 29.sp else 37.sp,
      fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onSurface, maxLines = 1)
    Text("💧 " + (humidity ?: "—"), fontSize = if (compact) 17.sp else 21.sp,
      color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
    if (!compact) Text(source, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
  }
}

@Composable
private fun WeatherMetric(label: String, value: String, compact: Boolean, modifier: Modifier = Modifier) {
  Column(modifier = modifier.background(MaterialTheme.colorScheme.surfaceVariant).padding(if (compact) 5.dp else 9.dp),
    horizontalAlignment = Alignment.CenterHorizontally) {
    Text(value, fontSize = if (compact) 19.sp else 24.sp, fontWeight = FontWeight.Bold,
      color = MaterialTheme.colorScheme.onSurface, maxLines = 1)
    Text(label, fontSize = if (compact) 12.sp else 14.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
  }
}

/** Only location and show/hide belong in settings. Size, position and forecast are touch controlled. */
@Composable
internal fun WeatherSettingsContent(onSettingsChanged: () -> Unit) {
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
