package org.supla.android.features.localpanel

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import org.supla.android.R
import org.supla.android.data.ValuesFormatter
import org.supla.android.data.model.temperature.TemperatureCorrection
import org.supla.android.data.source.local.calendar.Hour
import org.supla.android.data.source.remote.hvac.SuplaHvacMode
import org.supla.android.data.source.remote.hvac.ThermostatSubfunction
import org.supla.android.events.LoadingTimeoutManager
import org.supla.android.features.details.thermostatdetail.timer.DeviceMode
import org.supla.android.features.details.thermostatdetail.timer.SetpointTemperature
import org.supla.android.features.details.thermostatdetail.timer.TimerDetailViewState
import org.supla.android.features.details.thermostatdetail.timer.ui.ThermostatTimerViewScope
import org.supla.android.features.details.thermostatdetail.timer.ui.View
import org.supla.core.shared.data.model.general.SuplaFunction
import org.supla.core.shared.infrastructure.LocalizedString
import org.supla.core.shared.infrastructure.localizedString
import org.supla.core.shared.usecase.channel.valueformatter.ValueFormatSpecification
import org.supla.core.shared.usecase.channel.valueformatter.ValueFormatter
import org.supla.core.shared.usecase.channel.valueformatter.types.InvalidValue
import java.util.Calendar
import java.util.Date
import kotlin.math.roundToInt

private object LocalTrvTimerFormatter : ValueFormatter() {
  override val defaultFormatSpecification = ValueFormatSpecification.ThermometerDefault.copy(withUnit = true)
  override val invalidValue = InvalidValue.Thermometer
}

private fun dateHour(date: Date): Hour = Calendar.getInstance().apply { time = date }.let {
  Hour(it.get(Calendar.HOUR_OF_DAY), it.get(Calendar.MINUTE))
}

/** Native SUPLA timer view, with the same gateway-owned countdown used by
 * Cloud requests. No coroutine in this editor controls the heating duration. */
@Composable
internal fun ZigbeeTrvTimerEditor(
  eui: String,
  controller: ZigbeeController,
  available: Boolean,
  now: Long,
  currentCenti: Int?,
  currentOff: Boolean,
  modifier: Modifier = Modifier
) {
  val sub = controller.trvSubfunction(eui)
  val cooling = sub == SuplaHvacProtocol.Subfunction.COOL
  val confirmedRange = if (cooling) ZigbeeThermostatRange.GEN2 else controller.heatRange(eui)
  val range = confirmedRange ?: ZigbeeThermostatRange.GEN2
  val minTemp = range.min / 100f
  val maxTemp = range.max / 100f
  val timer = controller.activeTrvCountdown(eui, now)
  val restoring = timer == null && controller.trvCountdown(eui) != null
  fun temperature(centi: Int): SetpointTemperature = if (cooling)
    SetpointTemperature.Cool(centi / 100f) else SetpointTemperature.Heat(centi / 100f)
  val initialDate = Date(now + 7L * 24L * 3600L * 1000L)
  var draft by remember(eui, sub, range) {
    val temp = temperature(currentCenti ?: if (cooling) 2400 else 2100)
    mutableStateOf(TimerDetailViewState(
      thermometerValueFormatter = LocalTrvTimerFormatter,
      channelFunction = SuplaFunction.HVAC_THERMOSTAT.value,
      subfunction = if (cooling) ThermostatSubfunction.COOL else ThermostatSubfunction.HEAT,
      minTemperature = minTemp, maxTemperature = maxTemp,
      temperature = temp, currentTemperatureString = temp.toString(DeviceMode.MANUAL, LocalTrvTimerFormatter),
      selectedMode = if (currentOff) DeviceMode.OFF else DeviceMode.MANUAL,
      loadingState = LoadingTimeoutManager.LoadingState(initialLoading = false, loading = false),
      calendarValue = initialDate, calendarTimeValue = dateHour(initialDate)
    ))
  }
  var message by remember(eui) { mutableStateOf("") }

  LaunchedEffect(eui, sub, timer) {
    if (timer != null) {
      val temp = temperature(timer.targetCenti ?: currentCenti ?: if (cooling) 2400 else 2100)
      val mode = if (timer.targetMode == 0) DeviceMode.OFF else DeviceMode.MANUAL
      draft = draft.copy(selectedMode = mode, temperature = temp,
        currentTemperatureString = temp.toString(mode, LocalTrvTimerFormatter), editTime = false)
      message = ""
    } else draft = draft.copy(editTime = false)
  }

  fun updateTemperature(value: Float) {
    val rounded = confirmedRange?.round((value.coerceIn(minTemp, maxTemp) * 100).roundToInt()) ?: return
    val temp = temperature(rounded)
    draft = draft.copy(temperature = temp, currentTemperatureString = temp.toString(draft.selectedMode, LocalTrvTimerFormatter))
  }

  val state = draft.copy(
    currentDate = Date(now), isChannelOnline = available, isTimerOn = timer != null,
    timerEndDate = timer?.let { Date(it.endsAtMs) },
    currentMode = if (timer != null) {
      if (timer.targetMode == 0) SuplaHvacMode.OFF else sub.mode
    } else if (currentOff) SuplaHvacMode.OFF else sub.mode
  )

  val scope = object : ThermostatTimerViewScope {
    override fun toggleDeviceMode(deviceMode: DeviceMode) {
      draft = draft.copy(selectedMode = deviceMode,
        currentTemperatureString = draft.temperature?.toString(deviceMode, LocalTrvTimerFormatter))
    }
    override fun onTemperatureChange(step: TemperatureCorrection) {
      val current = draft.temperature?.let { it.setpointHeat ?: it.setpointCool } ?: 21f
      updateTemperature(current + if (step == TemperatureCorrection.UP) 0.5f else -0.5f)
    }
    override fun onTemperatureChange(temperature: Float) = updateTemperature(temperature)
    override fun onTemperatureChange(range: ClosedFloatingPointRange<Float>) {}
    override fun toggleSelectorMode() { draft = draft.copy(showCalendar = !draft.showCalendar) }
    override fun onDateChanged(selectedDateMillis: Long?) { draft = draft.copy(calendarValue = selectedDateMillis?.let(::Date)) }
    override fun onTimerDaysChange(days: Int) { draft = draft.copy(timerDays = days) }
    override fun onTimerHoursChange(hours: Int) { draft = draft.copy(timerHours = hours) }
    override fun onTimerMinutesChange(minutes: Int) { draft = draft.copy(timerMinutes = minutes) }
    override fun onTimeClicked() { draft = draft.copy(showTimePicker = true) }
    override fun onTimeChanged(hour: Hour) { draft = draft.copy(calendarTimeValue = hour, showTimePicker = false) }
    override fun onTimePickerDismiss() { draft = draft.copy(showTimePicker = false) }
    override fun editTimerCancel() { draft = draft.copy(editTime = false) }

    override fun onStartTimer() {
      val duration = state.getTimerDuration(Date()) ?: return
      val mode = if (draft.selectedMode == DeviceMode.OFF) SuplaHvacMode.OFF else sub.mode
      val centi = if (mode == SuplaHvacMode.OFF) null else
        (draft.temperature?.let { it.setpointHeat ?: it.setpointCool }?.times(100)?.roundToInt())
      val request = SuplaHvacProtocol.Request(mode, centi.takeIf { !cooling }, centi.takeIf { cooling })
      if (available && controller.startTrvCountdown(eui, request, duration)) {
        draft = draft.copy(editTime = false)
        message = ""
      } else message = "Nie można uruchomić Timera. Sprawdź dostępność i odczyt głowicy."
    }

    override fun editTimer() {
      val end = timer?.let { Date(it.endsAtMs) } ?: return
      val minutes = (((end.time - System.currentTimeMillis()).coerceAtLeast(0L) + 59_999L) / 60_000L)
        .coerceAtMost(365L * 1440L + 1439L)
      draft = draft.copy(editTime = true, timerDays = (minutes / 1440).toInt(),
        timerHours = (minutes / 60 % 24).toInt(), timerMinutes = (minutes % 60).toInt(),
        calendarValue = end, calendarTimeValue = dateHour(end))
    }

    override fun formatLeftTime(leftTime: Int?): LocalizedString {
      if (leftTime == null) return LocalizedString.Empty
      val seconds = leftTime.coerceAtLeast(0)
      val time = ValuesFormatter.getTimeString(hour = seconds / 3600 % 24,
        minute = seconds / 60 % 60, second = seconds % 60)
      val days = seconds / 86400
      return if (days > 0) localizedString("%s %s", LocalizedString.Quantity(R.plurals.day_pattern, days),
        LocalizedString.Constant(time)) else LocalizedString.Constant(time)
    }

    override fun cancelTimerStartManual() {
      message = if (available && controller.requestTrvHvac(eui, SuplaHvacMode.CMD_SWITCH_TO_MANUAL)) ""
        else "Nie można przełączyć na tryb ręczny."
    }

    override fun cancelTimerStartProgram() {
      message = if (available && controller.requestTrvHvac(eui, SuplaHvacMode.CMD_WEEKLY_SCHEDULE)) ""
        else "Nie można włączyć programu. Sprawdź harmonogram i połączenie."
    }
  }

  Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
    if (restoring) Text("Timer zakończony – oczekiwanie na przywrócenie poprzedniego trybu.",
      style = MaterialTheme.typography.bodySmall)
    if (!available) Text("Głowica niedostępna lub sterowana przez termostat nadrzędny.",
      style = MaterialTheme.typography.bodySmall)
    if (message.isNotBlank()) Text(message, style = MaterialTheme.typography.bodySmall)
    Box(Modifier.weight(1f).fillMaxSize()) { with(scope) { View(state) } }
  }
}
