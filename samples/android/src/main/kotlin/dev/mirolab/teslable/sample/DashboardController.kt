package dev.mirolab.teslable.sample

import com.tesla.generated.carserver.vehicle.DriveState
import com.tesla.generated.carserver.vehicle.ShiftState
import com.tesla.generated.carserver.vehicle.VehicleData
import dev.mirolab.teslable.Vehicle
import dev.mirolab.teslable.model.StateCategory
import dev.mirolab.teslable.model.VehicleDomain
import dev.mirolab.teslable.model.VehicleResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.roundToInt
import kotlin.time.Duration.Companion.milliseconds

/** 仪表盘与加速测速页共用的实时遥测快照。车速由 VehicleDataSubscription 推送直出，无轮询、无动画。 */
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

/**
 * 负责驱动 Android 端：
 * 1. `VehicleDataSubscription` 高频车速自动订阅（120s 有效期 / 每 90s 自动续订 / 20s 静默重建 / 避让换钥匙）。
 * 2. 横屏仪表盘低频辅助数据查询（仅在仪表盘可见时运行，测速页 100% 零干扰）。
 */
class DashboardController(
    private val engine: MonitorEngine,
    private val scope: CoroutineScope,
    private val isKeyBusy: () -> Boolean,
) {
    private val mutableTelemetry = MutableStateFlow(DashboardTelemetry())
    val telemetry: StateFlow<DashboardTelemetry> = mutableTelemetry.asStateFlow()

    @Volatile var appForeground: Boolean = true

    @Volatile var dashboardVisible: Boolean = false

    @Volatile private var infotainmentReady: Boolean = false

    fun start() {
        scope.launch { runDriveSubscriptionLoop() }
        scope.launch { runAuxiliaryLoop() }
    }

    private suspend fun runDriveSubscriptionLoop() {
        while (scope.isActive) {
            val vehicle = (engine.link.value as? LinkState.Connected<Vehicle>)?.vehicle
            val awake = engine.sleepStatus.value == "AWAKE"
            if (!appForeground || vehicle == null || !vehicle.hasKey || !awake || isKeyBusy()) {
                if (vehicle == null) {
                    infotainmentReady = false
                    mutableTelemetry.value = DashboardTelemetry()
                }
                delay(500)
                continue
            }

            try {
                val sess = vehicle.startSession(setOf(VehicleDomain.INFOTAINMENT))
                if (sess is VehicleResult.Failure) {
                    delay(2_000)
                    continue
                }
                infotainmentReady = true

                var lastPushAtMs = System.currentTimeMillis()
                var lastFrameAtMs = 0L
                val listener =
                    scope.launch {
                        vehicle.drivePushEvents.collect { data ->
                            val now = System.currentTimeMillis()
                            lastPushAtMs = now
                            val drive = data.drive_state ?: return@collect
                            val gapMs = if (lastFrameAtMs > 0L) (now - lastFrameAtMs).toInt().coerceAtLeast(0) else 0
                            lastFrameAtMs = now
                            applyDrive(drive, gapMs, now)
                        }
                    }

                try {
                    val sub = vehicle.subscribeDriveState(durationSeconds = 120, maxUpdateRateMs = 50)
                    if (sub is VehicleResult.Failure) {
                        delay(2_000)
                        continue
                    }

                    var subscribedAtMs = System.currentTimeMillis()
                    lastPushAtMs = subscribedAtMs
                    while (scope.isActive &&
                        appForeground &&
                        !isKeyBusy() &&
                        (engine.link.value as? LinkState.Connected<Vehicle>)?.vehicle === vehicle &&
                        engine.sleepStatus.value == "AWAKE"
                    ) {
                        delay(1_000)
                        val now = System.currentTimeMillis()
                        if (now - lastPushAtMs > 20_000L) break
                        if (now - subscribedAtMs >= 90_000L) {
                            val renew = vehicle.subscribeDriveState(durationSeconds = 120, maxUpdateRateMs = 50)
                            if (renew !is VehicleResult.Success) break
                            subscribedAtMs = System.currentTimeMillis()
                        }
                    }
                } finally {
                    listener.cancel()
                }
            } catch (_: Throwable) {
                delay(2_000)
            }
        }
    }

    private suspend fun runAuxiliaryLoop() {
        var lastMediaAt = 0L
        var lastMediaDetailAt = 0L
        var lastClimateAt = 0L
        var lastTireAt = 0L
        var lastChargeAt = 0L
        while (scope.isActive) {
            delay(1_500)
            val vehicle = (engine.link.value as? LinkState.Connected<Vehicle>)?.vehicle
            if (!appForeground || !dashboardVisible || !infotainmentReady || vehicle == null || isKeyBusy()) continue
            val now = System.currentTimeMillis()
            val category =
                when {
                    now - lastMediaAt >= 10_000L -> {
                        lastMediaAt = now
                        StateCategory.MEDIA
                    }

                    now - lastMediaDetailAt >= 10_000L -> {
                        lastMediaDetailAt = now
                        StateCategory.MEDIA_DETAIL
                    }

                    now - lastClimateAt >= 20_000L -> {
                        lastClimateAt = now
                        StateCategory.CLIMATE
                    }

                    now - lastChargeAt >= 45_000L -> {
                        lastChargeAt = now
                        StateCategory.CHARGE
                    }

                    now - lastTireAt >= 30_000L -> {
                        lastTireAt = now
                        StateCategory.TIRE_PRESSURE
                    }

                    else -> null
                } ?: continue

            when (val res = vehicle.getState(category, timeout = 1_500.milliseconds)) {
                is VehicleResult.Success -> applyAuxiliary(category, res.value, System.currentTimeMillis())
                is VehicleResult.Failure -> {
                    if (res.error == dev.mirolab.teslable.model.VehicleError.NoSession) {
                        infotainmentReady = false
                    }
                }

                is VehicleResult.Uncertain -> Unit
            }
        }
    }

    private fun applyDrive(
        drive: DriveState,
        gapMs: Int,
        nowMs: Long,
    ) {
        val mph = drive.speed_float?.toDouble() ?: drive.speed?.toDouble()
        val kmhPrecise = mph?.let { it * MPH_TO_KMH }
        val kmhInt = kmhPrecise?.roundToInt() ?: mutableTelemetry.value.speedKmh
        val gear = drive.shift_state?.let(::shiftName) ?: mutableTelemetry.value.gear
        val power = drive.power?.toDouble() ?: mutableTelemetry.value.powerKw
        mutableTelemetry.update {
            it.copy(
                speedKmh = kmhInt,
                preciseKmh = kmhPrecise ?: it.preciseKmh,
                gear = gear,
                powerKw = power,
                pushIntervalMs = gapMs,
                lastDriveAtMs = nowMs,
            )
        }
    }

    private fun applyAuxiliary(
        category: StateCategory,
        data: VehicleData,
        nowMs: Long,
    ) {
        when (category) {
            StateCategory.MEDIA -> {
                val m = data.media_state ?: return
                val playing = m.media_playback_status?.name?.uppercase()?.contains("PLAYING") == true
                mutableTelemetry.update {
                    it.copy(
                        mediaPlaying = playing,
                        mediaTitle = m.now_playing_title?.trim()?.takeIf(String::isNotEmpty),
                        mediaArtist = m.now_playing_artist?.trim()?.takeIf(String::isNotEmpty),
                    )
                }
            }

            StateCategory.MEDIA_DETAIL -> {
                val m = data.media_detail_state ?: return
                val rawDur = m.now_playing_duration
                val rawElap = m.now_playing_elapsed
                val inMs = (rawDur ?: 0) > 10_000 || (rawElap ?: 0) > 10_000
                val dur = rawDur?.takeIf { it > 0 }?.let { if (inMs) it / 1000 else it }
                val elap =
                    rawElap?.let { (if (inMs) it / 1000 else it).coerceAtLeast(0) }
                        ?: if (dur != null) 0 else null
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

            StateCategory.CLIMATE -> {
                val c = data.climate_state ?: return
                mutableTelemetry.update {
                    it.copy(
                        insideTemp = c.inside_temp_celsius?.let { t -> "${t.roundToInt()}°C" } ?: it.insideTemp,
                        outsideTemp = c.outside_temp_celsius?.let { t -> "${t.roundToInt()}°C" } ?: it.outsideTemp,
                    )
                }
            }

            StateCategory.CHARGE -> {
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

            StateCategory.TIRE_PRESSURE -> {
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

            else -> Unit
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

    private companion object {
        const val MPH_TO_KMH = 1.609344
    }
}
