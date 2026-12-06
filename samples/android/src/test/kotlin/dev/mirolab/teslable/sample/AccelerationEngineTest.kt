package dev.mirolab.teslable.sample

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AccelerationEngineTest {
    @Test
    fun linearInterpolates0To100AndResetsHandsFree() {
        val engine = AccelerationEngine()
        engine.reset(0.0)
        assertEquals(AccelPhase.READY, engine.phase)

        assertNull(engine.ingest(0.0, 10.0))
        // 10.0s -> 0 km/h, 11.0s -> 10 km/h => launch at 1.0 km/h => 10.1s
        assertNull(engine.ingest(10.0, 11.0))
        assertEquals(AccelPhase.RUNNING, engine.phase)

        // 14.0s -> 90 km/h, 15.0s -> 110 km/h => 100 km/h at 14.5s => elapsed = 4.4s
        assertNull(engine.ingest(90.0, 14.0))
        assertNull(engine.ingest(110.0, 15.0))
        assertNotNull(engine.time0To100)
        assertEquals(4.4, engine.time0To100!!, 0.01)

        // 刹停自动结单
        val record = engine.ingest(0.0, 20.0)
        assertNotNull(record)
        assertEquals(AccelPhase.COMPLETED, engine.phase)
        assertEquals(4.4, record.time0To100!!, 0.01)

        // 再喂一帧静止，免手动重置回到 READY
        assertNull(engine.ingest(0.0, 20.1))
        assertEquals(AccelPhase.READY, engine.phase)
    }

    @Test
    fun waitsForStopWhenResetWhileMovingAndLocksAllMilestonesTo200() {
        val engine = AccelerationEngine()
        engine.reset(currentSpeedKmh = 25.0)
        assertEquals(AccelPhase.WAITING_FOR_STOP, engine.phase)

        assertNull(engine.ingest(5.0, 1.0))
        assertEquals(AccelPhase.WAITING_FOR_STOP, engine.phase)

        assertNull(engine.ingest(0.0, 2.0))
        assertEquals(AccelPhase.READY, engine.phase)

        assertNull(engine.ingest(10.0, 3.0))
        assertEquals(AccelPhase.RUNNING, engine.phase)
        assertNull(engine.ingest(100.0, 6.0))
        assertNull(engine.ingest(150.0, 9.0))
        val record = engine.ingest(200.0, 14.0)
        assertNotNull(record)
        assertEquals(AccelPhase.COMPLETED, engine.phase)
        assertNotNull(record.time0To100)
        assertNotNull(record.time0To150)
        assertNotNull(record.time0To200)
        assertTrue(record.peakG > 0.0)
    }
}
