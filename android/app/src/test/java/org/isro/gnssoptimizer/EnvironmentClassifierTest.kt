package org.isro.gnssoptimizer

import android.location.GnssMeasurement
import org.isro.gnssoptimizer.gnss.SatelliteObservation
import org.isro.gnssoptimizer.gnss.SignalKey
import org.isro.gnssoptimizer.pipeline.EnvironmentClassifier
import org.isro.gnssoptimizer.pipeline.EnvironmentCondition
import org.junit.Assert.assertEquals
import org.junit.Test

class EnvironmentClassifierTest {

    private fun obs(
        svid: Int,
        cn0: Double,
        usedInFix: Boolean = true,
        multipath: Int = GnssMeasurement.MULTIPATH_INDICATOR_NOT_DETECTED
    ) = SatelliteObservation(
        timestampMs = 1000L,
        signalKey = SignalKey(1, svid, 1575420000L),
        cn0DbHz = cn0,
        basebandCn0DbHz = cn0,
        azimuthDegrees = 90.0,
        elevationDegrees = 45.0,
        usedInFix = usedInFix,
        hasAlmanac = true,
        hasEphemeris = true,
        signalCount = 8,
        multipathIndicator = multipath,
        agcDb = null
    )

    @Test
    fun `empty measurements for 5s or more classifies as INDOOR_OR_BLOCKED`() {
        val res = EnvironmentClassifier.classify(
            observations = emptyList(),
            visibleCount = 0,
            inFixCount = 0,
            secondsWithoutMeasurements = 5L
        )
        assertEquals(EnvironmentCondition.INDOOR_OR_BLOCKED, res.condition)
    }

    @Test
    fun `high multipath ratio classifies as HIGH_MULTIPATH`() {
        val list = listOf(
            obs(1, 30.0, multipath = GnssMeasurement.MULTIPATH_INDICATOR_DETECTED),
            obs(2, 31.0, multipath = GnssMeasurement.MULTIPATH_INDICATOR_DETECTED),
            obs(3, 33.0, multipath = GnssMeasurement.MULTIPATH_INDICATOR_NOT_DETECTED),
            obs(4, 34.0, multipath = GnssMeasurement.MULTIPATH_INDICATOR_NOT_DETECTED)
        )
        val res = EnvironmentClassifier.classify(list, visibleCount = 6, inFixCount = 4, secondsWithoutMeasurements = 0L)
        assertEquals(EnvironmentCondition.HIGH_MULTIPATH, res.condition)
    }

    @Test
    fun `low fix ratio or weak cn0 classifies as OBSTRUCTED`() {
        val list = listOf(obs(1, 24.0, usedInFix = true), obs(2, 23.0, usedInFix = false))
        val res = EnvironmentClassifier.classify(list, visibleCount = 8, inFixCount = 2, secondsWithoutMeasurements = 0L)
        assertEquals(EnvironmentCondition.OBSTRUCTED, res.condition)
    }

    @Test
    fun `strong signals and healthy fix ratio classifies as OPEN_SKY`() {
        val list = (1..6).map { obs(it, 36.0, usedInFix = true) }
        val res = EnvironmentClassifier.classify(list, visibleCount = 7, inFixCount = 6, secondsWithoutMeasurements = 0L)
        assertEquals(EnvironmentCondition.OPEN_SKY, res.condition)
    }
}
