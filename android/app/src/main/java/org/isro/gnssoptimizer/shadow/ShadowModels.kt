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
 * Zero-lag instantaneous evaluation of antenna directivity prediction vs observed relative C/N0.
 */
data class OrientationDirectivityPair(
    val timestampMs: Long,
    val svid: Int,
    val constellation: Int,
    val headingDeg: Double,
    val predictedRelGainDb: Double,
    val actualRelGainDb: Double,
    val errorDb: Double
)

/**
 * Lifecycle status of an orientation turn guidance recommendation.
 */
enum class TurnStatus {
    PENDING,
    COMPLIED,
    TIMED_OUT,
    SUPERSEDED
}

/**
 * Record tracking an issued orientation recommendation and physical user rotation.
 */
data class TurnRecommendationRecord(
    val timestampMs: Long,
    val targetHeadingDeg: Double,
    val predictedGainDb: Double,
    val initialMeanCn0: Double,
    val finalHeadingDeg: Double,
    val realizedGainDb: Double,
    val durationMs: Long,
    val status: TurnStatus
)

/**
 * Summary metrics of shadow evaluation over a rolling evaluation window.
 */
data class ShadowMetrics(
    // Temporal horizon metrics
    val totalEvaluatedPairs: Long = 0L,
    val pendingQueueSize: Int = 0,
    val rollingRmseDb: Double = 0.0,
    val rollingMaeDb: Double = 0.0,
    val persistenceRmseDb: Double = 0.0,
    val meanRegretReductionDb: Double = 0.0,
    val mlBeatsPersistencePct: Double = 0.0,
    val recentPairs: List<ShadowEvaluationPair> = emptyList(),

    // Orientation directivity metrics (zero-lag)
    val directivityRmseDb: Double = 0.0,
    val directivityMaeDb: Double = 0.0,
    val directivityPairsCount: Long = 0L,
    val recentDirectivityPairs: List<OrientationDirectivityPair> = emptyList(),

    // Turn recommendation compliance metrics
    val turnsRecommendedCount: Long = 0L,
    val turnsCompliedCount: Long = 0L,
    val meanPredictedTurnGainDb: Double = 0.0,
    val meanRealizedTurnGainDb: Double = 0.0,
    val recentTurnRecords: List<TurnRecommendationRecord> = emptyList()
)

/**
 * Configuration options for shadow logging and evaluation.
 */
data class ShadowLogConfig(
    val isEvaluationActive: Boolean = true,
    val isCsvLoggingEnabled: Boolean = true,
    val isRawGnssLoggingEnabled: Boolean = false
)

data class LogStorageInfo(
    val evalRowCount: Long = 0L,
    val dirRowCount: Long = 0L,
    val turnRowCount: Long = 0L,
    val rawRowCount: Long = 0L,
    val totalSizeBytes: Long = 0L
) {
    val totalRows: Long get() = evalRowCount + dirRowCount + turnRowCount + rawRowCount
    val sizeKb: Double get() = totalSizeBytes / 1024.0
}
