package org.supla.android.features.supwall
// GPL-2.0-or-later. Extracted from SUPLA(t)/LocalPanelScreen.kt.
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.*
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.*
import androidx.compose.ui.unit.*
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.delay
import kotlin.math.*
import org.supla.android.R
import org.supla.android.features.localpanel.*
import org.supla.android.data.source.remote.hvac.SuplaHvacThermometerType

private fun trvHeatingConfirmed(device: ZigbeeDevice): Boolean =
  device.reachable == true && device.thermostatHeating == true &&
    device.thermostatHeatingReadAtMs?.let { System.currentTimeMillis() - it in 0L..600_000L } == true

// Refresh presentation only, without sending any Zigbee requests.
@Composable
private fun trvExternalSensorProgress(controller: ZigbeeController, eui: String,
  refresh: Boolean): SuplaHvacLocalPolicy.WindowProgress {
  var now by remember(eui) { mutableStateOf(System.currentTimeMillis()) }
  LaunchedEffect(eui, refresh) {
    if (refresh) while (true) {
      now = System.currentTimeMillis()
      delay(1000L)
    }
  }
  return now.let { controller.trvWindowProgress(eui, System.currentTimeMillis()) }
}

private fun trvExternalSensorStatus(progress: SuplaHvacLocalPolicy.WindowProgress,
  online: Boolean, physicallyOff: Boolean, cooling: Boolean, compact: Boolean = false): String? {
  val pending = if (compact) "Oczekuje na wyłączenie" else "Zewnętrzny czujnik – oczekiwanie na potwierdzenie wyłączenia"
  return when (progress.phase) {
    SuplaHvacLocalPolicy.WindowPhase.COUNTDOWN -> if (compact) "Wyłączenie za ${progress.seconds} s"
      else "Wyłączenie przez zewnętrzny czujnik za ${progress.seconds} s"
    SuplaHvacLocalPolicy.WindowPhase.STARTING -> if (compact) "Rozpoczynanie odliczania" else "Zewnętrzny czujnik – rozpoczynanie odliczania"
    SuplaHvacLocalPolicy.WindowPhase.PENDING -> pending
    SuplaHvacLocalPolicy.WindowPhase.BLOCKED -> when {
      !online -> if (compact) "Ostatnio wyłączony · offline" else "Ostatnio wyłączony przez zewnętrzny czujnik – brak łączności"
      !physicallyOff -> pending
      compact -> "Wył. przez zewnętrzny czujnik"
      else -> "Wyłączony przez zewnętrzny czujnik"
    }
    SuplaHvacLocalPolicy.WindowPhase.PRIORITY -> when (progress.priority) {
      SuplaHvacLocalPolicy.Decision.PROTECTION -> if (compact) "Ochrona ma pierwszeństwo"
        else "Zewnętrzny czujnik – ochrona ${if (cooling) "przed przegrzaniem" else "przeciwzamrożeniowa"} ma pierwszeństwo"
      SuplaHvacLocalPolicy.Decision.SENSOR_ERROR -> "Brak odczytu temperatury"
      SuplaHvacLocalPolicy.Decision.SENSOR_ERROR_ON -> "Brak odczytu – praca awaryjna"
      SuplaHvacLocalPolicy.Decision.AUX_LIMIT -> if (compact) "Ograniczenie temperatury"
        else "Zewnętrzny czujnik – ograniczenie temperatury ma pierwszeństwo"
      else -> "Ochrona ma pierwszeństwo"
    }
    SuplaHvacLocalPolicy.WindowPhase.RESUMING -> if (compact) "Oczekuje na wznowienie"
      else "Oczekiwanie na potwierdzenie wznowienia"
    else -> null
  }
}

private fun trvTemperature(value: Double?): String =
  value?.let { String.format(java.util.Locale.forLanguageTag("pl-PL"), "%.1f °C", it) } ?: "—"

private fun trvHumidity(value: Double?): String =
  value?.takeIf { it.isFinite() && it in 0.0..100.0 }
    ?.let { String.format(java.util.Locale.forLanguageTag("pl-PL"), "%.1f%%", it) } ?: "— %"

// Use the same green as the WallPanel header and shared form buttons.
private fun trvAccentColor(): Color = PanelFormActionGreen

@Composable
private fun TrvTemperatureDial(value: Int?, enabled: Boolean, range: ZigbeeThermostatRange,
  diameter: Dp, onPreview: (Int) -> Unit, onCommit: (Int) -> Unit, onCancel: () -> Unit, off: Boolean = false,
  currentTemperatureCelsius: Double? = null, previewing: Boolean = false, heatingActive: Boolean = false) {
  val preview by rememberUpdatedState(onPreview)
  val commit by rememberUpdatedState(onCommit)
  val cancel by rememberUpdatedState(onCancel)
  val active = trvAccentColor()
  val track = MaterialTheme.colorScheme.outlineVariant
  val temperatureColor = MaterialTheme.colorScheme.onSurface
  val heatingColor = if (MaterialTheme.colorScheme.surface.luminance() < 0.4f)
    Color(0xFFFF7777) else Color(0xFFD32F2F)
  val targetTextColor = if (heatingActive) heatingColor else temperatureColor
  val measuredMarkerColor = if (heatingActive) heatingColor else temperatureColor
  val disabledTrack = (if (heatingActive) heatingColor else temperatureColor).copy(alpha = 0.35f)
  val minimumCenti = range.min
  val maximumCenti = range.max
  // Keep the familiar Gen2 5–35°C dial with its disabled 30–35°C segment.
  val scaleMax = if (range == ZigbeeThermostatRange.GEN2) 3500 else maximumCenti
  val span = (scaleMax - minimumCenti).toFloat()
  val maxSweep = 270f * (maximumCenti - minimumCenti) / span
  val measured = currentTemperatureCelsius?.takeIf { it.isFinite() && it > -273.0 }
  val targetSweep = value?.let { 270f * (it.coerceIn(minimumCenti, maximumCenti) - minimumCenti) / span }
  val measuredSweep = measured?.takeIf { it * 100 in minimumCenti.toDouble()..scaleMax.toDouble() }?.let { (270.0 * (it * 100 - minimumCenti) / span).toFloat() }
  // Animate only presentation; never interpolate the actual reported values or
  // delay the user's finger while dragging. Nothing here sends Zigbee writes.
  val animatedTarget = if (targetSweep != null) animateFloatAsState(targetSweep,
    animationSpec = if (previewing) snap() else tween(300), label = "TRV target") else null
  val animatedMeasured = if (measuredSweep != null) animateFloatAsState(measuredSweep,
    animationSpec = tween(450), label = "TRV measurement") else null
  fun selectAt(position: Offset, width: Float, height: Float): Int? {
    val dx = position.x - width / 2f
    val dy = position.y - height / 2f
    if (dx * dx + dy * dy < (width * 0.24f) * (width * 0.24f)) return null
    val angle = ((Math.toDegrees(atan2(dy.toDouble(), dx.toDouble())) - 135.0 + 360.0) % 360.0)
    val sweep = if (angle > 270.0) {
      if (angle > 315.0) 0.0 else 270.0
    } else angle
    val centi = range.round((minimumCenti + sweep / 270.0 * span).roundToInt().coerceIn(minimumCenti, maximumCenti)) ?: return null
    return centi
  }
  Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
    Box(Modifier.size(diameter), contentAlignment = Alignment.Center) {
      Canvas(Modifier.fillMaxSize()
        .pointerInput(enabled, range) {
          if (enabled) detectTapGestures {
            selectAt(it, size.width.toFloat(), size.height.toFloat())?.let(commit)
          }
        }
        .pointerInput(enabled, range) {
          var last: Int? = null
          if (enabled) detectDragGestures(
            onDragStart = { position ->
              last = selectAt(position, size.width.toFloat(), size.height.toFloat())
              last?.let(preview)
            },
            onDragEnd = { last?.let(commit); last = null },
            onDragCancel = { last = null; cancel() }
          ) { change, _ ->
            change.consume()
            selectAt(change.position, size.width.toFloat(), size.height.toFloat())?.let {
              last = it
              preview(it)
            }
          }
        }) {
        val width = 14.dp.toPx()
        val inset = width / 2 + 5.dp.toPx()
        val dialSize = Size(size.width - 2 * inset, size.height - 2 * inset)
        val top = Offset(inset, inset)
        val stroke = Stroke(width = width, cap = StrokeCap.Round)
        drawArc(track, 135f, 270f, false, topLeft = top, size = dialSize, style = stroke)
        if (maximumCenti < scaleMax)
          drawArc(disabledTrack, 135f + maxSweep, 270f - maxSweep, false, topLeft = top, size = dialSize, style = stroke)
        if (targetSweep != null) {
          val sweep = if (previewing) targetSweep else animatedTarget?.value ?: targetSweep
          if (sweep > 0) drawArc(active, 135f, sweep, false, topLeft = top, size = dialSize, style = stroke)
          val angle = Math.toRadians((135f + sweep).toDouble())
          val radius = dialSize.width / 2f
          val knob = Offset(center.x + (radius * cos(angle)).toFloat(), center.y + (radius * sin(angle)).toFloat())
          drawCircle(Color.White, radius = width * 0.72f, center = knob)
          drawCircle(active, radius = width * 0.55f, center = knob)
        }
        // Measured temperature has its own pointer inside the arc, even when the thermostat is off.
        measuredSweep?.let { sweep ->
          val angle = Math.toRadians(135.0 + (animatedMeasured?.value ?: sweep))
          val direction = Offset(cos(angle).toFloat(), sin(angle).toFloat())
          val tangent = Offset(-direction.y, direction.x)
          val radius = dialSize.width / 2f
          val tip = center + direction * (radius - width * 0.85f)
          val base = center + direction * (radius - width * 1.65f)
          val left = base + tangent * (width * 0.42f)
          val right = base - tangent * (width * 0.42f)
          val marker = Path().apply {
            moveTo(tip.x, tip.y)
            lineTo(left.x, left.y)
            lineTo(right.x, right.y)
            close()
          }
          drawPath(marker, color = measuredMarkerColor)
        }
      }
      Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text("Temperatura zadana", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
        Text(if (off) "OFF" else trvTemperature(value?.div(100.0)), style = MaterialTheme.typography.displayMedium,
          fontWeight = FontWeight.Bold, color = if (off) temperatureColor else targetTextColor)
        Spacer(Modifier.height(6.dp))
        Text("Temperatura aktualna", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
        Text(trvTemperature(measured), style = MaterialTheme.typography.headlineMedium,
          fontWeight = FontWeight.Bold, color = temperatureColor)
      }
      Row(Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(horizontal = 16.dp),
        horizontalArrangement = Arrangement.SpaceBetween) {
        Text(if (range == ZigbeeThermostatRange.GEN2) "5°C" else trvTemperature(minimumCenti / 100.0), style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold)
        Text(if (range == ZigbeeThermostatRange.GEN2) "35°C" else trvTemperature(scaleMax / 100.0), style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold)
      }
    }
  }
}

@Composable
internal fun ZigbeeTrvControlDialog(device: ZigbeeDevice, gatewayOnline: Boolean,
  mainTemperatureSensor: ZigbeeDevice?, auxiliaryTemperatureSensor: ZigbeeDevice?,
  auxiliaryAssigned: Boolean, windowAssigned: Boolean, windowEnabled: Boolean, windowSensor: ZigbeeDevice?,
  windowOpen: Boolean?, windowSyncPending: Boolean,
  sensorName: (ZigbeeDevice?) -> String,
  controller: ZigbeeController, onDismiss: () -> Unit) {
  val readAvailable = gatewayOnline && controller.canReadThermostat(device.eui64)
  val available = gatewayOnline && controller.canControlThermostat(device.eui64)
  var draft by remember(device.eui64) { mutableStateOf<Int?>(null) }
  var localTarget by remember(device.eui64) { mutableStateOf<Int?>(null) }
  var notice by remember(device.eui64) { mutableStateOf("") }
  var page by remember(device.eui64) { mutableStateOf(0) }
  val generalPage = page == 0
  val schedulePage = page == 1
  val timerPage = page == 2
  val generalScroll = rememberScrollState()
  var optionsExpanded by rememberSaveable(device.eui64) { mutableStateOf(false) }
  var scheduleBytes by remember(device.eui64) { mutableStateOf(controller.trvWeeklySchedule(device.eui64)) }
  var scheduleNow by remember(device.eui64) { mutableStateOf(System.currentTimeMillis()) }
  LaunchedEffect(device.eui64) {
    while (true) {
      val next = controller.trvWeeklySchedule(device.eui64)
      if (!next.contentEquals(scheduleBytes)) scheduleBytes = next
      scheduleNow = System.currentTimeMillis()
      delay(2000L)
    }
  }
  // A local clock updates the countdown and pending confirmations, without radio traffic.
  val windowProgress = trvExternalSensorProgress(controller, device.eui64, generalPage &&
    (windowAssigned || controller.trvPolicyHold(device.eui64)?.decision == SuplaHvacLocalPolicy.Decision.WINDOW))
  // scheduleNow also refreshes software-owned HVAC state every two seconds.
  val cooling = scheduleNow.let {
    controller.trvCoolingState(device.eui64).takeIf {
      controller.trvSubfunction(device.eui64) == SuplaHvacProtocol.Subfunction.COOL
    }
  }
  val confirmedRange = if (cooling != null) ZigbeeThermostatRange.GEN2 else device.heatRange
  val range = confirmedRange ?: ZigbeeThermostatRange.GEN2
  val physicallyOff = cooling == null && device.thermostatSystemMode == 0
  val heatingActive = cooling == null && !physicallyOff && gatewayOnline && trvHeatingConfirmed(device)
  val countdown = controller.activeTrvCountdown(device.eui64, scheduleNow)
  val held = scheduleNow.let { controller.trvHeldTarget(device.eui64) }
  val pendingSetpoint = if (held == null) device.thermostatPending[0x0012]?.value else null
  val hvac = if (cooling != null) ZigbeeTrvHvacProtocol.coolingControlState(
    available, cooling.enabled, cooling.centi, cooling.scheduled, cooling.override)
  else ZigbeeTrvHvacProtocol.controlState(
    available, held?.mode ?: device.thermostatSystemMode, held?.centi ?: device.thermostatSetpointCenti,
    device.thermostatLastSystemMode, device.thermostatLastSetpointCenti,
    pendingMode = if (held == null) device.thermostatPending[0x001C]?.value else null,
    pendingSetpoint = pendingSetpoint, scheduled = device.thermostatScheduleActive && countdown == null,
    temporaryOverride = device.thermostatScheduleOverride, range = confirmedRange ?: ZigbeeThermostatRange.WIRE)
  val selectedMode = if (countdown != null) null else if (hvac.programmed) 1 else hvac.physicalMode?.takeUnless { it == 1 }
  val powerOn = hvac.powerOn
  val selected = draft ?: localTarget ?: hvac.setpoint
  val displaySelected = selected
  // Held target is the saved intent, not the physical SystemMode.
  val displayOff = if (cooling != null) hvac.off else device.thermostatSystemMode?.let { it == 0 } ?: hvac.off
  fun submitTemperature(value: Int) {
    draft = null
    if (controller.setThermostatTemperature(device.eui64, value)) {
      localTarget = value
      notice = ""
    } else {
      localTarget = null
      notice = "Nie można teraz wysłać polecenia."
    }
  }
  // Optimistic selection bridges the one event-loop dispatch; controller
  // pending state survives closing and reopening this dialog.
  LaunchedEffect(localTarget, pendingSetpoint, device.thermostatSetpointCenti) {
    val target = localTarget
    if (target != null) {
      if (pendingSetpoint == target || device.thermostatSetpointCenti == target) localTarget = null
      else { delay(600L); if (localTarget == target) localTarget = null }
    }
  }
  LaunchedEffect(device.eui64, readAvailable) {
    if (readAvailable && device.isTrvGen2) controller.readThermostat(device.eui64)
  }
  // Window contacts report on change; opening this form must not poll them.
  val baseColors = MaterialTheme.colorScheme
  val dark = baseColors.surface.luminance() < 0.4f
  val suplaAccent = trvAccentColor()
  val onSuplaAccent = Color.White
  val suplaTextAccent = suplaAccent
  val trvSwitchColors = SwitchDefaults.colors(
    checkedThumbColor = Color.White, checkedTrackColor = suplaAccent,
    uncheckedThumbColor = Color.White, uncheckedTrackColor = if (dark) Color(0xFF626762) else Color(0xFF9EA29E),
    checkedBorderColor = Color.Transparent, uncheckedBorderColor = Color.Transparent,
    disabledCheckedThumbColor = Color.White, disabledCheckedTrackColor = suplaAccent.copy(alpha = 0.55f),
    disabledUncheckedThumbColor = Color.White.copy(alpha = 0.8f),
    disabledUncheckedTrackColor = if (dark) Color(0xFF4A514D) else Color(0xFFCED3D0),
    disabledCheckedBorderColor = Color.Transparent, disabledUncheckedBorderColor = Color.Transparent
  )
  val thermostatColors = baseColors.copy(
    primary = suplaAccent, onPrimary = onSuplaAccent
  )
  val deviceIndicators: @Composable (ZigbeeDevice?, Boolean) -> Unit = { source, isHeader ->
    val battery = source?.batteryPercent?.takeIf { it in 0..100 }
    val signal = source?.signalPercent?.takeIf { it in 0..100 }
    if (battery != null || signal != null) {
      fun qualityColor(percent: Int) = when {
        percent < 20 -> Color(0xFFD64545)
        percent < 50 -> Color(0xFFC99720)
        else -> suplaTextAccent
      }
      val iconSize = if (isHeader) 26.dp else 18.dp
      val valueStyle = if (isHeader) MaterialTheme.typography.titleMedium else MaterialTheme.typography.labelMedium
      Row(verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(if (isHeader) 12.dp else 8.dp)) {
        battery?.let {
          Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
            Icon(Icons.Default.BatteryStd, contentDescription = "Bateria",
              tint = qualityColor(it), modifier = Modifier.size(iconSize))
            Text("$it%", style = valueStyle, fontWeight = FontWeight.Bold)
          }
        }
        signal?.let {
          Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
            Icon(Icons.Default.SignalCellularAlt, contentDescription = "Sygnał Zigbee (LQI)",
              tint = qualityColor(it), modifier = Modifier.size(iconSize))
            Text("$it%", style = valueStyle, fontWeight = FontWeight.Bold)
          }
        }
      }
    }
  }
  PanelFormDialog(onDismissRequest = onDismiss,
    properties = DialogProperties(usePlatformDefaultWidth = false)) {
    MaterialTheme(colorScheme = thermostatColors) {
    Surface(color = MaterialTheme.colorScheme.surface, modifier = Modifier.fillMaxSize()) {
      Column(modifier = Modifier.fillMaxSize().padding(if (generalPage) 20.dp else 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Column(modifier = Modifier.weight(1f)
          .then(if (!generalPage) Modifier.fillMaxWidth() else Modifier.widthIn(max = 1200.dp)
            .fillMaxWidth().verticalScroll(generalScroll)),
          verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (timerPage) {
          ZigbeeTrvTimerEditor(device.eui64, controller, available, scheduleNow, hvac.setpoint, hvac.off,
            modifier = Modifier.weight(1f).fillMaxWidth())
        } else if (schedulePage) {
          if (cooling != null) Text("Harmonogram chłodzenia skonfigurujesz w SUPLA Cloud.")
          else ZigbeeTrvScheduleEditor(device.eui64, scheduleBytes, controller, scheduleNow,
            modifier = Modifier.weight(1f).fillMaxWidth())
        } else {
          BoxWithConstraints(Modifier.fillMaxWidth()) {
            val diameter = minOf(if (maxWidth >= 640.dp) 320.dp else 286.dp, maxWidth)
            // Keep the dial centered and only use side measurements when both gutters have enough room.
            val measurementsAside = maxWidth >= 700.dp
            // A built-in thermometer uses the valve's own battery and radio; show those only next to the header.
            val windowReading: @Composable () -> Unit = {
              if (windowAssigned && windowOpen == true) {
                val sensor = windowSensor
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                  Text("Czujnik okna", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface)
                  Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    Icon(zigbeeWindowIcon(true), contentDescription = null, modifier = Modifier.size(24.dp),
                      tint = MaterialTheme.colorScheme.error)
                    Text("Otwarte", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold,
                      color = MaterialTheme.colorScheme.error)
                  }
                  deviceIndicators(sensor, false)
                  if (!windowEnabled) Text("Reakcja wyłączona", style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
              }
            }
            val compactReading: @Composable (String, ZigbeeDevice?) -> Unit = { label, sensor ->
              Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(label, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold,
                  color = MaterialTheme.colorScheme.onSurface)
                Text(sensorName(sensor), style = MaterialTheme.typography.labelSmall,
                  fontWeight = FontWeight.Normal, color = MaterialTheme.colorScheme.onSurfaceVariant)
                val humidity = sensor?.humidityPercent?.takeIf { it.isFinite() && it in 0.0..100.0 }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                  Text(trvTemperature(sensor?.temperatureCelsius),
                    style = MaterialTheme.typography.titleLarge,
                    fontSize = 24.sp, lineHeight = 28.sp,
                    fontWeight = FontWeight.Bold)
                  humidity?.let {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                      Icon(zigbeeHumidityOutline, contentDescription = "Wilgotność", modifier = Modifier.size(18.dp))
                      Text(trvHumidity(it), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                    }
                  }
                }
                deviceIndicators(sensor, false)
              }
            }
            val measurements: @Composable () -> Unit = {
              Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                compactReading("Termometr główny", mainTemperatureSensor)
                if (auxiliaryAssigned) compactReading("Termometr dodatkowy", auxiliaryTemperatureSensor)
              }
            }
            val dial: @Composable () -> Unit = {
              TrvTemperatureDial(if (displayOff && draft == null) null else displaySelected,
                enabled = hvac.canSetTemperature && confirmedRange != null, range = range, diameter = diameter,
                onPreview = {
                  if (draft == null) controller.cancelUnsentThermostatTemperature(device.eui64)
                  draft = it
                }, onCommit = { submitTemperature(it) }, onCancel = { draft = null }, off = displayOff && draft == null,
                currentTemperatureCelsius = mainTemperatureSensor?.temperatureCelsius, previewing = draft != null,
                heatingActive = heatingActive)
            }
            val dialPanel: @Composable () -> Unit = {
              Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (measurementsAside) {
                  // Give the two side panels the same top baseline next to the dial.
                  val sideTop = diameter * 0.18f
                  Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
                    Column(Modifier.weight(1f).padding(top = sideTop, end = 4.dp),
                      verticalArrangement = Arrangement.spacedBy(16.dp)) {
                      compactReading("Termometr główny", mainTemperatureSensor)
                      if (auxiliaryAssigned) compactReading("Termometr dodatkowy", auxiliaryTemperatureSensor)
                    }
                    Box(Modifier.width(diameter)) { dial() }
                    Column(Modifier.weight(1f).padding(top = sideTop, start = 12.dp),
                      horizontalAlignment = Alignment.Start, verticalArrangement = Arrangement.spacedBy(16.dp)) {
                      windowReading()
                    }
                  }
                } else {
                  Column(Modifier.widthIn(max = 800.dp).fillMaxWidth()) { measurements() }
                  if (windowAssigned && windowOpen == true) {
                    Row(Modifier.widthIn(max = 800.dp).fillMaxWidth(),
                      horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterHorizontally),
                      verticalAlignment = Alignment.CenterVertically) {
                      Box(Modifier.weight(1f), contentAlignment = Alignment.Center) { windowReading() }
                    }
                  }
                  dial()
                }
                Row(Modifier.fillMaxWidth().heightIn(min = 40.dp), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                  verticalAlignment = Alignment.CenterVertically) {
                  if (cooling != null && cooling.running) {
                    Text("Chłodzenie", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, color = Color(0xFF2196F3))
                  } else if (heatingActive) {
                    Icon(zigbeeHeatingFlame, contentDescription = "Grzanie aktywne",
                      tint = Color(0xFFD32F2F), modifier = Modifier.size(26.dp))
                    Text("Grzanie", style = MaterialTheme.typography.headlineLarge, fontWeight = FontWeight.Bold, color = Color(0xFFD32F2F))
                  }
                }
                // Only an actual reported valve position is shown. Do not
                // infer it from the heating icon, PID or the setpoint.
                device.thermostatValveOpeningPercent?.takeIf {
                  gatewayOnline && controller.deviceAvailability(device) == true
                }?.let { opening ->
                  val valveAccent = if (dark) Color(0xFFFF7777) else Color(0xFFD32F2F)
                  Column(Modifier.widthIn(max = 320.dp).fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                      horizontalArrangement = Arrangement.SpaceBetween) {
                      Text("Otwarcie zaworu", style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Bold)
                      Text("$opening%", style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold, color = if (opening > 0) valveAccent else MaterialTheme.colorScheme.onSurface)
                    }
                    LinearProgressIndicator(progress = { opening / 100f },
                      modifier = Modifier.fillMaxWidth().height(6.dp), color = valveAccent,
                      trackColor = MaterialTheme.colorScheme.surfaceVariant)
                  }
                }
                trvExternalSensorStatus(windowProgress,
                  online = gatewayOnline && controller.deviceAvailability(device) == true,
                  physicallyOff = device.thermostatSystemMode == 0,
                  cooling = cooling != null)?.let { status ->
                  Text(status, style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Bold, textAlign = TextAlign.Center,
                    color = if (windowProgress.phase == SuplaHvacLocalPolicy.WindowPhase.RESUMING)
                      MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.error)
                }
                if (!device.isTrvGen2 && confirmedRange == null) {
                  Text("Oczekiwanie na zakres temperatury", style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                } else {
                  // The dial already shows the range; reserve space above the temperature buttons.
                  Spacer(Modifier.height(16.dp))
                }
                Row(modifier = Modifier.widthIn(max = 400.dp).fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                  horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                  OutlinedButton(modifier = Modifier.weight(1f), colors = ButtonDefaults.buttonColors(),
                    contentPadding = PaddingValues(horizontal = 12.dp),
                    enabled = hvac.canSetTemperature && confirmedRange != null && selected != null && selected > range.min,
                    onClick = { selected?.let { submitTemperature((it - ZigbeeTrvHvacProtocol.STEP).coerceIn(
                      range.min, range.max)) } }) {
                    Text("−", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                  }
                  // Reserve the same gap whether PID is active or not.
                  Box(Modifier.width(100.dp), contentAlignment = Alignment.Center) {
                    if (cooling == null && gatewayOnline && device.thermostatPidEnabled == true) {
                      Text("PID", style = MaterialTheme.typography.titleMedium, fontSize = 24.sp,
                        lineHeight = 28.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onSurface)
                    }
                  }
                  OutlinedButton(modifier = Modifier.weight(1f), colors = ButtonDefaults.buttonColors(),
                    contentPadding = PaddingValues(horizontal = 12.dp),
                    enabled = hvac.canSetTemperature && confirmedRange != null && selected != null && selected < range.max,
                    onClick = { selected?.let { submitTemperature((it + ZigbeeTrvHvacProtocol.STEP).coerceIn(
                      range.min, range.max)) } }) {
                    Text("+", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                  }
                }
              }
            }
            val controls: @Composable () -> Unit = {
              Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                HorizontalDivider()
                Text("Tryb pracy", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold,
                  color = MaterialTheme.colorScheme.onSurface)
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                  OutlinedButton(modifier = Modifier.heightIn(min = 52.dp), enabled = hvac.canChangePower,
                    border = BorderStroke(1.dp, if (hvac.canChangePower) suplaAccent else MaterialTheme.colorScheme.outlineVariant),
                    onClick = {
                      draft = null
                      localTarget = null
                      notice = if (controller.setThermostatPower(device.eui64, !powerOn)) ""
                        else "Nie można teraz zmienić stanu."
                    }, contentPadding = PaddingValues(horizontal = 10.dp)) {
                    Icon(Icons.Default.PowerSettingsNew, contentDescription = if (powerOn) "Wyłącz" else "Włącz",
                      tint = if (powerOn) suplaTextAccent else MaterialTheme.colorScheme.onSurfaceVariant,
                      modifier = Modifier.size(26.dp))
                  }
                  for ((mode, label) in listOf(4 to "Ręczny", 1 to "Program")) {
                    if (selectedMode == mode) {
                      Button(modifier = Modifier.weight(1f).heightIn(min = 52.dp),
                        colors = ButtonDefaults.buttonColors(disabledContainerColor = suplaAccent,
                          disabledContentColor = onSuplaAccent), onClick = {},
                        enabled = false, contentPadding = PaddingValues(horizontal = 4.dp)) {
                        Text("$label ✓", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                      }
                    } else {
                      OutlinedButton(modifier = Modifier.weight(1f).heightIn(min = 52.dp), enabled = available,
                        border = BorderStroke(1.dp, if (available) suplaAccent else MaterialTheme.colorScheme.outlineVariant),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.onSurface),
                        onClick = {
                          notice = if (controller.setThermostatMode(device.eui64, mode)) ""
                            else if (mode == 1) "Najpierw ustaw harmonogram tygodniowy w SUPLA."
                            else "Nie można teraz wysłać polecenia."
                        }, contentPadding = PaddingValues(horizontal = 4.dp)) {
                        Text(label, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                      }
                    }
                  }
                }
                Spacer(Modifier.height(16.dp))
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                  .clickable { optionsExpanded = !optionsExpanded }.padding(vertical = 6.dp),
                  verticalAlignment = Alignment.CenterVertically) {
                  Icon(Icons.Filled.PlayArrow, contentDescription = if (optionsExpanded) "Zwiń" else "Rozwiń",
                    modifier = Modifier.size(32.dp).rotate(if (optionsExpanded) 90f else 0f),
                    tint = MaterialTheme.colorScheme.onSurface)
                  Text("Opcje", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface)
                }
                if (optionsExpanded) {
                Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                  horizontalArrangement = Arrangement.SpaceBetween) {
                  Text("Zmiana temperatury włącza tryb ręczny", modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Bold)
                  Switch(checked = device.thermostatSwitchToManual, enabled = available, colors = trvSwitchColors,
                    onCheckedChange = { controller.setTrvSwitchesToManual(device.eui64, it) })
                }
                if (device.isTrvGen2 || device.thermostatChildLock != null) Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                  horizontalArrangement = Arrangement.SpaceBetween) {
                  Text("Blokada rodzicielska", modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Bold)
                  val locked = device.thermostatChildLock
                  if (locked == null) Text("Nie odczytano", style = MaterialTheme.typography.bodySmall)
                  else Switch(checked = locked, colors = trvSwitchColors,
                    enabled = available && !device.thermostatPending.containsKey(0x10000),
                    onCheckedChange = { enabled ->
                      notice = if (controller.setThermostatChildLock(device.eui64, enabled)) ""
                        else "Nie można teraz zmienić blokady."
                    })
                }
                val calibrationWaiting = scheduleNow.let {
                  device.thermostatCalibrationUntilElapsedMs > android.os.SystemClock.elapsedRealtime()
                }
                // Do not infer native PID capability from the thermostat cluster alone.
                val pidProfile = device.thermostatPidProfile
                val pidEnabled = device.thermostatPidEnabled
                if (pidProfile != null && pidEnabled != null) {
                  Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("Regulacja PID", modifier = Modifier.weight(1f),
                      style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Bold)
                    Switch(checked = pidEnabled, colors = trvSwitchColors,
                      enabled = available && !calibrationWaiting &&
                        !device.thermostatPending.containsKey(pidProfile.attributeKey),
                      onCheckedChange = { enabled ->
                        notice = if (controller.setThermostatPid(device.eui64, enabled)) ""
                          else "Nie można teraz zmienić regulacji PID."
                      })
                  }
                }
                if (device.isTrvGen2) Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                  horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                  val autoWindow = device.thermostatAutoWindow
                  val autoWindowEnabled = autoWindow.enabled
                  val autoWindowPending = ZigbeeTrvAutoWindow.ATTRIBUTE_KEY in device.thermostatPending
                  Column(Modifier.weight(1f)) {
                    Text("Automatyczne wykrywanie okna",
                      style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Bold)
                    if (autoWindowPending) Text("Oczekiwanie na potwierdzenie",
                      style = MaterialTheme.typography.bodySmall)
                  }
                  when {
                    autoWindow == ZigbeeTrvAutoWindowState.UNSUPPORTED ->
                      Text("Nieobsługiwane", style = MaterialTheme.typography.bodySmall)
                    autoWindowEnabled == null ->
                      Text("Nie odczytano", style = MaterialTheme.typography.bodySmall)
                    else -> Switch(checked = autoWindowEnabled, colors = trvSwitchColors,
                      enabled = available && controller.deviceAvailability(device) == true &&
                        !calibrationWaiting && !autoWindowPending,
                      onCheckedChange = { enabled ->
                        notice = if (controller.setThermostatAutoWindow(device.eui64, enabled)) ""
                          else "Nie można teraz zmienić automatycznego wykrywania okna."
                      })
                  }
                }
                Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                  horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                  Column(Modifier.weight(1f)) {
                    Text("Zewnętrzny czujnik okna", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Bold)
                    if (!windowAssigned) Text("Nieprzypisany", style = MaterialTheme.typography.bodySmall)
                    else if (windowSyncPending) Text("Oczekuje na synchronizację z Cloud", style = MaterialTheme.typography.bodySmall)
                  }
                  Switch(checked = windowEnabled, colors = trvSwitchColors, enabled = windowAssigned,
                    onCheckedChange = { enabled ->
                      notice = if (controller.setTrvWindowEnabled(device.eui64, enabled)) ""
                        else "Nie udało się zmienić reakcji na otwarte okno."
                    })
                }
                if (device.isTrvGen2) Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                  horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                  Column(Modifier.weight(1f)) {
                    Text("Kalibracja głowicy", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Bold)
                    Text(when {
                      calibrationWaiting -> "Oczekiwanie na wynik"
                      device.thermostatCalibrationStatus == null -> "Brak odczytu wyniku"
                      device.thermostatCalibrationStatus == 0 -> "Ostatni wynik: poprawna"
                      else -> "Ostatni wynik: błąd"
                    }, style = MaterialTheme.typography.bodySmall)
                  }
                  Switch(checked = calibrationWaiting, colors = trvSwitchColors,
                    enabled = available && !calibrationWaiting && device.thermostatPending.isEmpty() &&
                      device.thermostatCalibrationStatus != null,
                    onCheckedChange = { checked ->
                      if (checked) notice = if (controller.calibrateThermostat(device.eui64)) ""
                        else "Nie można teraz uruchomić kalibracji."
                    })
                }
                }
                if (countdown != null) {
                  val end = java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT, java.text.DateFormat.SHORT)
                    .format(java.util.Date(countdown.endsAtMs))
                  Text("Timer aktywny – do $end", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Bold)
                } else if (selectedMode == null) Text(if (device.thermostatSystemMode == 1)
                  "Własny program głowicy – wybierz Ręczny lub program SUPLA."
                  else when (device.thermostatLastSystemMode) {
                    0 -> "Ostatni tryb: Wył. (niepotwierdzony)"
                    1 -> "Ostatni tryb: Program (niepotwierdzony)"
                    4 -> "Ostatni tryb: Ręczny (niepotwierdzony)"
                    else -> "Tryb nieodczytany"
                  }, style = MaterialTheme.typography.bodySmall)
                if (hvac.programmed) {
                  val schedule = ZigbeeTrvSchedule.parse(scheduleBytes)
                  if (schedule != null) {
                    val calendar = java.util.Calendar.getInstance().apply { timeInMillis = scheduleNow }
                    val current = schedule.targetAt(ZigbeeTrvSchedule.currentQuarter(calendar))
                    val next = schedule.nextTarget(calendar)
                    val until = schedule.overrideUntil(calendar)
                    fun targetLabel(t: ZigbeeTrvSchedule.Target) = if (t.mode == 0) "OFF" else trvTemperature(t.centi?.div(100.0))
                    Text("Aktualnie: " + targetLabel(current), style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Bold)
                    if (next != null && until != Long.MAX_VALUE) {
                      val minutes = ((until - scheduleNow + 59999L) / 60000L).coerceAtLeast(0)
                      Text("Następnie: " + targetLabel(next) + " za ${minutes / 60} godz. ${minutes % 60} min.",
                        style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Bold)
                    }
                  }
                }
                if (cooling != null && controller.trvHvacLinks(device.eui64).source == null)
                  Text("Chłodzenie – wybierz źródło chłodu w Cloud", style = MaterialTheme.typography.bodySmall)
                if (device.thermostatScheduleOverride) Text("Temperatura tymczasowa – do następnej zmiany programu.",
                  style = MaterialTheme.typography.bodySmall)
                if (!available) Text(if (!gatewayOnline) "Bramka niedostępna" else "Głowica niedostępna lub bramka zajęta")
                else if (selected == null && hvac.canSetTemperature)
                  Text("Brak odczytu temperatury zadanej – ustaw ją pokrętłem.", style = MaterialTheme.typography.bodySmall)
                val status = notice.ifBlank { device.thermostatWriteStatus.orEmpty() }
                if (status.isNotBlank()) Text(status, style = MaterialTheme.typography.bodySmall)
              }
            }
            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally,
              verticalArrangement = Arrangement.spacedBy(8.dp)) {
              dialPanel()
              Column(Modifier.widthIn(max = 800.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                controls()
              }
            }
          }
        }
        }
        HorizontalDivider()
        Row(modifier = Modifier.widthIn(max = 800.dp).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp),
          verticalAlignment = Alignment.CenterVertically) {
          if (generalPage) OutlinedButton(modifier = Modifier.weight(1f),
            colors = ButtonDefaults.buttonColors(), border = null, enabled = readAvailable,
            contentPadding = PaddingValues(horizontal = 4.dp),
            onClick = {
              draft = null
              notice = if (controller.readThermostat(device.eui64)) "Wysłano zapytanie o aktualne wartości."
                else "Nie można teraz odczytać głowicy."
            }) { Text("Odśwież", fontWeight = FontWeight.Bold) }
          for ((label, targetPage) in listOf("Ogólne" to 0, "Tydzień" to 1, "Timer" to 2)) {
            OutlinedButton(modifier = Modifier.weight(1f), enabled = page != targetPage,
              border = BorderStroke(1.dp, suplaAccent),
              colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.onSurface,
                disabledContainerColor = suplaAccent, disabledContentColor = onSuplaAccent),
              contentPadding = PaddingValues(horizontal = 4.dp),
              onClick = { page = targetPage }) { Text(label, fontWeight = FontWeight.Bold) }
          }
          OutlinedButton(modifier = Modifier.weight(1f), colors = ButtonDefaults.buttonColors(), border = null,
            contentPadding = PaddingValues(horizontal = 4.dp), onClick = onDismiss) { Text("Zamknij", fontWeight = FontWeight.Bold) }
        }
      }
    }
    }
  }
}
