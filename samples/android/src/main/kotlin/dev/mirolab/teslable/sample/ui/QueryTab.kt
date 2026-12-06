package dev.mirolab.teslable.sample.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.tesla.generated.carserver.vehicle.VehicleData
import dev.mirolab.teslable.model.StateCategory
import dev.mirolab.teslable.model.VehicleDomain
import dev.mirolab.teslable.model.VehicleResult
import dev.mirolab.teslable.sample.LinkState
import dev.mirolab.teslable.sample.MonitorEngine
import dev.mirolab.teslable.sample.tr
import kotlinx.coroutines.launch

/** 조회 주기 입력 칸의 최대 자릿수(초 단위). */
private const val MAX_SECONDS_DIGITS = 4

private val calls = listOf("vehicleStatus", "keySummary", "listKeys")

/** Query 탭(SFR-015 + SFR-023): 주기 조회 결과 + 12개 `StateCategory` 상태 진단 및 잠든 차 실험. */
@Composable
fun QueryTab(engine: MonitorEngine) {
    val link by engine.link.collectAsState()
    val results by engine.queries.collectAsState()
    val sessions by engine.sessionsText.collectAsState()
    val seconds by engine.pollSeconds.collectAsState()
    var secondsText by remember(seconds) { mutableStateOf(seconds.toString()) }
    val now by rememberNow()
    val scope = rememberCoroutineScope()

    var diagBusy by remember { mutableStateOf(false) }
    var ignoreSleep by remember { mutableStateOf(false) }
    var diagHeader by remember { mutableStateOf<String?>(null) }
    var diagFields by remember { mutableStateOf<List<Pair<String, String>>>(emptyList()) }

    fun runDiagnostic(category: StateCategory) {
        val vehicle = engine.currentVehicle() ?: return
        scope.launch {
            diagBusy = true
            val startedMs = System.currentTimeMillis()
            try {
                if (!ignoreSleep) {
                    val status = vehicle.vehicleStatus()
                    if (status !is VehicleResult.Success) {
                        diagHeader = "${category.name} · 未发送（无法读取休眠状态）"
                        diagFields = emptyList()
                        return@launch
                    }
                    engine.sleepStatus.value = status.value.sleepStatus.name
                    if (status.value.sleepStatus.name != "AWAKE") {
                        diagHeader = "${category.name} · 未发送（车辆状态 ${status.value.sleepStatus.name}）"
                        diagFields = emptyList()
                        return@launch
                    }
                }
                val sess = vehicle.startSession(setOf(VehicleDomain.INFOTAINMENT))
                if (sess is VehicleResult.Failure) {
                    diagHeader = "${category.name} · 会话失败：${sess.error.message}"
                    diagFields = emptyList()
                    return@launch
                }
                val res = vehicle.getState(category)
                val elapsed = System.currentTimeMillis() - startedMs
                when (res) {
                    is VehicleResult.Success -> {
                        diagHeader = "${category.name} · 成功 (${elapsed}ms)"
                        diagFields = summarizeVehicleData(category, res.value)
                    }

                    is VehicleResult.Uncertain -> {
                        diagHeader = "${category.name} · 不确定 (${elapsed}ms): ${res.error.message}"
                        diagFields = emptyList()
                    }

                    is VehicleResult.Failure -> {
                        diagHeader = "${category.name} · 失败 (${elapsed}ms): ${res.error.message}"
                        diagFields = emptyList()
                    }
                }
            } finally {
                diagBusy = false
            }
        }
    }

    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            tr("연결돼 있는 동안 {0}초마다 vehicleStatus(), keySummary(), listKeys() 를 조회합니다. 깨우지 않습니다.", seconds),
            style = MaterialTheme.typography.bodySmall,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(
                value = secondsText,
                onValueChange = { secondsText = it.filter(Char::isDigit).take(MAX_SECONDS_DIGITS) },
                label = { Text(tr("조회 주기(초)")) },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                singleLine = true,
                modifier = Modifier.weight(1f),
            )
            OutlinedButton(onClick = { secondsText.toIntOrNull()?.let(engine::setPollSeconds) }) { Text(tr("적용")) }
        }
        Button(enabled = link is LinkState.Connected, onClick = engine::queryNow) { Text(tr("지금 조회")) }
        Text(tr(sessions), style = MaterialTheme.typography.bodySmall)

        calls.forEach { call ->
            val r = results[call]
            SectionTitle(call)
            if (r == null) {
                Text(tr("아직 조회하지 않았습니다"), style = MaterialTheme.typography.bodySmall)
            } else {
                Text("${r.outcome}  ·  ${formatClock(r.at)} (${formatAgo(r.at, now)})")
                MonoSmall(r.summary)
            }
        }

        HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))
        SectionTitle("상태 진단 (getState)")
        Row(verticalAlignment = Alignment.CenterVertically) {
            Checkbox(checked = ignoreSleep, onCheckedChange = { ignoreSleep = it })
            Text(tr("잠든 차 실험 (수면 확인 건너뛰기)"), style = MaterialTheme.typography.bodySmall)
        }
        StateCategory.entries.chunked(2).forEach { pair ->
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                pair.forEach { cat ->
                    OutlinedButton(
                        enabled = link is LinkState.Connected && !diagBusy,
                        onClick = { runDiagnostic(cat) },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(cat.name, maxLines = 1)
                    }
                }
                if (pair.size == 1) Spacer(modifier = Modifier.weight(1f))
            }
        }
        diagHeader?.let { header ->
            Text(header, style = MaterialTheme.typography.titleSmall)
            diagFields.forEach { (k, v) ->
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(k, style = MaterialTheme.typography.bodySmall)
                    MonoSmall(v)
                }
            }
        }
    }
}

private fun summarizeVehicleData(
    category: StateCategory,
    data: VehicleData,
): List<Pair<String, String>> =
    when (category) {
        StateCategory.DRIVE -> {
            val d = data.drive_state
            listOf(
                "speed" to (d?.speed?.toString() ?: "—"),
                "speed_float" to (d?.speed_float?.toString() ?: "—"),
                "power" to (d?.power?.toString() ?: "—"),
                "shift_state" to (d?.shift_state?.toString() ?: "—"),
                "odometer_0.01mi" to (d?.odometer_in_hundredths_of_a_mile?.toString() ?: "—"),
            )
        }

        StateCategory.MEDIA -> {
            val m = data.media_state
            listOf(
                "playback" to (m?.media_playback_status?.name ?: "—"),
                "volume" to (m?.audio_volume?.toString() ?: "—"),
                "title" to (m?.now_playing_title ?: "—"),
                "artist" to (m?.now_playing_artist ?: "—"),
                "source" to (m?.now_playing_source?.name ?: "—"),
            )
        }

        StateCategory.MEDIA_DETAIL -> {
            val m = data.media_detail_state
            listOf(
                "duration" to (m?.now_playing_duration?.toString() ?: "—"),
                "elapsed" to (m?.now_playing_elapsed?.toString() ?: "—"),
                "album" to (m?.now_playing_album ?: "—"),
                "station" to (m?.now_playing_station ?: "—"),
            )
        }

        StateCategory.CHARGE -> {
            val c = data.charge_state
            listOf(
                "battery_level" to (c?.battery_level?.let { "$it%" } ?: "—"),
                "battery_range" to (c?.battery_range?.toString() ?: "—"),
                "est_battery_range" to (c?.est_battery_range?.toString() ?: "—"),
                "charge_limit_soc" to (c?.charge_limit_soc?.let { "$it%" } ?: "—"),
            )
        }

        StateCategory.CLIMATE -> {
            val c = data.climate_state
            listOf(
                "inside_temp_celsius" to (c?.inside_temp_celsius?.toString() ?: "—"),
                "outside_temp_celsius" to (c?.outside_temp_celsius?.toString() ?: "—"),
                "driver_temp_setting" to (c?.driver_temp_setting?.toString() ?: "—"),
                "is_climate_on" to (c?.is_climate_on?.toString() ?: "—"),
            )
        }

        StateCategory.TIRE_PRESSURE -> {
            val t = data.tire_pressure_state
            listOf(
                "FL" to (t?.tpms_pressure_fl?.toString() ?: "—"),
                "FR" to (t?.tpms_pressure_fr?.toString() ?: "—"),
                "RL" to (t?.tpms_pressure_rl?.toString() ?: "—"),
                "RR" to (t?.tpms_pressure_rr?.toString() ?: "—"),
            )
        }

        StateCategory.LOCATION -> {
            val l = data.location_state
            listOf(
                "latitude" to (l?.latitude?.toString() ?: "—"),
                "longitude" to (l?.longitude?.toString() ?: "—"),
                "heading" to (l?.heading?.toString() ?: "—"),
            )
        }

        StateCategory.CLOSURES -> listOf("closures_state" to (data.closures_state?.toString() ?: "—"))
        StateCategory.SOFTWARE_UPDATE -> listOf("software_update" to (data.software_update_state?.toString() ?: "—"))
        StateCategory.CHARGE_SCHEDULE -> listOf("charge_schedule" to (data.charge_schedule_state?.toString() ?: "—"))
        StateCategory.PRECONDITIONING_SCHEDULE -> listOf("preconditioning" to (data.preconditioning_schedule_state?.toString() ?: "—"))
        StateCategory.PARENTAL_CONTROLS -> listOf("parental_controls" to (data.parental_controls_state?.toString() ?: "—"))
    }
