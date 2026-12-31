package org.supla.android.features.supwall

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/** Open-Meteo forecast; no API key, user account or device location required. */
internal data class WeatherSnapshot(
  val city: String,
  val temperature: Double,
  val feelsLike: Double,
  val humidity: Int,
  val pressure: Double,
  val precipitation: Double,
  val wind: Double,
  val code: Int,
  val days: List<WeatherDay>,
  val fetchedAt: Long = System.currentTimeMillis()
)
internal data class WeatherLocation(
  val name: String,
  val latitude: Double,
  val longitude: Double,
  val region: String = ""
)

internal object WeatherService {
  private const val PREFS = "local_panel_weather_v1"
  private const val REFRESH_MS = 30L * 60_000L
  // Keep the existing public user's chosen location; never ship a private location.
  fun location(context: Context): WeatherLocation? =
    SupWallWeatherService.load(context)?.let { WeatherLocation(it.name, it.latitude, it.longitude, it.region) }

  fun setLocation(context: Context, location: WeatherLocation) {
    SupWallWeatherService.save(context, WeatherPlace(location.name, location.latitude, location.longitude, location.region))
  }

  fun mode(context: Context): Int =
    context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt("mode", 2).coerceIn(0, 2)

  fun setMode(context: Context, mode: Int) {
    context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
      .putInt("mode", mode.coerceIn(0, 2)).apply()
  }

  fun visible(context: Context): Boolean =
    context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("visible", true) &&
      context.getSharedPreferences(DASHBOARD_TILE_PREFS, Context.MODE_PRIVATE).getBoolean("show_weather", true)

  fun setVisible(context: Context, visible: Boolean) {
    context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
      .putBoolean("visible", visible).apply()
  }

  // Legacy size preferences retained for compatibility; the dashboard controls tile geometry.
  fun widthPercent(context: Context): Int =
    context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt("width_percent", 100).coerceIn(55, 100)

  fun setWidthPercent(context: Context, percent: Int) {
    context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
      .putInt("width_percent", percent.coerceIn(55, 100)).apply()
  }

  fun showForecast(context: Context): Boolean =
    context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("forecast", false)

  fun setShowForecast(context: Context, enabled: Boolean) {
    context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("forecast", enabled).apply()
  }

  fun position(context: Context): Int =
    context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt("position", 0).coerceIn(0, 2)

  fun setPosition(context: Context, position: Int) {
    context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putInt("position", position.coerceIn(0, 2)).apply()
  }

  fun isFresh(snapshot: WeatherSnapshot?): Boolean =
    snapshot != null && System.currentTimeMillis() - snapshot.fetchedAt in 0 until REFRESH_MS

  suspend fun searchLocations(query: String): List<WeatherLocation> =
    SupWallWeatherService.search(query).map {
      WeatherLocation(it.name, it.latitude, it.longitude, it.region)
    }

  suspend fun fetch(location: WeatherLocation): WeatherSnapshot {
    val value = SupWallWeatherService.fetch(WeatherPlace(location.name, location.latitude, location.longitude, location.region))
    return WeatherSnapshot(location.name, value.temperature, value.feelsLike, value.humidity,
      value.pressure, value.rain, value.wind, value.code, value.days)
  }
}
