package org.isro.gnssoptimizer.pipeline

import android.location.GnssMeasurement
import org.isro.gnssoptimizer.gnss.SatelliteObservation

enum class EnvironmentCondition(val label: String) {
    OPEN_SKY("Open Sky"),
    OBSTRUCTED("Obstructed"),
    HIGH_MULTIPATH("Multipath"),
    INDOOR_OR_BLOCKED("Indoor / Blocked")
}

data class EnvironmentAssessment(
    val condition: EnvironmentCondition,
    val detail: String
)

object EnvironmentClassifier {
    fun classify(
        observations: List<SatelliteObservation>,
        visibleCount: Int,
        inFixCount: Int,
        secondsWithoutMeasurements: Long
    ): EnvironmentAssessment {
        if (observations.isEmpty()) {
            return if (secondsWithoutMeasurements >= 5L) {
                EnvironmentAssessment(
                    EnvironmentCondition.INDOOR_OR_BLOCKED,
                    "No GNSS signals for ${secondsWithoutMeasurements}s — move outdoors or near a window."
                )
            } else {
                EnvironmentAssessment(
                    EnvironmentCondition.OBSTRUCTED,
                    "Acquiring GNSS signals..."
                )
            }
        }

        val meanCn0 = observations.sumOf { it.cn0DbHz } / observations.size
        if (inFixCount == 0 && meanCn0 < 20.0) {
            return EnvironmentAssessment(
                EnvironmentCondition.INDOOR_OR_BLOCKED,
                "0 satellites in fix and very weak C/N₀ (${String.format("%.1f", meanCn0)} dB-Hz) — move outdoors or near a window."
            )
        }

        val multipathCount = observations.count {
            it.multipathIndicator == GnssMeasurement.MULTIPATH_INDICATOR_DETECTED
        }
        val multipathRatio = multipathCount.toDouble() / observations.size
        if (multipathRatio >= 0.35) {
            return EnvironmentAssessment(
                EnvironmentCondition.HIGH_MULTIPATH,
                "Reflected signals on $multipathCount/${observations.size} channels — high multipath."
            )
        }

        val lowFixRatio = visibleCount >= 4 && (inFixCount.toDouble() / visibleCount) < 0.4
        if (lowFixRatio || meanCn0 < 26.0) {
            return EnvironmentAssessment(
                EnvironmentCondition.OBSTRUCTED,
                "Partial sky obstruction ($inFixCount/$visibleCount in fix, mean ${String.format("%.1f", meanCn0)} dB-Hz)."
            )
        }

        return EnvironmentAssessment(
            EnvironmentCondition.OPEN_SKY,
            "Clear sky view ($inFixCount in fix, mean ${String.format("%.1f", meanCn0)} dB-Hz)."
        )
    }
}
