package org.supla.android.features.supwall

// SPDX-License-Identifier: GPL-2.0-or-later
// Port of the SUPLA(t) panel screensaver; standard Android window brightness only.

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.os.SystemClock
import android.view.WindowManager
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.Image
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.compose.ui.platform.LocalView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Calendar
import java.util.Locale
import org.supla.android.R

internal class PanelScreensaverPreferences(context: Context) {
  private val prefs = context.getSharedPreferences("wall_panel_screensaver_v1", Context.MODE_PRIVATE)
  var enabled: Boolean
    get() = prefs.getBoolean("enabled", true)
    set(value) { prefs.edit().putBoolean("enabled", value).apply() }
  var minutes: Int
    get() = prefs.getInt("minutes", 5).coerceIn(1, 30)
    set(value) { prefs.edit().putInt("minutes", value.coerceIn(1, 30)).apply() }
  var brightness: Int
    get() = prefs.getInt("brightness", 20).coerceIn(0, 100)
    set(value) { prefs.edit().putInt("brightness", value.coerceIn(0, 100)).apply() }
  var indoorSource: String
    get() = prefs.getString("indoor_source", PanelTemperatureSourceId.NONE) ?: PanelTemperatureSourceId.NONE
    set(value) { prefs.edit().putString("indoor_source", value).apply() }
  var outdoorSource: String
    get() = prefs.getString("outdoor_source", PanelTemperatureSourceId.WEATHER) ?: PanelTemperatureSourceId.WEATHER
    set(value) { prefs.edit().putString("outdoor_source", value).apply() }
  var nightEnabled: Boolean
    get() = prefs.getBoolean("night_enabled", false)
    set(value) { prefs.edit().putBoolean("night_enabled", value).apply() }
  var nightStart: Int
    get() = prefs.getInt("night_start", 23 * 60).coerceIn(0, 1439)
    set(value) { prefs.edit().putInt("night_start", value.coerceIn(0, 1439)).apply() }
  var nightEnd: Int
    get() = prefs.getInt("night_end", 5 * 60).coerceIn(0, 1439)
    set(value) { prefs.edit().putInt("night_end", value.coerceIn(0, 1439)).apply() }
}

private fun panelMinuteOfDay(): Int = Calendar.getInstance().let {
  it.get(Calendar.HOUR_OF_DAY) * 60 + it.get(Calendar.MINUTE)
}

internal fun panelNightActive(minute: Int, enabled: Boolean, start: Int, end: Int): Boolean =
  enabled && when {
    start < end -> minute >= start && minute < end
    start > end -> minute >= start || minute < end
    else -> false
  }

// Activity interaction is observed without intercepting normal controls.
internal object PanelIdleClock {
  var lastInteraction = SystemClock.elapsedRealtime()
    private set
  fun touch() { lastInteraction = SystemClock.elapsedRealtime() }
}

private tailrec fun Context.panelActivity(): Activity? = when (this) {
  is Activity -> this
  is ContextWrapper -> baseContext.panelActivity()
  else -> null
}

@Composable
internal fun PanelScreensaverHost(enabled: Boolean, minutes: Int, brightness: Int,
  temperatures: PanelTemperatureDisplay, weatherRefreshToken: Int,
  nightEnabled: Boolean = false, nightStart: Int = 23 * 60, nightEnd: Int = 5 * 60) {
  val context = LocalContext.current
  val activity = context.panelActivity()
  val owner = LocalLifecycleOwner.current
  var resumed by remember(owner) { mutableStateOf(owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) }
  var showing by remember { mutableStateOf(false) }
  DisposableEffect(owner) {
    val observer = LifecycleEventObserver { _, event ->
      if (event == Lifecycle.Event.ON_RESUME) {
        PanelIdleClock.touch()
        resumed = true
      } else if (event == Lifecycle.Event.ON_PAUSE) {
        resumed = false
        showing = false
      }
    }
    owner.lifecycle.addObserver(observer)
    onDispose { owner.lifecycle.removeObserver(observer) }
  }
  DisposableEffect(activity, resumed, enabled) {
    // When this panel is active, only the application's idle mechanism is used.
    val window = activity?.window
    val hadFlag = window?.attributes?.flags?.and(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) != 0
    if (resumed && enabled) window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    onDispose {
      if (resumed && enabled && !hadFlag) window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }
  }
  LaunchedEffect(enabled, minutes, resumed) {
    showing = false
    PanelIdleClock.touch()
    if (!enabled || !resumed) return@LaunchedEffect
    var hadFocus = activity?.hasWindowFocus() == true
    while (isActive) {
      delay(500)
      val focused = activity?.hasWindowFocus() == true
      // Do not open over another dialog. Restart idle counting when returning to the panel.
      if (focused && !hadFocus) PanelIdleClock.touch()
      if (focused && SystemClock.elapsedRealtime() - PanelIdleClock.lastInteraction >= minutes * 60_000L)
        showing = true
      hadFocus = focused
    }
  }
  if (showing && resumed && enabled) {
    Dialog(onDismissRequest = { showing = false; PanelIdleClock.touch() },
      properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
      val window = (LocalView.current.parent as? DialogWindowProvider)?.window
      var minute by remember { mutableStateOf(panelMinuteOfDay()) }
      LaunchedEffect(Unit) {
        while (isActive) {
          minute = panelMinuteOfDay()
          delay(1000)
        }
      }
      val blank = brightness == 0 || panelNightActive(minute, nightEnabled, nightStart, nightEnd)
      val effectiveBrightness = if (blank) 1 else brightness
      DisposableEffect(window, effectiveBrightness) {
        val old = window?.attributes?.screenBrightness
        val decor = window?.decorView
        val insets = window?.let { WindowCompat.getInsetsController(it, it.decorView) }
        val oldBehavior = insets?.systemBarsBehavior
        val previousInsets = decor?.let { androidx.core.view.ViewCompat.getRootWindowInsets(it) }
        val statusWasVisible = previousInsets?.isVisible(WindowInsetsCompat.Type.statusBars()) ?: true
        val navigationWasVisible = previousInsets?.isVisible(WindowInsetsCompat.Type.navigationBars()) ?: true
        insets?.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        insets?.hide(WindowInsetsCompat.Type.systemBars())
        window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window?.let { w ->
          w.attributes = w.attributes.apply { screenBrightness = effectiveBrightness / 100f }
        }
        onDispose {
          if (old != null) window?.let { w -> w.attributes = w.attributes.apply { screenBrightness = old } }
          if (oldBehavior != null) insets?.systemBarsBehavior = oldBehavior
          if (statusWasVisible) insets?.show(WindowInsetsCompat.Type.statusBars())
          if (navigationWasVisible) insets?.show(WindowInsetsCompat.Type.navigationBars())
        }
      }
      val wake = {
        showing = false
        PanelIdleClock.touch()
      }
      if (blank) {
        Box(Modifier.fillMaxSize().background(Color.Black).clickable(onClick = wake))
      } else {
        PanelScreensaver(temperatures, weatherRefreshToken, onWake = wake)
      }
    }
  }
}

@Composable
private fun PanelScreensaver(temperatures: PanelTemperatureDisplay, weatherRefreshToken: Int, onWake: () -> Unit) {
  val context = LocalContext.current
  var now by remember { mutableStateOf(Date()) }
  var weather by remember { mutableStateOf<WeatherReading?>(null) }
  var phase by remember { mutableStateOf(0) }
  LaunchedEffect(Unit) {
    while (isActive) { now = Date(); delay(1000) }
  }
  LaunchedEffect(weatherRefreshToken, temperatures.useWeather) {
    if (!temperatures.useWeather) {
      weather = null
      return@LaunchedEffect
    }
    while (isActive) {
      try { weather = SupWallWeatherService.load(context)?.let { SupWallWeatherService.fetch(it) } }
      catch (e: kotlinx.coroutines.CancellationException) { throw e }
      catch (_: Exception) { weather = null }
      delay(if (weather == null) 60_000L else 30 * 60_000L)
    }
  }
  LaunchedEffect(Unit) {
    while (isActive) { delay(120); phase = (phase + 1) % 120 }
  }
  val locale = Locale.getDefault()
  val green = Color(0xFF00CF39)
  val indoorValue = temperatures.indoor
  val weatherOutdoor = if (temperatures.useWeather) panelTemperatureText(weather?.temperature) else null
  val outdoorValue = temperatures.outdoor ?: weatherOutdoor
  val showIndoor = temperatures.showIndoor
  val showOutdoor = temperatures.showOutdoor
  val clockOnly = !showIndoor && !showOutdoor
  BoxWithConstraints(Modifier.fillMaxSize().background(Color.Black).clickable(onClick = onWake)) {
    val unit = minOf(maxWidth.value, maxHeight.value * 0.75f) / 100f
    Column(Modifier.fillMaxSize().padding(12.dp),
      horizontalAlignment = Alignment.CenterHorizontally,
      verticalArrangement = Arrangement.SpaceEvenly) {
      Row(
        modifier = Modifier.offset(y = (-unit * 2f).dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
      ) {
        Image(painterResource(R.drawable.logo), contentDescription = "SupWall Panel",
          modifier = Modifier.size((unit * 8.5f).dp))
        Text("SupWall Panel", fontSize = (unit * 6.8f).sp, fontWeight = FontWeight.Bold, color = green)
      }
      Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Row(horizontalArrangement = Arrangement.spacedBy((unit * 1.5f).dp)) {
          Text(SimpleDateFormat("HH:mm", locale).format(now), modifier = Modifier.alignByBaseline(),
            fontSize = (unit * (if (clockOnly) 30 else 27)).sp,
            lineHeight = (unit * (if (clockOnly) 34 else 29)).sp, fontWeight = FontWeight.SemiBold, color = Color.White, maxLines = 1)
          Text(SimpleDateFormat("ss", locale).format(now), modifier = Modifier.alignByBaseline(),
            fontSize = (unit * 7).sp, fontWeight = FontWeight.Medium, color = Color.LightGray, maxLines = 1)
        }
        Text(SimpleDateFormat("EEEE, d MMMM yyyy", locale).format(now).replaceFirstChar { it.titlecase(locale) },
          fontSize = (unit * 4.7f).sp, color = Color.LightGray, textAlign = TextAlign.Center)
      }
      if (showIndoor || showOutdoor) {
        Column(verticalArrangement = Arrangement.spacedBy((unit * 6).dp)) {
          if (showIndoor) TemperatureRow(indoorValue, androidx.compose.ui.res.stringResource(R.string.supwall_saver_home), unit, green, true, null, phase)
          if (showOutdoor) TemperatureRow(outdoorValue, androidx.compose.ui.res.stringResource(R.string.supwall_saver_outside), unit, green, false,
            weather?.code?.takeIf { temperatures.useWeather }, phase)
        }
      }
    }
  }
}

@Composable
private fun TemperatureRow(value: String?, label: String, unit: Float, green: Color,
  home: Boolean, code: Int?, phase: Int) {
  Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy((unit * 4).dp)) {
    Canvas(Modifier.size((unit * 16).dp)) {
      val w = size.width
      val h = size.height
      val stroke = w * 0.045f
      fun line(x1: Float, y1: Float, x2: Float, y2: Float) =
        drawLine(Color.White, Offset(w*x1,h*y1), Offset(w*x2,h*y2), stroke, StrokeCap.Round)
      if (home) {
        val house = Path().apply {
          moveTo(w*.08f,h*.45f); lineTo(w*.5f,h*.1f); lineTo(w*.92f,h*.45f)
          moveTo(w*.2f,h*.36f); lineTo(w*.2f,h*.9f); lineTo(w*.8f,h*.9f); lineTo(w*.8f,h*.36f)
        }
        drawPath(house, Color.White, style = Stroke(stroke))
        for (x in listOf(.36f,.53f)) for (y in listOf(.49f,.66f))
          drawRect(Color.White, Offset(w*x,h*y), Size(w*.11f,h*.11f))
      } else if (code == 0) {
        drawCircle(Color.White,w*.21f,Offset(w*.5f,h*.5f),style=Stroke(stroke))
        for (i in 0..7) {
          val a=i*Math.PI/4+phase*Math.PI/240
          val x=kotlin.math.cos(a).toFloat(); val y=kotlin.math.sin(a).toFloat()
          line(.5f+x*.29f,.5f+y*.29f,.5f+x*.43f,.5f+y*.43f)
        }
      } else if (code == null) {
        line(.5f,.15f,.5f,.67f)
        drawCircle(Color.White,w*.13f,Offset(w*.5f,h*.76f),style=Stroke(stroke))
      } else {
        val cloud = Path().apply {
          moveTo(w*.24f,h*.55f)
          cubicTo(w*.02f,h*.54f,w*.02f,h*.27f,w*.24f,h*.26f)
          cubicTo(w*.27f,h*.04f,w*.63f,h*.02f,w*.68f,h*.28f)
          cubicTo(w*.96f,h*.22f,w*.98f,h*.55f,w*.76f,h*.55f)
          close()
        }
        drawPath(cloud,Color.White,style=Stroke(stroke))
        val snow=code in listOf(71,73,75,77,85,86)
        val rain=code in listOf(51,53,55,56,57,61,63,65,66,67,80,81,82,95,96,99)
        if (snow || rain) for (i in 0..2) {
          val x=.25f+i*.25f
          val y=.64f+((phase+i*5)%15)/15f*.18f
          if(snow) {
            line(x,y-.05f,x,y+.05f);line(x-.045f,y-.025f,x+.045f,y+.025f)
            line(x-.045f,y+.025f,x+.045f,y-.025f)
          } else line(x,y,x-.04f,y+.08f)
        }
        if(code==45 || code==48) for(i in 0..2) line(.2f,.65f+i*.09f,.8f,.65f+i*.09f)
      }
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
      Box(Modifier.width(3.dp).height((unit * 14).dp).background(green))
      Column(Modifier.padding(start=(unit*4).dp).width((unit*44).dp)) {
        Text(value?.let { java.text.NumberFormat.getNumberInstance(Locale.getDefault()).apply { minimumFractionDigits = 1; maximumFractionDigits = 1 }.format(it.toDouble()) + "°C" } ?: "—", color=Color.White,
          fontSize=(unit*8).sp,fontWeight=FontWeight.SemiBold,maxLines=1)
        Text(label,color=Color.White,fontSize=(unit*4.5f).sp)
      }
    }
  }
}
