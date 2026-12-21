package org.isro.gnssoptimizer.pipeline

import org.isro.gnssoptimizer.model.RidgeModel
import org.isro.gnssoptimizer.shadow.ShadowLogConfig
import org.isro.gnssoptimizer.shadow.ShadowMetrics
import kotlin.math.cos
import kotlin.math.sin

enum class PipelineStatus {
    PERMISSION_REQUIRED,
    INITIALIZING,           // Buffering 30s observation window
    INSUFFICIENT_DATA,      // No satellites or C/N0 values
    MONITORING,             // Signal stable, normal monitoring
    DEGRADATION_PREDICTED,  // Temporal model predicts drop
    RECOMMENDATION_READY    // Turn recommendation calculated
}

enum class SignalQuality {
    EXCELLENT,  // >= 35 dB-Hz
    GOOD,       // 30 - 35 dB-Hz
    FAIR,       // 25 - 30 dB-Hz
    POOR        // < 25 dB-Hz
}

data class CandidateResult(
    val angleDeg: Double,
    val meanCn0: Double
)

/**
 * One satellite plotted on the sky compass: polar position from azimuth/elevation,
 * marker radius encoded from C/N0. Pure projection, unit-testable without Compose.
 */
data class SkyPoint(
    val azimuthDeg: Double,
    val elevationDeg: Double,
    val cn0DbHz: Double,
    val usedInFix: Boolean
) {
    /** Unit-circle x (east) / y (north-up) for a top-down sky plot; center = zenith. */
    fun unitXY(): Pair<Double, Double> {
        val radius = (90.0 - elevationDeg.coerceIn(0.0, 90.0)) / 90.0
        val azRad = Math.toRadians(azimuthDeg)
        return Pair(radius * sin(azRad), radius * cos(azRad))
    }
}

data class OptimizerUiState(
    val status: PipelineStatus = PipelineStatus.INITIALIZING,
    val statusMessage: String = "Initializing GNSS observation window...",
    val bufferProgressSeconds: Int = 0, // 0 to 30
    val environmentCondition: EnvironmentCondition = EnvironmentCondition.OBSTRUCTED,
    val environmentDetail: String = "Acquiring GNSS signals...",
    val lagWarmupSeconds: Int = 0, // 0 to 10
    val isLagHistoryReady: Boolean = false,

    // Current orientation (body frame for ML/CSV; displayHeadingDeg for UI compass)
    val azimuthDeg: Double = 0.0,
    val pitchDeg: Double = 0.0,
    val rollDeg: Double = 0.0,
    val displayHeadingDeg: Double = 0.0,

    // Current signal
    val currentMeanCn0: Double = 0.0,
    val signalQuality: SignalQuality = SignalQuality.FAIR,

    // Satellite counts
    val satellitesVisible: Int = 0,
    val satellitesWithMeasurements: Int = 0,
    val satellitesUsedInFix: Int = 0,

    // Stage 1: Temporal model prediction
    val predictedCn0Temporal: Double = 0.0,
    val predictedDeltaTemporal: Double = 0.0,
    val isDegradationPredicted: Boolean = false,

    // Stage 2: Orientation model recommendation
    val bestYawDeg: Double = 0.0,
    val deltaYawDeg: Double = 0.0,
    val turnDirectionText: String = "Maintain Heading",
    val turnDegreesText: String = "0°",
    val recommendationInstruction: String = "Signal is optimal. No rotation needed.",
    val predictedImprovementDb: Double = 0.0,
    val candidates: List<CandidateResult> = emptyList(),

    // Stage 3: Top feature explanations
    val temporalTopFeatures: List<RidgeModel.FeatureContribution> = emptyList(),
    val orientationTopFeatures: List<RidgeModel.FeatureContribution> = emptyList(),

    // Full ranked breakdowns for the feature inspector (audit §15.2)
    val temporalAllFeatures: List<RidgeModel.FeatureContribution> = emptyList(),
    val orientationAllFeatures: List<RidgeModel.FeatureContribution> = emptyList(),

    // Sky compass: one point per satellite in the current epoch (audit §15.1)
    val skyPoints: List<SkyPoint> = emptyList(),

    // Shadow Logging and Real-Time Evaluation
    val shadowMetrics: ShadowMetrics = ShadowMetrics(),
    val shadowConfig: ShadowLogConfig = ShadowLogConfig(),

    // Last update timestamp
    val lastUpdateEpochMs: Long = 0L
)
