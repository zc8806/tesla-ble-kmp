package dev.mirolab.teslable.sample

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

enum class AccelPhase { WAITING_FOR_STOP, READY, RUNNING, COMPLETED }

data class AccelSample(
    val elapsedSec: Double,
    val speedKmh: Double,
    val gForce: Double,
)

data class AccelRecord(
    val id: String = UUID.randomUUID().toString(),
    val dateMs: Long = System.currentTimeMillis(),
    val time0To100: Double?,
    val time0To150: Double?,
    val time0To200: Double?,
    val maxSpeedKmh: Double,
    val peakG: Double,
)

/**
 * 车涯（Dragy）风格 0–100 / 0–150 / 0–200 km/h 加速计时状态机（与 iOS AccelerationEngine 行为一致）：
 * - 刹停（< 0.5 km/h）自动进入 READY；
 * - 速度越过 1.0 km/h 自动线性插值起步时刻进入 RUNNING；
 * - 穿越 100 / 150 / 200 km/h 线性插值锁时；
 * - 跑完或刹停后自动保存成绩单并免手动重置进入下一趟。
 */
class AccelerationEngine {
    var phase: AccelPhase = AccelPhase.WAITING_FOR_STOP
        private set
    var currentSpeedKmh: Double = 0.0
        private set
    var currentG: Double = 0.0
        private set
    var elapsedSec: Double = 0.0
        private set
    var maxSpeedKmh: Double = 0.0
        private set
    var peakG: Double = 0.0
        private set
    var time0To100: Double? = null
        private set
    var time0To150: Double? = null
        private set
    var time0To200: Double? = null
        private set
    var samples: List<AccelSample> = emptyList()
        private set

    private var startTimeSec: Double? = null
    private var prevSpeedKmh: Double? = null
    private var prevTimeSec: Double? = null

    fun reset(currentSpeedKmh: Double = 0.0) {
        this.currentSpeedKmh = currentSpeedKmh
        currentG = 0.0
        elapsedSec = 0.0
        maxSpeedKmh = 0.0
        peakG = 0.0
        time0To100 = null
        time0To150 = null
        time0To200 = null
        samples = emptyList()
        startTimeSec = null
        prevSpeedKmh = null
        prevTimeSec = null
        phase = if (currentSpeedKmh <= STOP_THRESHOLD_KMH) AccelPhase.READY else AccelPhase.WAITING_FOR_STOP
    }

    /** 喂入一帧精确车速（km/h）与时间戳（秒），若本帧触发自动结单则返回 [AccelRecord]。 */
    fun ingest(
        speedKmh: Double,
        atSec: Double,
    ): AccelRecord? {
        val clamped = speedKmh.coerceAtLeast(0.0)
        val dt = prevTimeSec?.let { atSec - it }
        val instantG =
            if (dt != null && dt > 0.01 && prevSpeedKmh != null) {
                (((clamped - prevSpeedKmh!!) / 3.6) / dt / 9.80665).coerceIn(-2.0, 2.5)
            } else {
                0.0
            }
        currentSpeedKmh = clamped
        currentG = instantG

        var finished: AccelRecord? = null

        when (phase) {
            AccelPhase.WAITING_FOR_STOP -> {
                if (clamped <= STOP_THRESHOLD_KMH) {
                    phase = AccelPhase.READY
                }
            }

            AccelPhase.READY -> {
                if (clamped >= LAUNCH_THRESHOLD_KMH) {
                    val launchAt =
                        if (prevSpeedKmh != null && prevTimeSec != null && prevSpeedKmh!! < LAUNCH_THRESHOLD_KMH) {
                            interpolate(prevTimeSec!!, prevSpeedKmh!!, atSec, clamped, LAUNCH_THRESHOLD_KMH)
                        } else {
                            atSec
                        }
                    startTimeSec = launchAt
                    phase = AccelPhase.RUNNING
                    elapsedSec = (atSec - launchAt).coerceAtLeast(0.0)
                    maxSpeedKmh = clamped
                    peakG = instantG.coerceAtLeast(0.0)
                    time0To100 = null
                    time0To150 = null
                    time0To200 = null
                    samples = listOf(AccelSample(0.0, 0.0, 0.0), AccelSample(elapsedSec, clamped, instantG))
                }
            }

            AccelPhase.RUNNING -> {
                val start = startTimeSec ?: atSec
                val t = (atSec - start).coerceAtLeast(0.0)
                elapsedSec = t
                if (clamped > maxSpeedKmh) maxSpeedKmh = clamped
                if (instantG > peakG) peakG = instantG

                if (prevSpeedKmh != null && prevTimeSec != null) {
                    val prev = prevSpeedKmh!!
                    val prevT = prevTimeSec!!
                    if (time0To100 == null && prev < 100.0 && clamped >= 100.0) {
                        time0To100 = (interpolate(prevT, prev, atSec, clamped, 100.0) - start).coerceAtLeast(0.0)
                    }
                    if (time0To150 == null && prev < 150.0 && clamped >= 150.0) {
                        time0To150 = (interpolate(prevT, prev, atSec, clamped, 150.0) - start).coerceAtLeast(0.0)
                    }
                    if (time0To200 == null && prev < 200.0 && clamped >= 200.0) {
                        time0To200 = (interpolate(prevT, prev, atSec, clamped, 200.0) - start).coerceAtLeast(0.0)
                    }
                }

                samples = samples + AccelSample(t, clamped, instantG)

                val reached200 = time0To200 != null
                val slowedAfterRun = maxSpeedKmh >= 30.0 && clamped <= STOP_THRESHOLD_KMH
                val timedOut = t >= MAX_RUN_SEC
                if (reached200 || slowedAfterRun || timedOut) {
                    phase = AccelPhase.COMPLETED
                    if (time0To100 != null || maxSpeedKmh >= 50.0) {
                        finished =
                            AccelRecord(
                                time0To100 = time0To100,
                                time0To150 = time0To150,
                                time0To200 = time0To200,
                                maxSpeedKmh = maxSpeedKmh,
                                peakG = peakG,
                            )
                    }
                }
            }

            AccelPhase.COMPLETED -> {
                if (clamped <= STOP_THRESHOLD_KMH) {
                    phase = AccelPhase.READY
                }
            }
        }

        prevSpeedKmh = clamped
        prevTimeSec = atSec
        return finished
    }

    private fun interpolate(
        t0: Double,
        v0: Double,
        t1: Double,
        v1: Double,
        target: Double,
    ): Double {
        val dv = v1 - v0
        if (dv <= 1e-6) return t1
        val frac = ((target - v0) / dv).coerceIn(0.0, 1.0)
        return t0 + (t1 - t0) * frac
    }

    companion object {
        const val STOP_THRESHOLD_KMH = 0.5
        const val LAUNCH_THRESHOLD_KMH = 1.0
        const val MAX_RUN_SEC = 45.0
    }
}

/** 加速历史成绩单持久化（SharedPreferences JSON）。 */
class AccelHistoryStore(
    context: Context,
) {
    private val prefs = context.getSharedPreferences("tesla_ble_accel_history", Context.MODE_PRIVATE)

    fun load(): List<AccelRecord> {
        val raw = prefs.getString(KEY, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).map { idx ->
                val o = arr.getJSONObject(idx)
                AccelRecord(
                    id = o.optString("id", UUID.randomUUID().toString()),
                    dateMs = o.optLong("dateMs", 0L),
                    time0To100 = if (o.isNull("t100")) null else o.getDouble("t100"),
                    time0To150 = if (o.isNull("t150")) null else o.getDouble("t150"),
                    time0To200 = if (o.isNull("t200")) null else o.getDouble("t200"),
                    maxSpeedKmh = o.optDouble("maxSpeed", 0.0),
                    peakG = o.optDouble("peakG", 0.0),
                )
            }
        }.getOrDefault(emptyList())
    }

    fun save(records: List<AccelRecord>) {
        val arr = JSONArray()
        records.take(30).forEach { r ->
            arr.put(
                JSONObject().apply {
                    put("id", r.id)
                    put("dateMs", r.dateMs)
                    if (r.time0To100 != null) put("t100", r.time0To100) else put("t100", JSONObject.NULL)
                    if (r.time0To150 != null) put("t150", r.time0To150) else put("t150", JSONObject.NULL)
                    if (r.time0To200 != null) put("t200", r.time0To200) else put("t200", JSONObject.NULL)
                    put("maxSpeed", r.maxSpeedKmh)
                    put("peakG", r.peakG)
                },
            )
        }
        prefs.edit().putString(KEY, arr.toString()).apply()
    }

    private companion object {
        const val KEY = "records"
    }
}
