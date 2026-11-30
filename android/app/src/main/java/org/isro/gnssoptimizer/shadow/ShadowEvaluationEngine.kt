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

    // Directivity evaluation state
    private val recentDirectivityPairsList = ArrayDeque<OrientationDirectivityPair>(maxRecentPairs)
    private var totalDirectivityCount = 0L

    // Turn recommendation state machine
    private data class PendingTurnRecommendation(
        val timestampMs: Long,
        val targetHeadingDeg: Double,
        val predictedGainDb: Double,
        val initialMeanCn0: Double
    )
    private var pendingTurn: PendingTurnRecommendation? = null
    private val recentTurnRecordsList = ArrayDeque<TurnRecommendationRecord>(maxRecentPairs)
    private var turnsRecommendedTotal = 0L
    private var turnsCompliedTotal = 0L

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

    val currentMetrics: ShadowMetrics
        @Synchronized get() = computeMetrics()

    /**
     * Evaluates instantaneous orientation antenna directivity gain predictions at current device heading.
     * Directivity relative gain ground truth = cn0DbHz - mean(epoch cn0DbHz).
     */
    @Synchronized
    fun evaluateOrientationDirectivity(
        timestampMs: Long,
        headingDeg: Double,
        predictions: Map<SignalKey, Double>,
        epochObs: List<SatelliteObservation>
    ): List<OrientationDirectivityPair> {
        if (epochObs.isEmpty() || predictions.isEmpty()) return emptyList()

        val meanCn0 = epochObs.map { it.cn0DbHz }.average()
        val pairs = ArrayList<OrientationDirectivityPair>()

        for (obs in epochObs) {
            val predRelGain = predictions[obs.signalKey] ?: continue
            val actualRelGain = obs.cn0DbHz - meanCn0
            val errorDb = predRelGain - actualRelGain

            val pair = OrientationDirectivityPair(
                timestampMs = timestampMs,
                svid = obs.signalKey.svid,
                constellation = obs.signalKey.constellationType,
                headingDeg = headingDeg,
                predictedRelGainDb = predRelGain,
                actualRelGainDb = actualRelGain,
                errorDb = errorDb
            )
            pairs.add(pair)
            totalDirectivityCount++

            if (recentDirectivityPairsList.size >= maxRecentPairs) {
                recentDirectivityPairsList.removeFirst()
            }
            recentDirectivityPairsList.addLast(pair)
        }

        return pairs
    }

    /**
     * Issues an orientation turn guidance recommendation to track against actual device rotation.
     */
    @Synchronized
    fun onTurnRecommendationIssued(
        timestampMs: Long,
        targetHeadingDeg: Double,
        predictedGainDb: Double,
        currentMeanCn0: Double
    ) {
        // If there was a pending recommendation, mark it superseded
        pendingTurn?.let { prev ->
            val record = TurnRecommendationRecord(
                timestampMs = prev.timestampMs,
                targetHeadingDeg = prev.targetHeadingDeg,
                predictedGainDb = prev.predictedGainDb,
                initialMeanCn0 = prev.initialMeanCn0,
                finalHeadingDeg = prev.targetHeadingDeg,
                realizedGainDb = 0.0,
                durationMs = timestampMs - prev.timestampMs,
                status = TurnStatus.SUPERSEDED
            )
            if (recentTurnRecordsList.size >= maxRecentPairs) {
                recentTurnRecordsList.removeFirst()
            }
            recentTurnRecordsList.addLast(record)
        }

        pendingTurn = PendingTurnRecommendation(
            timestampMs = timestampMs,
            targetHeadingDeg = targetHeadingDeg,
            predictedGainDb = predictedGainDb,
            initialMeanCn0 = currentMeanCn0
        )
        turnsRecommendedTotal++
    }

    /**
     * Evaluates device orientation updates against any active turn recommendation.
     * Complied when |heading - target| <= 15 deg within 10s timeout window.
     */
    @Synchronized
    fun onDeviceOrientationUpdated(
        timestampMs: Long,
        currentHeadingDeg: Double,
        currentMeanCn0: Double,
        timeoutMs: Long = 10_000L,
        headingToleranceDeg: Double = 15.0
    ): TurnRecommendationRecord? {
        val current = pendingTurn ?: return null
        val elapsed = timestampMs - current.timestampMs

        // Circular heading difference using IEEEremainder [-180, 180]
        val diffDeg = abs(Math.IEEEremainder(currentHeadingDeg - current.targetHeadingDeg, 360.0))

        if (diffDeg <= headingToleranceDeg) {
            // User complied with turn recommendation
            val realizedGain = currentMeanCn0 - current.initialMeanCn0
            val record = TurnRecommendationRecord(
                timestampMs = current.timestampMs,
                targetHeadingDeg = current.targetHeadingDeg,
                predictedGainDb = current.predictedGainDb,
                initialMeanCn0 = current.initialMeanCn0,
                finalHeadingDeg = currentHeadingDeg,
                realizedGainDb = realizedGain,
                durationMs = elapsed,
                status = TurnStatus.COMPLIED
            )
            turnsCompliedTotal++
            pendingTurn = null

            if (recentTurnRecordsList.size >= maxRecentPairs) {
                recentTurnRecordsList.removeFirst()
            }
            recentTurnRecordsList.addLast(record)
            return record
        } else if (elapsed > timeoutMs) {
            // Recommendation timed out
            val realizedGain = currentMeanCn0 - current.initialMeanCn0
            val record = TurnRecommendationRecord(
                timestampMs = current.timestampMs,
                targetHeadingDeg = current.targetHeadingDeg,
                predictedGainDb = current.predictedGainDb,
                initialMeanCn0 = current.initialMeanCn0,
                finalHeadingDeg = currentHeadingDeg,
                realizedGainDb = realizedGain,
                durationMs = elapsed,
                status = TurnStatus.TIMED_OUT
            )
            pendingTurn = null

            if (recentTurnRecordsList.size >= maxRecentPairs) {
                recentTurnRecordsList.removeFirst()
            }
            recentTurnRecordsList.addLast(record)
            return record
        }

        return null
    }

    private fun computeMetrics(): ShadowMetrics {
        val n = recentPairsList.size

        var rollingRmse = 0.0
        var rollingMae = 0.0
        var persistenceRmse = 0.0
        var meanRegretReduction = 0.0
        var mlBeatsPersistencePct = 0.0

        if (n > 0) {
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
                sumRegretReduction += (absPersistErr - absErr)

                if (absErr < absPersistErr) {
                    mlBeatsPersistenceCount++
                }
            }

            rollingRmse = sqrt(sumSqError / n)
            rollingMae = sumAbsError / n
            persistenceRmse = sqrt(sumSqPersistError / n)
            meanRegretReduction = sumRegretReduction / n
            mlBeatsPersistencePct = (mlBeatsPersistenceCount.toDouble() / n) * 100.0
        }

        // Directivity metrics
        val nDir = recentDirectivityPairsList.size
        var dirRmse = 0.0
        var dirMae = 0.0
        if (nDir > 0) {
            val sumSqDir = recentDirectivityPairsList.sumOf { it.errorDb * it.errorDb }
            val sumAbsDir = recentDirectivityPairsList.sumOf { abs(it.errorDb) }
            dirRmse = sqrt(sumSqDir / nDir)
            dirMae = sumAbsDir / nDir
        }

        // Turn metrics
        val compliedTurns = recentTurnRecordsList.filter { it.status == TurnStatus.COMPLIED }
        val meanPredTurnGain = if (recentTurnRecordsList.isNotEmpty()) {
            recentTurnRecordsList.map { it.predictedGainDb }.average()
        } else 0.0
        val meanRealizedTurnGain = if (compliedTurns.isNotEmpty()) {
            compliedTurns.map { it.realizedGainDb }.average()
        } else 0.0

        return ShadowMetrics(
            totalEvaluatedPairs = totalEvaluatedCount,
            pendingQueueSize = pendingQueue.size,
            rollingRmseDb = rollingRmse,
            rollingMaeDb = rollingMae,
            persistenceRmseDb = persistenceRmse,
            meanRegretReductionDb = meanRegretReduction,
            mlBeatsPersistencePct = mlBeatsPersistencePct,
            recentPairs = recentPairsList.toList(),

            directivityRmseDb = dirRmse,
            directivityMaeDb = dirMae,
            directivityPairsCount = totalDirectivityCount,
            recentDirectivityPairs = recentDirectivityPairsList.toList(),

            turnsRecommendedCount = turnsRecommendedTotal,
            turnsCompliedCount = turnsCompliedTotal,
            meanPredictedTurnGainDb = meanPredTurnGain,
            meanRealizedTurnGainDb = meanRealizedTurnGain,
            recentTurnRecords = recentTurnRecordsList.toList()
        )
    }

    @Synchronized
    fun clear() {
        pendingQueue.clear()
        recentPairsList.clear()
        recentDirectivityPairsList.clear()
        recentTurnRecordsList.clear()
        pendingTurn = null
        totalEvaluatedCount = 0L
        totalDirectivityCount = 0L
        turnsRecommendedTotal = 0L
        turnsCompliedTotal = 0L
    }

    val pendingCount: Int
        @Synchronized get() = pendingQueue.size

    val evaluatedCount: Long
        @Synchronized get() = totalEvaluatedCount
}
