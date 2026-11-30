package org.isro.gnssoptimizer

import org.isro.gnssoptimizer.gnss.SatelliteObservation
import org.isro.gnssoptimizer.gnss.SignalKey
import org.isro.gnssoptimizer.shadow.ShadowEvaluationEngine
import org.isro.gnssoptimizer.shadow.ShadowEvaluationPair
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.sqrt

class ShadowEvaluationEngineTest {

    private fun createDummyObservation(
        timestampMs: Long,
        signalKey: SignalKey,
        cn0DbHz: Double
    ): SatelliteObservation {
        return SatelliteObservation(
            timestampMs = timestampMs,
            signalKey = signalKey,
            cn0DbHz = cn0DbHz,
            basebandCn0DbHz = cn0DbHz - 2.0,
            azimuthDegrees = 180.0,
            elevationDegrees = 45.0,
            usedInFix = true,
            hasAlmanac = true,
            hasEphemeris = true,
            signalCount = 1
        )
    }

    @Test
    fun testOrientationModelsInstantiation() {
        val dirPair = org.isro.gnssoptimizer.shadow.OrientationDirectivityPair(
            timestampMs = 1000L,
            svid = 12,
            constellation = 1,
            headingDeg = 45.0,
            predictedRelGainDb = 1.5,
            actualRelGainDb = 1.2,
            errorDb = 0.3
        )
        val turnRecord = org.isro.gnssoptimizer.shadow.TurnRecommendationRecord(
            timestampMs = 1000L,
            targetHeadingDeg = 90.0,
            predictedGainDb = 2.1,
            initialMeanCn0 = 28.5,
            finalHeadingDeg = 88.0,
            realizedGainDb = 1.9,
            durationMs = 3500L,
            status = org.isro.gnssoptimizer.shadow.TurnStatus.COMPLIED
        )
        assertEquals(0.3, dirPair.errorDb, 1e-4)
        assertEquals(org.isro.gnssoptimizer.shadow.TurnStatus.COMPLIED, turnRecord.status)
    }

    @Test
    fun testEvaluateOrientationDirectivity() {
        val engine = ShadowEvaluationEngine()
        val key1 = SignalKey(1, 1, 1575420000L)
        val key2 = SignalKey(1, 2, 1575420000L)
        val obs = listOf(
            createDummyObservation(1000L, key1, 30.0),
            createDummyObservation(1000L, key2, 40.0)
        ) // mean = 35.0, sat 1 actual rel = -5.0, sat 2 actual rel = +5.0
        val preds = mapOf(key1 to -4.5, key2 to 4.0)
        val pairs = engine.evaluateOrientationDirectivity(1000L, 0.0, preds, obs)
        assertEquals(2, pairs.size)
        // sat 1 error = -4.5 - (-5.0) = +0.5
        assertEquals(0.5, pairs[0].errorDb, 1e-3)
        // sat 2 error = 4.0 - 5.0 = -1.0
        assertEquals(-1.0, pairs[1].errorDb, 1e-3)

        val metrics = engine.currentMetrics
        assertEquals(2L, metrics.directivityPairsCount)
        // RMSE of [0.5, -1.0] = sqrt((0.25 + 1.0)/2) = sqrt(0.625) = ~0.7905
        assertEquals(kotlin.math.sqrt(0.625), metrics.directivityRmseDb, 1e-3)
        // MAE = (0.5 + 1.0)/2 = 0.75
        assertEquals(0.75, metrics.directivityMaeDb, 1e-3)
    }

    @Test
    fun testTurnRecommendationComplianceLifecycle() {
        val engine = ShadowEvaluationEngine()
        engine.onTurnRecommendationIssued(1000L, 90.0, 2.0, 25.0)

        // Check midway (heading 30 deg, not turned yet)
        val mid = engine.onDeviceOrientationUpdated(3000L, 30.0, 25.2)
        org.junit.Assert.assertNull(mid)

        // Check turned to 88 deg (within 15 deg tolerance, heading diff is 2 deg)
        val completed = engine.onDeviceOrientationUpdated(5000L, 88.0, 27.5)
        org.junit.Assert.assertNotNull(completed)
        assertEquals(org.isro.gnssoptimizer.shadow.TurnStatus.COMPLIED, completed!!.status)
        assertEquals(2.5, completed.realizedGainDb, 1e-3)
        assertEquals(4000L, completed.durationMs)

        val metrics = engine.currentMetrics
        assertEquals(1L, metrics.turnsRecommendedCount)
        assertEquals(1L, metrics.turnsCompliedCount)
        assertEquals(2.0, metrics.meanPredictedTurnGainDb, 1e-3)
        assertEquals(2.5, metrics.meanRealizedTurnGainDb, 1e-3)
    }

    @Test
    fun testTurnRecommendationTimeout() {
        val engine = ShadowEvaluationEngine()
        engine.onTurnRecommendationIssued(1000L, 90.0, 2.0, 25.0)

        // Past 10s window (12s total: 1000L + 12000L = 13000L)
        val timedOut = engine.onDeviceOrientationUpdated(13000L, 10.0, 24.8)
        org.junit.Assert.assertNotNull(timedOut)
        assertEquals(org.isro.gnssoptimizer.shadow.TurnStatus.TIMED_OUT, timedOut!!.status)

        val metrics = engine.currentMetrics
        assertEquals(1L, metrics.turnsRecommendedCount)
        assertEquals(0L, metrics.turnsCompliedCount)
    }

    @Test
    fun testPredictionEnqueueAndExactMatch() {
        val engine = ShadowEvaluationEngine(horizonMs = 15_000L, jitterToleranceMs = 1_500L)
        val key = SignalKey(constellationType = 1, svid = 14, carrierFrequencyHz = 1575420000L)

        // Enqueue prediction at t=0 for horizon t=15000ms
        // Initial C/N0 = 30.0, predicted delta = +2.0, predicted C/N0 = 32.0
        engine.enqueuePrediction(
            signalKey = key,
            predictTimestampMs = 0L,
            initialCn0 = 30.0,
            predictedDelta = 2.0,
            predictedCn0 = 32.0
        )

        assertEquals(1, engine.pendingCount)
        assertEquals(0L, engine.evaluatedCount)

        // Epoch arrives at t=15000ms with actual C/N0 = 31.0
        val obs = createDummyObservation(timestampMs = 15_000L, signalKey = key, cn0DbHz = 31.0)
        val (metrics, matched) = engine.processEpoch(listOf(obs), nowMs = 15_000L)

        assertEquals(1, matched.size)
        assertEquals(0, engine.pendingCount)
        assertEquals(1L, engine.evaluatedCount)

        val pair = matched[0]
        assertEquals(key, pair.signalKey)
        assertEquals(0L, pair.predictTimestampMs)
        assertEquals(15_000L, pair.evaluatedTimestampMs)
        assertEquals(30.0, pair.initialCn0, 1e-6)
        assertEquals(32.0, pair.predictedCn0, 1e-6)
        assertEquals(31.0, pair.actualCn0, 1e-6)

        // errorDb = predictedCn0 (32.0) - actualCn0 (31.0) = +1.0 dB
        assertEquals(1.0, pair.errorDb, 1e-6)
        // persistenceErrorDb = initialCn0 (30.0) - actualCn0 (31.0) = -1.0 dB
        assertEquals(-1.0, pair.persistenceErrorDb, 1e-6)

        // Metrics
        assertEquals(1L, metrics.totalEvaluatedPairs)
        assertEquals(0, metrics.pendingQueueSize)
        assertEquals(1.0, metrics.rollingRmseDb, 1e-6)
        assertEquals(1.0, metrics.rollingMaeDb, 1e-6)
        assertEquals(1.0, metrics.persistenceRmseDb, 1e-6)
        // Regret reduction = |persistenceError| - |errorDb| = 1.0 - 1.0 = 0.0
        assertEquals(0.0, metrics.meanRegretReductionDb, 1e-6)
    }

    @Test
    fun testPredictionMatchWithJitter() {
        val engine = ShadowEvaluationEngine(horizonMs = 15_000L, jitterToleranceMs = 1_500L)
        val key = SignalKey(constellationType = 3, svid = 22, carrierFrequencyHz = 1602000000L)

        // Enqueue at t=10_000, target is 25_000ms
        engine.enqueuePrediction(
            signalKey = key,
            predictTimestampMs = 10_000L,
            initialCn0 = 28.0,
            predictedDelta = 3.0,
            predictedCn0 = 31.0
        )

        // Epoch arrives at t=25_200ms (200ms jitter, <= 1500ms)
        val obs = createDummyObservation(timestampMs = 25_200L, signalKey = key, cn0DbHz = 30.5)
        val (metrics, matched) = engine.processEpoch(listOf(obs), nowMs = 25_200L)

        assertEquals(1, matched.size)
        val pair = matched[0]
        assertEquals(31.0 - 30.5, pair.errorDb, 1e-6) // 0.5
        assertEquals(28.0 - 30.5, pair.persistenceErrorDb, 1e-6) // -2.5

        // ML error = 0.5, persistence error = 2.5 => ML beats persistence
        assertEquals(100.0, metrics.mlBeatsPersistencePct, 1e-6)
        // Regret reduction = 2.5 - 0.5 = 2.0 dB
        assertEquals(2.0, metrics.meanRegretReductionDb, 1e-6)
    }

    @Test
    fun testMultiPairRollingRmseAndMae() {
        val engine = ShadowEvaluationEngine(horizonMs = 15_000L)
        val key1 = SignalKey(1, 1, 100L)
        val key2 = SignalKey(1, 2, 100L)

        // Pair 1: error = +2.0, persistError = +4.0
        engine.enqueuePrediction(key1, 0L, 20.0, 6.0, 26.0)
        // Pair 2: error = -1.0, persistError = -3.0
        engine.enqueuePrediction(key2, 0L, 25.0, 2.0, 27.0)

        val obs1 = createDummyObservation(15_000L, key1, 24.0) // pred 26 - actual 24 = 2.0, init 20 - actual 24 = -4.0
        val obs2 = createDummyObservation(15_000L, key2, 28.0) // pred 27 - actual 28 = -1.0, init 25 - actual 28 = -3.0

        val (metrics, _) = engine.processEpoch(listOf(obs1, obs2), nowMs = 15_000L)

        // errors: 2.0, -1.0
        // RMSE = sqrt((4 + 1) / 2) = sqrt(2.5) ≈ 1.58113883
        val expectedRmse = sqrt((4.0 + 1.0) / 2.0)
        assertEquals(expectedRmse, metrics.rollingRmseDb, 1e-4)

        // MAE = (2.0 + 1.0) / 2 = 1.5
        assertEquals(1.5, metrics.rollingMaeDb, 1e-4)

        // Persistence RMSE = sqrt((16 + 9) / 2) = sqrt(12.5) ≈ 3.5355339
        val expectedPersistRmse = sqrt((16.0 + 9.0) / 2.0)
        assertEquals(expectedPersistRmse, metrics.persistenceRmseDb, 1e-4)

        // Regret reductions: |4| - |2| = 2, |3| - |1| = 2 => mean = 2.0
        assertEquals(2.0, metrics.meanRegretReductionDb, 1e-4)
        assertEquals(100.0, metrics.mlBeatsPersistencePct, 1e-4)
    }

    @Test
    fun testDropoutCleanupAfterStaleTimeout() {
        val engine = ShadowEvaluationEngine(
            horizonMs = 15_000L,
            jitterToleranceMs = 1_500L,
            dropoutStaleTimeoutMs = 35_000L
        )
        val droppedKey = SignalKey(1, 10, 100L)
        val activeKey = SignalKey(1, 11, 100L)

        // Prediction at t=0, target t=15000ms
        engine.enqueuePrediction(droppedKey, 0L, 30.0, 1.0, 31.0)

        // Prediction at t=30000ms, target t=45000ms
        engine.enqueuePrediction(activeKey, 30_000L, 35.0, 0.0, 35.0)

        assertEquals(2, engine.pendingCount)

        // At t=36_000ms:
        // dropout cutoff = 36000 - 35000 = 1000ms.
        // droppedKey: predictTimestampMs = 0 < 1000 => evicted!
        // activeKey: predictTimestampMs = 30000 >= 1000 => retained.
        val (metrics, matched) = engine.processEpoch(emptyList(), nowMs = 36_000L)

        assertEquals(0, matched.size)
        assertEquals(1, engine.pendingCount)
        assertEquals(1, metrics.pendingQueueSize)
    }

    @Test
    fun testJitterBeyondToleranceDoesNotMatch() {
        val engine = ShadowEvaluationEngine(horizonMs = 15_000L, jitterToleranceMs = 1_500L)
        val key = SignalKey(1, 5, 100L)

        // Enqueue at t=0, target is 15_000ms
        engine.enqueuePrediction(key, 0L, 30.0, 2.0, 32.0)

        // Observation arrives at t=17_000ms (diff = 2000ms > jitter tolerance 1500ms)
        val obs = createDummyObservation(17_000L, key, 32.0)
        val (_, matched) = engine.processEpoch(listOf(obs), nowMs = 17_000L)

        assertEquals(0, matched.size)
        assertEquals(1, engine.pendingCount)
    }
}
