package org.isro.gnssoptimizer.shadow

import org.isro.gnssoptimizer.gnss.SignalKey

/**
 * Represents an enqueued prediction for a specific satellite carrier signal
 * whose target verification time is [targetTimestampMs] (usually predictTimestampMs + horizonMs).
 */
data class ShadowPendingPrediction(
    val signalKey: SignalKey,
    val predictTimestampMs: Long,
    val targetTimestampMs: Long,
    val initialCn0: Double,
    val predictedDelta: Double,
    val predictedCn0: Double
)

/**
 * Matched pair between the model's past prediction and the ground truth observation at horizon.
 */
data class ShadowEvaluationPair(
    val signalKey: SignalKey,
    val predictTimestampMs: Long,
    val evaluatedTimestampMs: Long,
    val initialCn0: Double,
    val predictedCn0: Double,
    val actualCn0: Double,
    val errorDb: Double,
    val persistenceErrorDb: Double
)

/**
 * Summary metrics of shadow evaluation over a rolling evaluation window.
 */
data class ShadowMetrics(
    val totalEvaluatedPairs: Long = 0L,
    val pendingQueueSize: Int = 0,
    val rollingRmseDb: Double = 0.0,
    val rollingMaeDb: Double = 0.0,
    val persistenceRmseDb: Double = 0.0,
    val meanRegretReductionDb: Double = 0.0,
    val mlBeatsPersistencePct: Double = 0.0,
    val recentPairs: List<ShadowEvaluationPair> = emptyList()
)

/**
 * Configuration options for shadow logging and evaluation.
 */
data class ShadowLogConfig(
    val isEvaluationActive: Boolean = true,
    val isCsvLoggingEnabled: Boolean = true,
    val isRawGnssLoggingEnabled: Boolean = false
)
