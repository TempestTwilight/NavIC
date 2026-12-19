package org.isro.gnssoptimizer

import org.isro.gnssoptimizer.gnss.SatelliteObservation
import org.isro.gnssoptimizer.gnss.SignalKey
import org.isro.gnssoptimizer.sensor.OrientationData
import org.isro.gnssoptimizer.shadow.ShadowDiskLogger
import org.junit.Assert.assertEquals
import org.junit.Test

class ShadowDiskLoggerTest {
    @Test
    fun `formatRawCsvRow includes attitude, multipath, nullable agc, state, almanac, ephemeris, signal_count`() {
        val obs = SatelliteObservation(
            timestampMs = 1700000000000L,
            signalKey = SignalKey(1, 12, 1575420000L),
            cn0DbHz = 34.5,
            basebandCn0DbHz = 31.0,
            azimuthDegrees = 180.0,
            elevationDegrees = 45.0,
            usedInFix = true,
            hasAlmanac = true,
            hasEphemeris = true,
            signalCount = 8,
            multipathIndicator = 1,
            agcDb = null,
            state = 0x1000
        )
        val orient = OrientationData(
            azimuthDeg = 90.0,
            pitchDeg = -15.5,
            rollDeg = 4.2,
            accuracy = 3,
            timestampNs = 1700000000000000000L
        )
        val row = ShadowDiskLogger.formatRawCsvRow(obs, orient)
        assertEquals(
            "1700000000000,1,12,1575420000,34.50,31.00,180.0,45.0,1,-15.5,4.2,90.0,1,,4096,1,1,8\n",
            row
        )
    }
}
