package org.isro.gnssoptimizer.shadow

import org.isro.gnssoptimizer.gnss.SatelliteObservation
import org.isro.gnssoptimizer.gnss.SignalKey
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Engine for shadow evaluation of temporal C/N0 predictions against ground truth observations.
 *
 * Maintains a queue of pending predictions, matches them with observations arriving within
 * a tolerance window around the horizon target time, tracks rolling metrics, and purges stale items.
 */
class ShadowEvaluationEngine(
    private val horizonMs: Long = 15_000L,
    private val jitterToleranceMs: Long = 1_500L,
    private val dropoutStaleTimeoutMs: Long = 35_000L,
    private val maxRecentPairs: Int = 200
) {
    // Internal queue of pending predictions waiting for horizon ground truth
    private val pendingQueue = ArrayList<ShadowPendingPrediction>()

    // Rolling window of evaluated pairs (up to maxRecentPairs)
    private val recentPairsList = ArrayDeque<ShadowEvaluationPair>(maxRecentPairs)

    private var totalEvaluatedCount = 0L

    /**
     * Enqueue a prediction made at [predictTimestampMs] for target [predictTimestampMs + horizonMs].
     */
    @Synchronized
    fun enqueuePrediction(
        signalKey: SignalKey,
        predictTimestampMs: Long,
        initialCn0: Double,
        predictedDelta: Double,
        predictedCn0: Double,
        customTargetTimestampMs: Long? = null
    ) {
        val targetMs = customTargetTimestampMs ?: (predictTimestampMs + horizonMs)
        pendingQueue.add(
            ShadowPendingPrediction(
                signalKey = signalKey,
                predictTimestampMs = predictTimestampMs,
                targetTimestampMs = targetMs,
                initialCn0 = initialCn0,
                predictedDelta = predictedDelta,
                predictedCn0 = predictedCn0
            )
        )
    }

    /**
     * Process an incoming epoch of satellite observations at [nowMs].
     * Matches pending predictions whose targetTimestampMs is within [jitterToleranceMs] of [nowMs].
     * Evicts stale predictions older than [nowMs - dropoutStaleTimeoutMs].
     *
     * @return Pair of (updated ShadowMetrics, newly matched ShadowEvaluationPair list in this epoch)
     */
    @Synchronized
    fun processEpoch(
        epochObs: List<SatelliteObservation>,
        nowMs: Long
    ): Pair<ShadowMetrics, List<ShadowEvaluationPair>> {
        val newlyMatched = ArrayList<ShadowEvaluationPair>()

        // 1. Match observations with pending predictions
        for (obs in epochObs) {
            val key = obs.signalKey
            // Find closest matching pending prediction within jitter tolerance
            var bestIdx = -1
            var minDiff = Long.MAX_VALUE

            for (i in pendingQueue.indices) {
                val pending = pendingQueue[i]
                if (pending.signalKey == key) {
                    val diff = abs(nowMs - pending.targetTimestampMs)
                    if (diff <= jitterToleranceMs && diff < minDiff) {
                        minDiff = diff
                        bestIdx = i
                    }
                }
            }

            if (bestIdx != -1) {
                val matched = pendingQueue.removeAt(bestIdx)
                val actualCn0 = obs.cn0DbHz
                val errorDb = matched.predictedCn0 - actualCn0
                val persistenceErrorDb = matched.initialCn0 - actualCn0

                val evalPair = ShadowEvaluationPair(
                    signalKey = matched.signalKey,
                    predictTimestampMs = matched.predictTimestampMs,
                    evaluatedTimestampMs = nowMs,
                    initialCn0 = matched.initialCn0,
                    predictedCn0 = matched.predictedCn0,
                    actualCn0 = actualCn0,
                    errorDb = errorDb,
                    persistenceErrorDb = persistenceErrorDb
                )

                newlyMatched.add(evalPair)
                totalEvaluatedCount++

                if (recentPairsList.size >= maxRecentPairs) {
                    recentPairsList.removeFirst()
                }
                recentPairsList.addLast(evalPair)
            }
        }

        // 2. Evict stale pending predictions (dropout cutoff: nowMs - dropoutStaleTimeoutMs)
        // Also evict any predictions whose targetTimestampMs + jitterToleranceMs has passed by dropoutStaleTimeoutMs
        val dropoutCutoff = nowMs - dropoutStaleTimeoutMs
        pendingQueue.removeAll { it.predictTimestampMs < dropoutCutoff || it.targetTimestampMs < dropoutCutoff }

        // 3. Compute rolling statistics
        val metrics = computeMetrics()
        return Pair(metrics, newlyMatched)
    }

    /**
     * Compute summary metrics over recentPairsList.
     */
    @Synchronized
    fun getMetrics(): ShadowMetrics = computeMetrics()

    private fun computeMetrics(): ShadowMetrics {
        val n = recentPairsList.size
        if (n == 0) {
            return ShadowMetrics(
                totalEvaluatedPairs = totalEvaluatedCount,
                pendingQueueSize = pendingQueue.size,
                recentPairs = emptyList()
            )
        }

        var sumSqError = 0.0
        var sumAbsError = 0.0
        var sumSqPersistError = 0.0
        var sumRegretReduction = 0.0
        var mlBeatsPersistenceCount = 0

        for (pair in recentPairsList) {
            val sqErr = pair.errorDb * pair.errorDb
            val absErr = abs(pair.errorDb)
            val sqPersistErr = pair.persistenceErrorDb * pair.persistenceErrorDb
            val absPersistErr = abs(pair.persistenceErrorDb)

            sumSqError += sqErr
            sumAbsError += absErr
            sumSqPersistError += sqPersistErr
            // Regret reduction = |persistenceError| - |modelError| (positive means model improved upon persistence)
            sumRegretReduction += (absPersistErr - absErr)

            if (absErr < absPersistErr) {
                mlBeatsPersistenceCount++
            }
        }

        val rollingRmse = sqrt(sumSqError / n)
        val rollingMae = sumAbsError / n
        val persistenceRmse = sqrt(sumSqPersistError / n)
        val meanRegretReduction = sumRegretReduction / n
        val mlBeatsPersistencePct = (mlBeatsPersistenceCount.toDouble() / n) * 100.0

        return ShadowMetrics(
            totalEvaluatedPairs = totalEvaluatedCount,
            pendingQueueSize = pendingQueue.size,
            rollingRmseDb = rollingRmse,
            rollingMaeDb = rollingMae,
            persistenceRmseDb = persistenceRmse,
            meanRegretReductionDb = meanRegretReduction,
            mlBeatsPersistencePct = mlBeatsPersistencePct,
            recentPairs = recentPairsList.toList()
        )
    }

    @Synchronized
    fun clear() {
        pendingQueue.clear()
        recentPairsList.clear()
        totalEvaluatedCount = 0L
    }

    val pendingCount: Int
        @Synchronized get() = pendingQueue.size

    val evaluatedCount: Long
        @Synchronized get() = totalEvaluatedCount
}
