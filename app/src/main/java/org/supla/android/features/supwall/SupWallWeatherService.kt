package org.supla.android.features.supwall

// SPDX-License-Identifier: GPL-2.0-or-later

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

internal data class WeatherPlace(
  val name: String,
  val latitude: Double,
  val longitude: Double,
  val region: String = ""
)
internal data class WeatherDay(val date: String, val min: Double, val max: Double, val code: Int)
internal data class WeatherReading(
  val temperature: Double, val feelsLike: Double, val humidity: Int,
  val pressure: Double, val wind: Double, val rain: Double,
  val code: Int, val days: List<WeatherDay>
)

/** Non-commercial Open-Meteo API; the user explicitly chooses a place. No location permission or API key. */
internal object SupWallWeatherService {
  private const val PREFS = "supwall_weather_v1"
  private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

  fun load(context: Context): WeatherPlace? {
    val p = prefs(context)
    val storedName = p.getString("name", null) ?: return null
    // Older builds stored "name, region, country" in one field.
    // Keep their saved coordinates but display only the town name.
    val storedRegion = p.getString("region", null)
    val name = if (storedRegion == null) storedName.substringBefore(", ") else storedName
    val region = storedRegion ?: storedName.substringAfter(", ", "")
    if (!p.contains("lat") || !p.contains("lon")) return null
    val lat = Double.fromBits(p.getLong("lat", 0))
    val lon = Double.fromBits(p.getLong("lon", 0))
    return if (lat in -90.0..90.0 && lon in -180.0..180.0) WeatherPlace(name, lat, lon, region) else null
  }

  fun save(context: Context, place: WeatherPlace) {
    prefs(context).edit().putString("name", place.name)
      .putString("region", place.region)
      .putLong("lat", place.latitude.toBits()).putLong("lon", place.longitude.toBits()).apply()
  }

  suspend fun search(query: String): List<WeatherPlace> = withContext(Dispatchers.IO) {
    require(query.trim().length >= 2)
    val url = Uri.parse("https://geocoding-api.open-meteo.com/v1/search").buildUpon()
      .appendQueryParameter("name", query.trim())
      .appendQueryParameter("count", "50")
      .appendQueryParameter("language", Locale.getDefault().language)
      .build().toString()
    val results = json(url).optJSONArray("results") ?: return@withContext emptyList()
    (0 until results.length()).mapNotNull { i ->
      val item = results.optJSONObject(i) ?: return@mapNotNull null
      val lat = item.optDouble("latitude")
      val lon = item.optDouble("longitude")
      if (lat !in -90.0..90.0 || lon !in -180.0..180.0) return@mapNotNull null
      val name = item.optString("name").trim()
      if (name.isBlank()) return@mapNotNull null
      val region = listOf("admin4", "admin3", "admin2", "admin1", "country")
        .map { key -> if (item.isNull(key)) "" else item.optString(key).trim() }
        .filter { it.isNotBlank() && !it.equals(name, ignoreCase = true) }
        .distinct().joinToString(", ")
      WeatherPlace(name, lat, lon, region)
    }.distinct()
  }

  suspend fun fetch(place: WeatherPlace): WeatherReading = withContext(Dispatchers.IO) {
    val url = Uri.parse("https://api.open-meteo.com/v1/forecast").buildUpon()
      .appendQueryParameter("latitude", place.latitude.toString())
      .appendQueryParameter("longitude", place.longitude.toString())
      .appendQueryParameter("current", "temperature_2m,apparent_temperature,relative_humidity_2m,pressure_msl,wind_speed_10m,precipitation,weather_code")
      .appendQueryParameter("daily", "weather_code,temperature_2m_max,temperature_2m_min")
      .appendQueryParameter("temperature_unit", "celsius")
      .appendQueryParameter("wind_speed_unit", "kmh")
      .appendQueryParameter("precipitation_unit", "mm")
      .appendQueryParameter("forecast_days", "3")
      .appendQueryParameter("timezone", "auto")
      .build().toString()
    val data = json(url)
    val current = data.getJSONObject("current")
    val daily = data.getJSONObject("daily")
    val dates = daily.getJSONArray("time")
    val lows = daily.getJSONArray("temperature_2m_min")
    val highs = daily.getJSONArray("temperature_2m_max")
    val codes = daily.getJSONArray("weather_code")
    WeatherReading(
      current.getDouble("temperature_2m"), current.getDouble("apparent_temperature"),
      current.getInt("relative_humidity_2m"), current.getDouble("pressure_msl"),
      current.getDouble("wind_speed_10m"), current.getDouble("precipitation"),
      current.getInt("weather_code"),
      (0 until minOf(3, dates.length(), lows.length(), highs.length(), codes.length())).map {
        WeatherDay(dates.getString(it), lows.getDouble(it), highs.getDouble(it), codes.getInt(it))
      }
    )
  }

  private fun json(url: String): JSONObject {
    val connection = URL(url).openConnection() as HttpURLConnection
    connection.connectTimeout = 10_000
    connection.readTimeout = 10_000
    connection.requestMethod = "GET"
    try {
      check(connection.responseCode in 200..299) { "Weather service error" }
      return connection.inputStream.bufferedReader(Charsets.UTF_8).use { JSONObject(it.readText()) }
    } finally {
      connection.disconnect()
    }
  }
}
