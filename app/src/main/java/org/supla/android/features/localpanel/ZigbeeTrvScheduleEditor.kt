package org.supla.android.features.localpanel

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import org.supla.android.data.model.temperature.TemperatureCorrection
import org.supla.android.data.source.local.calendar.DayOfWeek
import org.supla.android.data.source.local.calendar.QuarterOfHour
import org.supla.android.data.source.remote.hvac.SuplaHvacMode
import org.supla.android.data.source.remote.hvac.SuplaScheduleProgram
import org.supla.android.data.source.remote.hvac.ThermostatSubfunction
import org.supla.android.events.LoadingTimeoutManager
import org.supla.android.features.details.thermostatdetail.schedule.ScheduleDetailViewScope
import org.supla.android.features.details.thermostatdetail.schedule.ScheduleDetailViewState
import org.supla.android.features.details.thermostatdetail.schedule.View
import org.supla.android.features.details.thermostatdetail.schedule.data.ProgramSettingsData
import org.supla.android.ui.views.schedule.editor.QuartersSelectionData
import org.supla.android.features.details.thermostatdetail.schedule.data.ScheduleDetailProgramBox
import org.supla.android.ui.views.schedule.editor.ScheduleTableBox
import org.supla.android.ui.views.schedule.ScheduleDetailEntryBoxKey
import org.supla.android.ui.views.schedule.editor.ScheduleTableState
import org.supla.android.ui.views.schedule.editor.WeeklyScheduleEditorState
import org.supla.core.shared.data.model.general.SuplaFunction
import org.supla.core.shared.data.model.thermometer.TemperatureUnit
import org.supla.core.shared.infrastructure.LocalizedString
import org.supla.core.shared.infrastructure.localizedString
import java.util.Calendar
import java.util.Locale
import kotlin.math.roundToInt

// The native SUPLA schedule view is shared with the Cloud thermostat UI.
// This adapter only changes the editor; the tablet remains the schedule owner.
@Composable
internal fun ZigbeeTrvScheduleEditor(
  eui: String,
  currentBytes: ByteArray,
  controller: ZigbeeController,
  now: Long,
  modifier: Modifier = Modifier
) {
  val confirmedRange = controller.heatRange(eui)
  val range = confirmedRange ?: ZigbeeThermostatRange.GEN2
  val minTemp = range.min / 100f
  val maxTemp = range.max / 100f
  var baseline by remember(eui) { mutableStateOf(currentBytes.copyOf()) }
  var edited by remember(eui) { mutableStateOf(ZigbeeTrvSchedule.parse(currentBytes) ?: ZigbeeTrvSchedule.empty()) }
  var selected by remember(eui) { mutableStateOf<SuplaScheduleProgram?>(null) }
  var quarters by remember(eui) { mutableStateOf<QuartersSelectionData?>(null) }
  var settings by remember(eui) { mutableStateOf<ProgramSettingsData?>(null) }
  var message by remember(eui) { mutableStateOf("") }

  val changed = !edited.bytes.contentEquals(baseline)
  val conflict = !currentBytes.contentEquals(baseline)
  LaunchedEffect(currentBytes) {
    // Do not discard an edit (including the open preset/quarter dialog) on a Cloud update.
    if (!changed && quarters == null && settings == null) {
      baseline = currentBytes.copyOf()
      edited = ZigbeeTrvSchedule.parse(currentBytes) ?: ZigbeeTrvSchedule.empty()
      selected = null
    }
  }

  fun selectable(program: SuplaScheduleProgram): Boolean =
    program.value == 0 || edited.bytes[(program.value - 1) * 5].toInt() != 0

  fun setSelection(program: SuplaScheduleProgram) {
    selected = if (selected == program || !selectable(program)) null else program
  }

  fun formatTemperature(value: Float): String = String.format(Locale.getDefault(), "%.1f", value)

  fun programAt(day: DayOfWeek, hour: Int): ScheduleTableBox {
    fun at(quarter: Int) = SuplaScheduleProgram.entries.first {
      it.value == edited.programIdAt(day.day * 96 + hour * 4 + quarter)
    }
    return ScheduleTableBox(at(0), at(1), at(2), at(3))
  }

  fun updateTemperature(value: Float?, raw: String) {
    val old = settings ?: return
    val centi = value?.takeIf { it.isFinite() && it in minTemp..maxTemp }?.let { (it * 100).roundToInt() }
    val valid = centi != null && centi % 50 == 0 && value != null && kotlin.math.abs(value * 100 - centi) < 0.001f
    settings = old.copy(
      setpointTemperatureHeat = if (valid) value else old.setpointTemperatureHeat,
      setpointTemperatureHeatString = raw,
      temperatureHeatCorrect = valid,
      setpointTemperatureHeatMinusAllowed = !valid || value!! > minTemp,
      setpointTemperatureHeatPlusAllowed = !valid || value!! < maxTemp
    )
  }

  val programs = remember(edited) {
    SuplaScheduleProgram.entries.filter { it.value != 0 }.plus(SuplaScheduleProgram.OFF).map { program ->
      val id = program.value
      val target = if (id == 0) null else edited.programTarget(id)
      val configured = id == 0 || selectable(program)
      val temp = target?.centi?.div(100f)
      ScheduleDetailProgramBox(
        channelFunction = SuplaFunction.HVAC_THERMOSTAT.value,
        thermostatFunction = ThermostatSubfunction.HEAT,
        program = program,
        mode = if (configured) SuplaHvacMode.HEAT else SuplaHvacMode.NOT_SET,
        setpointTemperatureHeat = temp,
        setpointTemperatureCool = null,
        label = when {
          !configured -> LocalizedString.Constant("—")
          temp != null -> LocalizedString.Constant(formatTemperature(temp) + "°")
          else -> localizedString(R.string.turn_off)
        },
        iconRes = if (id == 0) R.drawable.ic_power_button else null
      )
    }
  }
  val table = remember(edited) {
    buildMap {
      for (day in DayOfWeek.entries) for (hour in 0..23)
        put(ScheduleDetailEntryBoxKey(day, hour.toShort()), programAt(day, hour))
    }
  }
  val calendar = Calendar.getInstance().apply { timeInMillis = now }
  val state = ScheduleDetailViewState(
    loadingState = LoadingTimeoutManager.LoadingState(initialLoading = false, loading = false),
    channelFunction = SuplaFunction.HVAC_THERMOSTAT.value,
    thermostatFunction = ThermostatSubfunction.HEAT,
    configTemperatureMin = minTemp,
    configTemperatureMax = maxTemp,
    editorState = WeeklyScheduleEditorState(
      activeProgram = selected,
      programs = programs,
      scheduleTableState = ScheduleTableState(
      schedule = table,
      currentDayOfWeek = DayOfWeek.from(calendar.get(Calendar.DAY_OF_WEEK) - Calendar.SUNDAY),
      currentHour = calendar.get(Calendar.HOUR_OF_DAY)
    ),
    ),
    quarterSelection = quarters,
    programSettings = settings
  )

  val scope = object : ScheduleDetailViewScope {
    override fun onScheduleProgramClick(program: SuplaScheduleProgram) = setSelection(program)

    override fun onScheduleProgramLongClick(program: SuplaScheduleProgram) {
      if (program.value == 0) return
      val temp = edited.programTarget(program.value).centi?.div(100f) ?: 21f
      settings = ProgramSettingsData(
        program = program, modes = listOf(SuplaHvacMode.HEAT), selectedMode = SuplaHvacMode.HEAT,
        setpointTemperatureHeat = temp, setpointTemperatureCool = null,
        setpointTemperatureHeatString = formatTemperature(temp), setpointTemperatureCoolString = null,
        temperatureUnit = TemperatureUnit.CELSIUS,
        setpointTemperatureHeatMinusAllowed = temp > minTemp,
        setpointTemperatureHeatPlusAllowed = temp < maxTemp
      )
    }

    override fun onQuartersSelectionProgramChange(program: SuplaScheduleProgram) {
      setSelection(program)
      quarters = quarters?.copy(activeProgram = selected)
    }

    override fun onQuartersSelectionQuarterChange(quarterOfHour: QuarterOfHour) {
      val old = quarters ?: return
      val program = old.activeProgram?.takeIf(::selectable) ?: return
      val value = old.entryValue
      quarters = old.copy(entryValue = when (quarterOfHour) {
        QuarterOfHour.FIRST -> value.copy(firstQuarterProgram = program)
        QuarterOfHour.SECOND -> value.copy(secondQuarterProgram = program)
        QuarterOfHour.THIRD -> value.copy(thirdQuarterProgram = program)
        QuarterOfHour.FOURTH -> value.copy(fourthQuarterProgram = program)
      })
    }

    override fun onQuartersSelectionDismiss() { quarters = null }

    override fun onQuartersSelectionFinish() {
      val entry = quarters ?: return
      val key = entry.entryKey
      val value = entry.entryValue
      val start = key.hour.toInt() * 4
      for ((index, program) in listOf(value.firstQuarterProgram, value.secondQuarterProgram,
        value.thirdQuarterProgram, value.fourthQuarterProgram).withIndex()) {
        if (selectable(program)) edited = edited.withRange(key.dayOfWeek.day, start + index, start + index + 1, program.value)
      }
      quarters = null
      message = ""
    }

    override fun onScheduleTableLongPress(key: ScheduleDetailEntryBoxKey?) {
      if (key == null) return
      quarters = QuartersSelectionData(key, programAt(key.dayOfWeek, key.hour.toInt()), selected)
    }

    override fun onScheduleTableTouched(key: ScheduleDetailEntryBoxKey) {
      val program = selected?.takeIf(::selectable) ?: return
      if (programAt(key.dayOfWeek, key.hour.toInt()).singleProgram == program) return
      val start = key.hour.toInt() * 4
      edited = edited.withRange(key.dayOfWeek.day, start, start + 4, program.value)
      message = ""
    }

    // The local editor deliberately saves a complete draft, rather than a Cloud request per touch.
    override fun onScheduleTableReload() {}
    override fun onScheduleTableInvalidate() {}

    override fun onProgramSettingsModeChange(mode: SuplaHvacMode) { /* Local weekly heating presets use HEAT only. */ }

    override fun onProgramSettingsTemperatureClickChange(forMode: SuplaHvacMode, correction: TemperatureCorrection) {
      val old = settings ?: return
      val value = ((old.setpointTemperatureHeat ?: 21f) + if (correction == TemperatureCorrection.UP) 0.5f else -0.5f)
        .coerceIn(minTemp, maxTemp)
      updateTemperature(value, formatTemperature(value))
    }

    override fun onProgramSettingsTemperatureManualChange(forMode: SuplaHvacMode, value: String) {
      updateTemperature(value.replace(',', '.').toFloatOrNull(), value)
    }

    override fun onProgramSettingsDismiss() { settings = null }

    override fun onProgramSettingsSave() {
      val data = settings ?: return
      if (!data.temperatureHeatCorrect) return
      val centi = data.setpointTemperatureHeat?.let { (it * 100).roundToInt() } ?: return
      if (confirmedRange?.round(centi) != centi) return
      edited = edited.withProgram(data.program.value, centi)
      selected = data.program
      settings = null
      message = ""
    }
  }

  Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
    Box(Modifier.weight(1f).fillMaxSize()) { with(scope) { View(state) } }
    if (conflict && (changed || message.isBlank())) Text("Harmonogram zmienił się w Cloud. Wczytaj aktualny przed zapisem.",
      style = MaterialTheme.typography.bodySmall)
    if (message.isNotBlank()) Text(message, style = MaterialTheme.typography.bodySmall)
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
      OutlinedButton(modifier = Modifier.weight(1f), onClick = {
        val latest = controller.trvWeeklySchedule(eui)
        baseline = latest.copyOf()
        edited = ZigbeeTrvSchedule.parse(latest) ?: ZigbeeTrvSchedule.empty()
        selected = null
        quarters = null
        settings = null
        message = ""
      }) { Text("Wczytaj") }
      Button(modifier = Modifier.weight(1f), enabled = changed && !conflict, onClick = {
        if (controller.saveLocalTrvSchedule(eui, baseline, edited.bytes)) {
          baseline = edited.bytes.copyOf()
          message = "Zapisano na tablecie. Synchronizacja z SUPLA po połączeniu."
        } else message = "Nie zapisano. Wczytaj aktualny harmonogram."
      }) { Text("Zapisz") }
    }
  }
}
