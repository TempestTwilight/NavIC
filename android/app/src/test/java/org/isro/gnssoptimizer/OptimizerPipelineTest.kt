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

    @Test
    fun `degradation hysteresis stays active between 28 and 29_5 dB-Hz and resets on empty epoch`() {
        val fake = FakeGnssDataSource(visible = 6, measured = 6, inFix = 6)
        val pipeline = OptimizerPipeline(fake)
        val orient = OrientationData(0.0, 0.0, 0.0, 3, 0L)

        // Warmup
        val o0 = obs(1_000L, cn0 = 32.0)
        fake.record(o0)
        pipeline.processEpoch(listOf(o0), orient, nowMs = 1_000L)

        // Enter degradation (< 28 dB-Hz)
        val o1 = obs(11_500L, cn0 = 26.0)
        fake.record(o1)
        val s1 = pipeline.processEpoch(listOf(o1), orient, nowMs = 11_500L)
        assertTrue(s1.isDegradationPredicted)

        // Slight recovery to 28.5 dB-Hz stays latched inside hysteresis band
        val o2 = obs(12_500L, cn0 = 28.5)
        fake.record(o2)
        val s2 = pipeline.processEpoch(listOf(o2), orient, nowMs = 12_500L)
        assertTrue(s2.isDegradationPredicted)

        // Full steady recovery >= 29.5 dB-Hz (no large 1s jump so predicted delta > -0.8)
        for (t in listOf(13_500L, 14_500L, 15_500L, 16_500L, 17_500L, 18_500L)) {
            val o = obs(t, cn0 = 34.0)
            fake.record(o)
            pipeline.processEpoch(listOf(o), orient, nowMs = t)
        }
        val o3 = obs(19_500L, cn0 = 34.0)
        fake.record(o3)
        val s3 = pipeline.processEpoch(listOf(o3), orient, nowMs = 19_500L)
        assertFalse(s3.isDegradationPredicted)

        // Re-enter degradation then clear on empty epoch
        val o4 = obs(20_500L, cn0 = 25.0)
        fake.record(o4)
        assertTrue(pipeline.processEpoch(listOf(o4), orient, nowMs = 20_500L).isDegradationPredicted)
        pipeline.processEpoch(emptyList(), orient, nowMs = 21_500L)
        val o5 = obs(22_500L, cn0 = 28.5)
        fake.record(o5)
        assertFalse(pipeline.processEpoch(listOf(o5), orient, nowMs = 22_500L).isDegradationPredicted)
    }

    @Test
    fun `recommendation issued at most once per unchanged target heading`() {
        val fake = FakeGnssDataSource(visible = 6, measured = 6, inFix = 6)
        val pipeline = OptimizerPipeline(fake)
        val orient = OrientationData(0.0, 0.0, 0.0, 3, 0L)

        val o0 = obs(1_000L, cn0 = 22.0)
        fake.record(o0)
        pipeline.processEpoch(listOf(o0), orient, nowMs = 1_000L)

        for (t in listOf(11_500L, 12_500L, 13_500L)) {
            val o = obs(t, cn0 = 22.0)
            fake.record(o)
            pipeline.processEpoch(listOf(o), orient, nowMs = t)
        }
        assertTrue(pipeline.shadowEngine.currentMetrics.turnsRecommendedCount <= 1)
    }
}
