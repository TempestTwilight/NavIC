package org.isro.gnssoptimizer

import org.isro.gnssoptimizer.gnss.GnssDataSource
import org.isro.gnssoptimizer.gnss.SatelliteObservation
import org.isro.gnssoptimizer.gnss.SatelliteTrack
import org.isro.gnssoptimizer.gnss.SignalKey
import org.isro.gnssoptimizer.pipeline.EnvironmentCondition
import org.isro.gnssoptimizer.pipeline.OptimizerPipeline
import org.isro.gnssoptimizer.pipeline.PipelineStatus
import org.isro.gnssoptimizer.sensor.OrientationData
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OptimizerPipelineTest {

    private class FakeGnssDataSource(
        private val visible: Int = 0,
        private val measured: Int = 0,
        private val inFix: Int = 0
    ) : GnssDataSource {
        override val tracks: MutableMap<SignalKey, SatelliteTrack> = mutableMapOf()
        override val totalSatellitesInView: Int get() = visible
        override val totalSatellitesWithMeasurements: Int get() = measured
        override val totalSatellitesUsedInFix: Int get() = inFix

        fun record(obs: SatelliteObservation) {
            tracks.getOrPut(obs.signalKey) { SatelliteTrack(obs.signalKey) }.add(obs)
        }
    }

    private fun obs(ts: Long, cn0: Double = 32.0) = SatelliteObservation(
        timestampMs = ts,
        signalKey = SignalKey(1, 5, 1575420000L),
        cn0DbHz = cn0,
        basebandCn0DbHz = cn0,
        azimuthDegrees = 120.0,
        elevationDegrees = 45.0,
        usedInFix = true,
        hasAlmanac = true,
        hasEphemeris = true,
        signalCount = 6
    )

    @Test
    fun `empty epochs for 5s transition to INSUFFICIENT_DATA with indoor reason`() {
        val fake = FakeGnssDataSource()
        val pipeline = OptimizerPipeline(fake)
        val orient = OrientationData(0.0, 0.0, 0.0, 3, 0L)
        pipeline.processEpoch(emptyList(), orient, nowMs = 1_000L)
        val state = pipeline.processEpoch(emptyList(), orient, nowMs = 6_500L)
        assertEquals(PipelineStatus.INSUFFICIENT_DATA, state.status)
        assertEquals(EnvironmentCondition.INDOOR_OR_BLOCKED, state.environmentCondition)
    }

    @Test
    fun `10s warmup completes and enters MONITORING`() {
        val fake = FakeGnssDataSource(visible = 6, measured = 6, inFix = 6)
        val pipeline = OptimizerPipeline(fake)
        val orient = OrientationData(0.0, 0.0, 0.0, 3, 0L)
        val firstObs = obs(1_000L)
        fake.record(firstObs)
        val s1 = pipeline.processEpoch(listOf(firstObs), orient, nowMs = 1_000L)
        assertEquals(PipelineStatus.INITIALIZING, s1.status)
        assertFalse(s1.isLagHistoryReady)

        val secondObs = obs(11_500L)
        fake.record(secondObs)
        val s2 = pipeline.processEpoch(listOf(secondObs), orient, nowMs = 11_500L)
        assertTrue(s2.isLagHistoryReady)
        assertEquals(PipelineStatus.MONITORING, s2.status)
        assertEquals(EnvironmentCondition.OPEN_SKY, s2.environmentCondition)
    }
}
