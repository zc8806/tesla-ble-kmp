package dev.mirolab.teslable.sample

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DashboardSpeedPolicyTest {
    @Test
    fun projectsSpeedWithHalfRttAndCapsAt160MsAndHalfSecondWindow() {
        assertEquals(0.0, DashboardController.projectSpeedKmh(0.3, 5.0, 200, 0.1), 1e-6)

        // rtt=200ms -> halfRtt=0.10s, elapsed=0.04s -> lead=0.14s -> 50 + 10*0.14 = 51.4
        assertEquals(51.4, DashboardController.projectSpeedKmh(50.0, 10.0, 200, 0.04), 1e-6)

        // lead capped at 0.16s even when halfRtt (0.11s) + elapsed (0.20s) = 0.31s
        assertEquals(51.6, DashboardController.projectSpeedKmh(50.0, 10.0, 260, 0.20), 1e-6)

        // stops extrapolating after 0.5s without new frame
        assertEquals(50.0, DashboardController.projectSpeedKmh(50.0, 10.0, 200, 0.51), 1e-6)
    }

    @Test
    fun gatesAuxiliaryPollsToKeepSpeedFirstWhileDriving() {
        // Rejects when BLE RTT > 320ms
        assertFalse(DashboardController.shouldRunAuxWhileDriving(321, 0.0, 20, isInitial = true, overdueSec = 99.0))

        // Yields during acceleration/braking (|accel| >= 2.0) unless fallback threshold met
        assertFalse(DashboardController.shouldRunAuxWhileDriving(200, 3.5, 11, isInitial = true, overdueSec = 0.0))
        assertTrue(DashboardController.shouldRunAuxWhileDriving(200, 3.5, 12, isInitial = true, overdueSec = 0.0))
        assertFalse(DashboardController.shouldRunAuxWhileDriving(200, -4.0, 15, isInitial = false, overdueSec = 59.0))
        assertTrue(DashboardController.shouldRunAuxWhileDriving(200, -4.0, 15, isInitial = false, overdueSec = 60.0))

        // Steady driving allows initial at 5 frames and cruise at 10 frames
        assertFalse(DashboardController.shouldRunAuxWhileDriving(210, 0.5, 4, isInitial = true, overdueSec = 0.0))
        assertTrue(DashboardController.shouldRunAuxWhileDriving(210, 0.5, 5, isInitial = true, overdueSec = 0.0))
        assertFalse(DashboardController.shouldRunAuxWhileDriving(210, 0.5, 9, isInitial = false, overdueSec = 5.0))
        assertTrue(DashboardController.shouldRunAuxWhileDriving(210, 0.5, 10, isInitial = false, overdueSec = 5.0))
    }
}
