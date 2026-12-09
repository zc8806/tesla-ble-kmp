package dev.mirolab.teslable.sample

import com.tesla.generated.carserver.vehicle.DriveState
import com.tesla.generated.carserver.vehicle.ShiftState
import com.tesla.generated.carserver.vehicle.VehicleData
import dev.mirolab.teslable.Vehicle
import dev.mirolab.teslable.model.StateCategory
import dev.mirolab.teslable.model.VehicleDomain
import dev.mirolab.teslable.model.VehicleError
import dev.mirolab.teslable.model.VehicleResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.time.Duration.Companion.milliseconds

/** 仪表盘与加速测速页共用的实时遥测快照。 */
data class DashboardTelemetry(
    val speedKmh: Int = 0,
    val preciseKmh: Double? = null,
    val gear: String? = null,
    val powerKw: Double? = null,
    val pushIntervalMs: Int? = null,
    val lastDriveAtMs: Long = 0L,
    val insideTemp: String = "—",
    val outsideTemp: String = "—",
    val mediaPlaying: Boolean = false,
    val mediaTitle: String? = null,
    val mediaArtist: String? = null,
    val mediaAlbum: String? = null,
    val mediaStation: String? = null,
    val mediaDurationSec: Int? = null,
    val mediaElapsedSec: Int? = null,
    val mediaDetailAtMs: Long = 0L,
    val rangeKmText: String = "—km",
    val batteryPercentText: String = "—%",
    val tireFl: Double? = null,
    val tireFr: Double? = null,
    val tireRl: Double? = null,
    val tireRr: Double? = null,
)

internal data class AuxCandidate(
    val category: StateCategory,
    val isInitial: Boolean,
    val overdueSec: Double,
)

internal class AuxScheduler {
    private val lastAtMs = mutableMapOf<StateCategory, Long>()
    private val backoffUntilMs = mutableMapOf<StateCategory, Long>()
    var driveFramesSinceAux: Int = 0
    var lastMediaTitle: String? = null

    fun nextDue(nowMs: Long): AuxCandidate? {
        for ((cat, _) in AUX_ORDER) {
            if (lastAtMs[cat] == null && nowMs >= (backoffUntilMs[cat] ?: 0L)) {
                return AuxCandidate(cat, isInitial = true, overdueSec = Double.POSITIVE_INFINITY)
            }
        }
        var best: AuxCandidate? = null
        for ((cat, intervalMs) in AUX_ORDER) {
            if (nowMs < (backoffUntilMs[cat] ?: 0L)) continue
            val elapsedMs = nowMs - (lastAtMs[cat] ?: 0L)
            if (elapsedMs >= intervalMs) {
                val overdueSec = (elapsedMs - intervalMs) / MS_PER_SECOND
                if (best == null || overdueSec > best.overdueSec) {
                    best = AuxCandidate(cat, isInitial = false, overdueSec = overdueSec)
                }
            }
        }
        return best
    }

    fun markSucceeded(
        category: StateCategory,
        nowMs: Long,
        mediaTitle: String?,
    ) {
        lastAtMs[category] = nowMs
        backoffUntilMs.remove(category)
        if (category == StateCategory.MEDIA && mediaTitle != lastMediaTitle) {
            lastMediaTitle = mediaTitle
            lastAtMs[StateCategory.MEDIA_DETAIL] = 0L
        }
    }

    fun markFailed(
        category: StateCategory,
        nowMs: Long,
    ) {
        backoffUntilMs[category] = nowMs + AUX_BACKOFF_MS
    }

    private companion object {
        const val MS_PER_SECOND = 1_000.0
        const val AUX_BACKOFF_MS = 10_000L
        val AUX_ORDER: List<Pair<StateCategory, Long>> =
            listOf(
                StateCategory.CHARGE to 25_000L,
                StateCategory.CLIMATE to 25_000L,
                StateCategory.MEDIA to 8_000L,
                StateCategory.MEDIA_DETAIL to 20_000L,
                StateCategory.TIRE_PRESSURE to 45_000L,
            )
    }
}

/**
 * 负责驱动 Android 端单通道 1-in-flight 零排队 BLE 车速直读与交错辅助状态调度：
 * 1. P 挡驻车：仅首轮拉取 1 次 DRIVE 后车速 0 轮询，按需串行刷新仪表盘辅助卡片；
 * 2. D/R 挡行驶或打开测速页：1-in-flight 串行 `getState(DRIVE)`（450ms 短超时）+ 30Hz 浮点外推，
 *    并在满足四重“车速绝对优先”门控时低频交错单包辅助数据。
 */
@Suppress("TooManyFunctions")
class DashboardController(
    private val engine: MonitorEngine,
    private val scope: CoroutineScope,
    private val isKeyBusy: () -> Boolean,
) {
    private val mutableTelemetry = MutableStateFlow(DashboardTelemetry())
    val telemetry: StateFlow<DashboardTelemetry> = mutableTelemetry.asStateFlow()

    @Volatile var appForeground: Boolean = true

    @Volatile var dashboardVisible: Boolean = false

    @Volatile var accelTestVisible: Boolean = false

    private var lastRawSpeedKmh: Double? = null
    private var lastRawSpeedAtMs: Long = 0L
    private var smoothedAccelKmhPerSec: Double = 0.0
    private var lastDriveRttMs: Int = DEFAULT_RTT_MS
    private var speedTickerJob: Job? = null

    fun start() {
        scope.launch { runDriveLoop() }
    }

    private suspend fun runDriveLoop() {
        while (scope.isActive) {
            val vehicle = readyVehicle()
            if (vehicle == null) {
                ensureSpeedTicker(false)
                if (engine.link.value !is LinkState.Connected<*>) {
                    resetSpeedEstimator()
                    mutableTelemetry.value = DashboardTelemetry()
                }
                delay(IDLE_WAIT_MS)
            } else {
                val sess = runCatching { vehicle.startSession(setOf(VehicleDomain.INFOTAINMENT)) }.getOrNull()
                if (sess is VehicleResult.Success) {
                    runSessionLoop(vehicle)
                    ensureSpeedTicker(false)
                } else {
                    ensureSpeedTicker(false)
                    delay(SESSION_RETRY_MS)
                }
            }
        }
    }

    private suspend fun runSessionLoop(vehicle: Vehicle) {
        val aux = AuxScheduler()
        var parkedSeeded = false
        var sessionBroken = false

        while (scope.isActive && !sessionBroken && readyVehicle() === vehicle) {
            val vcsecGear =
                engine.live.value.items[LiveItemKey.GEAR]
                    ?.value
            val activeDriving = (vcsecGear != null && vcsecGear != "PARK") || accelTestVisible
            if (!activeDriving) {
                ensureSpeedTicker(false)
                val (seeded, broken) = stepParked(vehicle, vcsecGear, parkedSeeded, aux)
                parkedSeeded = seeded
                sessionBroken = broken
            } else {
                parkedSeeded = false
                ensureSpeedTicker(true)
                sessionBroken = stepDriving(vehicle, vcsecGear, aux)
            }
        }
    }

    private suspend fun stepParked(
        vehicle: Vehicle,
        vcsecGear: String?,
        parkedSeeded: Boolean,
        aux: AuxScheduler,
    ): Pair<Boolean, Boolean> {
        if (!parkedSeeded) {
            val broken = fetchParkedDriveSeed(vehicle, vcsecGear)
            return true to broken
        }
        if (dashboardVisible && !accelTestVisible) {
            val due = aux.nextDue(System.currentTimeMillis())
            if (due != null) {
                val broken = runOneAux(vehicle, due.category, AUX_PARKED_TIMEOUT_MS, aux)
                return true to broken
            }
        }
        delay(POLL_SLEEP_MS)
        return true to false
    }

    private suspend fun stepDriving(
        vehicle: Vehicle,
        vcsecGear: String?,
        aux: AuxScheduler,
    ): Boolean {
        val outcome = fetchDrivingFrame(vehicle, vcsecGear) ?: return false
        if (outcome.sessionBroken) return true
        if (outcome.failedDelay) {
            delay(POLL_SLEEP_MS)
            return false
        }
        aux.driveFramesSinceAux += 1
        maybeRunDrivingAux(vehicle, outcome.rttMs, aux)
        return false
    }

    private suspend fun fetchParkedDriveSeed(
        vehicle: Vehicle,
        vcsecGear: String?,
    ): Boolean {
        val reqStart = System.currentTimeMillis()
        val res = runCatching { vehicle.getState(StateCategory.DRIVE, timeout = DRIVE_PARKED_TIMEOUT_MS.milliseconds) }.getOrNull()
        return when (res) {
            is VehicleResult.Success -> {
                val now = System.currentTimeMillis()
                val rtt = max(1, (now - reqStart).toInt())
                engine.notePushActivity(now)
                res.value.drive_state?.let { applyDrive(it, vcsecGear, rtt, now) }
                false
            }

            is VehicleResult.Failure -> {
                res.error == VehicleError.NoSession
            }

            else -> {
                false
            }
        }
    }

    private data class DriveFrameOutcome(
        val rttMs: Int = 0,
        val sessionBroken: Boolean = false,
        val failedDelay: Boolean = false,
    )

    private suspend fun fetchDrivingFrame(
        vehicle: Vehicle,
        vcsecGear: String?,
    ): DriveFrameOutcome? {
        val reqStart = System.currentTimeMillis()
        val res = runCatching { vehicle.getState(StateCategory.DRIVE, timeout = DRIVE_TIMEOUT_MS.milliseconds) }.getOrNull()
        return when (res) {
            is VehicleResult.Success -> {
                val now = System.currentTimeMillis()
                val rtt = max(1, (now - reqStart).toInt())
                engine.notePushActivity(now)
                val drive = res.value.drive_state ?: return DriveFrameOutcome(rttMs = rtt)
                applyDrive(drive, vcsecGear, rtt, now)
                DriveFrameOutcome(rttMs = rtt)
            }

            is VehicleResult.Failure -> {
                if (res.error == VehicleError.NoSession) {
                    DriveFrameOutcome(sessionBroken = true)
                } else {
                    DriveFrameOutcome(failedDelay = true)
                }
            }

            is VehicleResult.Uncertain, null -> {
                null
            }
        }
    }

    private suspend fun maybeRunDrivingAux(
        vehicle: Vehicle,
        rttMs: Int,
        aux: AuxScheduler,
    ) {
        if (!dashboardVisible || accelTestVisible) return
        val due = aux.nextDue(System.currentTimeMillis()) ?: return
        if (!shouldRunAuxWhileDriving(rttMs, smoothedAccelKmhPerSec, aux.driveFramesSinceAux, due.isInitial, due.overdueSec)) {
            return
        }
        aux.driveFramesSinceAux = 0
        runOneAux(vehicle, due.category, DRIVE_TIMEOUT_MS, aux)
    }

    private suspend fun runOneAux(
        vehicle: Vehicle,
        category: StateCategory,
        timeoutMs: Long,
        aux: AuxScheduler,
    ): Boolean {
        val res = runCatching { vehicle.getState(category, timeout = timeoutMs.milliseconds) }.getOrNull()
        val now = System.currentTimeMillis()
        return when (res) {
            is VehicleResult.Success -> {
                engine.notePushActivity(now)
                applyAuxiliary(category, res.value, now)
                aux.markSucceeded(
                    category,
                    now,
                    res.value.media_state
                        ?.now_playing_title
                        ?.trim(),
                )
                false
            }

            is VehicleResult.Failure -> {
                aux.markFailed(category, now)
                res.error == VehicleError.NoSession
            }

            is VehicleResult.Uncertain, null -> {
                aux.markFailed(category, now)
                false
            }
        }
    }

    private fun readyVehicle(): Vehicle? {
        val vehicle = (engine.link.value as? LinkState.Connected<Vehicle>)?.vehicle ?: return null
        val awakeAndKeyed = vehicle.hasKey && engine.sleepStatus.value == "AWAKE"
        return if (appForeground && awakeAndKeyed && !isKeyBusy()) vehicle else null
    }

    private fun ensureSpeedTicker(running: Boolean) {
        if (running) {
            if (speedTickerJob?.isActive == true) return
            speedTickerJob =
                scope.launch {
                    while (isActive) {
                        delay(TICKER_INTERVAL_MS)
                        refreshProjectedSpeed(System.currentTimeMillis())
                    }
                }
        } else {
            speedTickerJob?.cancel()
            speedTickerJob = null
        }
    }

    private fun resetSpeedEstimator() {
        lastRawSpeedKmh = null
        lastRawSpeedAtMs = 0L
        smoothedAccelKmhPerSec = 0.0
        lastDriveRttMs = DEFAULT_RTT_MS
    }

    private fun updateSpeedSample(
        kmh: Double,
        vcsecGear: String?,
        rttMs: Int,
        nowMs: Long,
    ) {
        lastDriveRttMs = rttMs
        if (kmh < STOPPED_SPEED_KMH || vcsecGear == "PARK") {
            lastRawSpeedKmh = 0.0
            lastRawSpeedAtMs = nowMs
            smoothedAccelKmhPerSec = 0.0
            mutableTelemetry.update { it.copy(speedKmh = 0) }
            return
        }
        val prevKmh = lastRawSpeedKmh
        val prevAt = lastRawSpeedAtMs
        if (prevKmh != null && prevAt > 0L) {
            val dtSec = (nowMs - prevAt) / MS_PER_SECOND
            if (dtSec in MIN_ACCEL_DT_SEC..MAX_ACCEL_DT_SEC) {
                val instAccel = ((kmh - prevKmh) / dtSec).coerceIn(-MAX_ACCEL_KMH_PER_SEC, MAX_ACCEL_KMH_PER_SEC)
                smoothedAccelKmhPerSec = blendAcceleration(smoothedAccelKmhPerSec, instAccel)
            } else if (dtSec > MAX_ACCEL_DT_SEC) {
                smoothedAccelKmhPerSec = 0.0
            }
        }
        lastRawSpeedKmh = kmh
        lastRawSpeedAtMs = nowMs
        refreshProjectedSpeed(nowMs)
    }

    private fun blendAcceleration(
        previous: Double,
        instant: Double,
    ): Double {
        val reversed = (instant > 0.0 && previous < 0.0) || (instant < 0.0 && previous > 0.0)
        return if (reversed) instant else previous * EMA_PREV_WEIGHT + instant * EMA_NEW_WEIGHT
    }

    private fun refreshProjectedSpeed(nowMs: Long) {
        val baseKmh = lastRawSpeedKmh ?: return
        if (lastRawSpeedAtMs <= 0L) return
        val vcsecGear =
            engine.live.value.items[LiveItemKey.GEAR]
                ?.value
        if (baseKmh < STOPPED_SPEED_KMH || vcsecGear == "PARK") {
            mutableTelemetry.update { if (it.speedKmh != 0) it.copy(speedKmh = 0) else it }
            return
        }
        val elapsedSec = max(0.0, (nowMs - lastRawSpeedAtMs) / MS_PER_SECOND)
        val projected = projectSpeedKmh(baseKmh, smoothedAccelKmhPerSec, lastDriveRttMs, elapsedSec).roundToInt()
        mutableTelemetry.update { if (it.speedKmh != projected) it.copy(speedKmh = projected) else it }
    }

    private fun applyDrive(
        drive: DriveState,
        vcsecGear: String?,
        rttMs: Int,
        nowMs: Long,
    ) {
        val prev = mutableTelemetry.value
        val gear = drive.shift_state?.let(::shiftName) ?: prev.gear
        val isParked = gear == "P" || vcsecGear == "PARK"
        val incomingMph = drive.speed_float?.toDouble() ?: drive.speed?.toDouble()
        val resolvedKmh: Double? =
            when {
                incomingMph != null -> max(0.0, incomingMph * MPH_TO_KMH)
                isParked -> 0.0
                (prev.preciseKmh ?: 0.0) <= STATIONARY_NORMALIZE_KMH || nowMs - prev.lastDriveAtMs >= FRESH_DRIVE_WINDOW_MS -> 0.0
                else -> prev.preciseKmh
            }
        val power = drive.power?.toDouble() ?: prev.powerKw
        mutableTelemetry.update {
            it.copy(
                preciseKmh = resolvedKmh,
                gear = gear,
                powerKw = power,
                pushIntervalMs = rttMs,
                lastDriveAtMs = nowMs,
            )
        }
        if (resolvedKmh != null) {
            updateSpeedSample(resolvedKmh, vcsecGear, rttMs, nowMs)
        }
    }

    private fun applyAuxiliary(
        category: StateCategory,
        data: VehicleData,
        nowMs: Long,
    ) {
        when (category) {
            StateCategory.MEDIA -> applyMedia(data)
            StateCategory.MEDIA_DETAIL -> applyMediaDetail(data, nowMs)
            StateCategory.CLIMATE -> applyClimate(data)
            StateCategory.CHARGE -> applyCharge(data)
            StateCategory.TIRE_PRESSURE -> applyTirePressure(data)
            else -> Unit
        }
    }

    private fun applyMedia(data: VehicleData) {
        val m = data.media_state ?: return
        val playing =
            m.media_playback_status
                ?.name
                ?.uppercase()
                ?.contains("PLAYING") == true
        mutableTelemetry.update {
            it.copy(
                mediaPlaying = playing,
                mediaTitle = m.now_playing_title?.trim()?.takeIf(String::isNotEmpty),
                mediaArtist = m.now_playing_artist?.trim()?.takeIf(String::isNotEmpty),
            )
        }
    }

    private fun applyMediaDetail(
        data: VehicleData,
        nowMs: Long,
    ) {
        val m = data.media_detail_state ?: return
        val rawDur = m.now_playing_duration
        val rawElap = m.now_playing_elapsed
        val inMs = (rawDur ?: 0) > MEDIA_MS_THRESHOLD || (rawElap ?: 0) > MEDIA_MS_THRESHOLD
        val dur = rawDur?.takeIf { it > 0 }?.let { if (inMs) it / MILLIS_PER_SECOND else it }
        val elap = rawElap?.let { (if (inMs) it / MILLIS_PER_SECOND else it).coerceAtLeast(0) } ?: if (dur != null) 0 else null
        mutableTelemetry.update {
            it.copy(
                mediaDurationSec = dur,
                mediaElapsedSec = elap,
                mediaAlbum = m.now_playing_album?.trim()?.takeIf(String::isNotEmpty),
                mediaStation = m.now_playing_station?.trim()?.takeIf(String::isNotEmpty),
                mediaDetailAtMs = nowMs,
            )
        }
    }

    private fun applyClimate(data: VehicleData) {
        val c = data.climate_state ?: return
        mutableTelemetry.update {
            it.copy(
                insideTemp = c.inside_temp_celsius?.let { t -> "${t.roundToInt()}°C" } ?: it.insideTemp,
                outsideTemp = c.outside_temp_celsius?.let { t -> "${t.roundToInt()}°C" } ?: it.outsideTemp,
            )
        }
    }

    private fun applyCharge(data: VehicleData) {
        val c = data.charge_state ?: return
        val miles = c.battery_range ?: c.est_battery_range ?: c.ideal_battery_range
        val range = miles?.let { "${(it * MPH_TO_KMH).roundToInt()}km" }
        val pct = c.battery_level?.let { "$it%" }
        mutableTelemetry.update {
            it.copy(
                rangeKmText = range ?: it.rangeKmText,
                batteryPercentText = pct ?: it.batteryPercentText,
            )
        }
    }

    private fun applyTirePressure(data: VehicleData) {
        val t = data.tire_pressure_state ?: return
        mutableTelemetry.update {
            it.copy(
                tireFl = t.tpms_pressure_fl?.toDouble() ?: it.tireFl,
                tireFr = t.tpms_pressure_fr?.toDouble() ?: it.tireFr,
                tireRl = t.tpms_pressure_rl?.toDouble() ?: it.tireRl,
                tireRr = t.tpms_pressure_rr?.toDouble() ?: it.tireRr,
            )
        }
    }

    private fun shiftName(s: ShiftState): String? =
        when {
            s.P != null -> "P"
            s.R != null -> "R"
            s.N != null -> "N"
            s.D != null -> "D"
            else -> null
        }

    internal companion object {
        const val MPH_TO_KMH = 1.609344
        const val STATIONARY_NORMALIZE_KMH = 4.0
        const val DEFAULT_RTT_MS = 130
        const val TICKER_INTERVAL_MS = 33L
        const val IDLE_WAIT_MS = 250L
        const val SESSION_RETRY_MS = 1_000L
        const val POLL_SLEEP_MS = 50L
        const val FRESH_DRIVE_WINDOW_MS = 5_000L
        const val DRIVE_TIMEOUT_MS = 450L
        const val DRIVE_PARKED_TIMEOUT_MS = 1_500L
        const val AUX_PARKED_TIMEOUT_MS = 1_500L
        const val MAX_DRIVING_AUX_RTT_MS = 320
        const val ACCEL_YIELD_THRESHOLD = 2.0
        const val STOPPED_SPEED_KMH = 0.5
        const val MIN_ACCEL_DT_SEC = 0.04
        const val MAX_ACCEL_DT_SEC = 0.6
        const val MAX_ACCEL_KMH_PER_SEC = 35.0
        const val EMA_PREV_WEIGHT = 0.45
        const val EMA_NEW_WEIGHT = 0.55
        const val MS_PER_SECOND = 1_000.0
        const val MILLIS_PER_SECOND = 1_000
        const val MEDIA_MS_THRESHOLD = 10_000
        const val MAX_HOLD_EXTRAPOLATION_SEC = 0.5
        const val MAX_HALF_RTT_SEC = 0.11
        const val RTT_HALF_SEC_DIVISOR = 2_000.0
        const val MAX_LEAD_SEC = 0.16
        const val ACCEL_INITIAL_GAP = 12
        const val ACCEL_CRUISE_OVERDUE_SEC = 60.0
        const val ACCEL_CRUISE_GAP = 15
        const val STEADY_INITIAL_GAP = 5
        const val STEADY_CRUISE_GAP = 10

        /** 30Hz 浮点速度微外推：抵消半程 BLE RTT 与帧间耗时（总提前量封顶 160ms，超 0.5s 停止外推）。 */
        internal fun projectSpeedKmh(
            baseKmh: Double,
            accelKmhPerSec: Double,
            lastRttMs: Int,
            elapsedSec: Double,
        ): Double {
            if (baseKmh < STOPPED_SPEED_KMH) return 0.0
            if (elapsedSec > MAX_HOLD_EXTRAPOLATION_SEC) return baseKmh
            val halfRttSec = min(MAX_HALF_RTT_SEC, lastRttMs / RTT_HALF_SEC_DIVISOR)
            val leadSec = min(MAX_LEAD_SEC, halfRttSec + max(0.0, elapsedSec))
            return max(0.0, baseKmh + accelKmhPerSec * leadSec)
        }

        /** 行驶中四重「车速绝对优先」门控：链路不稳不插、急加减速让路、稳态按 5/10 帧间隔插 1 包。 */
        internal fun shouldRunAuxWhileDriving(
            rttMs: Int,
            accelKmhPerSec: Double,
            driveFramesSinceAux: Int,
            isInitial: Boolean,
            overdueSec: Double,
        ): Boolean {
            if (rttMs > MAX_DRIVING_AUX_RTT_MS) return false
            val speedChanging = abs(accelKmhPerSec) >= ACCEL_YIELD_THRESHOLD
            return if (speedChanging) {
                (isInitial && driveFramesSinceAux >= ACCEL_INITIAL_GAP) ||
                    (!isInitial && overdueSec >= ACCEL_CRUISE_OVERDUE_SEC && driveFramesSinceAux >= ACCEL_CRUISE_GAP)
            } else {
                val minGap = if (isInitial) STEADY_INITIAL_GAP else STEADY_CRUISE_GAP
                driveFramesSinceAux >= minGap
            }
        }
    }
}
