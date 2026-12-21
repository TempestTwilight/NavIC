package org.isro.gnssoptimizer.pipeline

import org.isro.gnssoptimizer.gnss.GnssDataSource
import org.isro.gnssoptimizer.gnss.SatelliteObservation
import org.isro.gnssoptimizer.gnss.SignalKey
import org.isro.gnssoptimizer.model.FeatureEngineering
import org.isro.gnssoptimizer.model.RidgeModel
import org.isro.gnssoptimizer.sensor.OrientationData
import org.isro.gnssoptimizer.shadow.ShadowDiskLogger
import org.isro.gnssoptimizer.shadow.ShadowEvaluationEngine
import org.isro.gnssoptimizer.shadow.ShadowLogConfig
import org.isro.gnssoptimizer.shadow.ShadowMetrics
import kotlin.math.*

class OptimizerPipeline(
    private val gnssRepository: GnssDataSource,
    private val shadowDiskLogger: ShadowDiskLogger? = null
) {
    private val temporalModel = RidgeModel.createTemporalModel()
    private val orientationModel = RidgeModel.createOrientationModel()
    val shadowEngine = ShadowEvaluationEngine()
    @Volatile var shadowConfig: ShadowLogConfig = ShadowLogConfig()

    // 8 candidate yaw angles evaluated during optimization (matching training and full compass circle)
    private val candidateAngles = doubleArrayOf(0.0, 45.0, 90.0, 135.0, 180.0, 225.0, 270.0, 315.0)

    private var firstEpochTimestampMs: Long = 0L
    private var lastMeasurementTimestampMs: Long = 0L

    // Hysteresis / anti-jitter state (reset on empty epochs)
    private var isDegradationActive: Boolean = false
    private var activeRecommendedYaw: Double? = null
    private var lastRecommendationChangeMs: Long = 0L

    // Preallocated buffers for zero-allocation inference in hot loops
    private val temporalFeatureBuffer = DoubleArray(temporalModel.numFeatures)
    private val orientationFeatureBuffer = DoubleArray(orientationModel.numFeatures)

    fun processEpoch(
        currentObs: List<SatelliteObservation>,
        orientation: OrientationData,
        nowMs: Long = System.currentTimeMillis()
    ): OptimizerUiState {
        if (firstEpochTimestampMs == 0L) {
            firstEpochTimestampMs = nowMs
        }
        if (currentObs.isNotEmpty()) {
            lastMeasurementTimestampMs = nowMs
        }

        val lagWarmupSeconds = ((nowMs - firstEpochTimestampMs) / 1000L).toInt().coerceIn(0, 10)
        val isLagHistoryReady = lagWarmupSeconds >= 10
        val elapsedBufferSeconds = if (isLagHistoryReady) 30 else (lagWarmupSeconds * 3).coerceIn(0, 29)
        val secondsWithoutMeas = if (lastMeasurementTimestampMs == 0L) {
            (nowMs - firstEpochTimestampMs) / 1000L
        } else {
            (nowMs - lastMeasurementTimestampMs) / 1000L
        }

        val visibleCount = gnssRepository.totalSatellitesInView
        val measuredCount = gnssRepository.totalSatellitesWithMeasurements
        val fixCount = gnssRepository.totalSatellitesUsedInFix

        val env = EnvironmentClassifier.classify(currentObs, visibleCount, fixCount, secondsWithoutMeas)

        if (currentObs.isEmpty()) {
            isDegradationActive = false
            activeRecommendedYaw = null
            lastRecommendationChangeMs = 0L
            return OptimizerUiState(
                status = PipelineStatus.INSUFFICIENT_DATA,
                statusMessage = env.detail,
                bufferProgressSeconds = elapsedBufferSeconds,
                environmentCondition = env.condition,
                environmentDetail = env.detail,
                lagWarmupSeconds = lagWarmupSeconds,
                isLagHistoryReady = isLagHistoryReady,
                azimuthDeg = orientation.azimuthDeg,
                pitchDeg = orientation.pitchDeg,
                rollDeg = orientation.rollDeg,
                displayHeadingDeg = orientation.displayHeadingDeg,
                satellitesVisible = visibleCount,
                satellitesWithMeasurements = measuredCount,
                satellitesUsedInFix = fixCount,
                lastUpdateEpochMs = nowMs
            )
        }

        // Calculate current baseline mean C/N0
        var sumCn0 = 0.0
        for (obs in currentObs) {
            sumCn0 += obs.cn0DbHz
        }
        val currentMeanCn0 = sumCn0 / currentObs.size

        val quality = when {
            currentMeanCn0 >= 35.0 -> SignalQuality.EXCELLENT
            currentMeanCn0 >= 30.0 -> SignalQuality.GOOD
            currentMeanCn0 >= 25.0 -> SignalQuality.FAIR
            else -> SignalQuality.POOR
        }

        // Initial 10s lag-history warmup gate
        if (lagWarmupSeconds < 10) {
            return OptimizerUiState(
                status = PipelineStatus.INITIALIZING,
                statusMessage = "Building 10s signal history (${lagWarmupSeconds}s / 10s) · ${env.condition.label}",
                bufferProgressSeconds = elapsedBufferSeconds,
                environmentCondition = env.condition,
                environmentDetail = env.detail,
                lagWarmupSeconds = lagWarmupSeconds,
                isLagHistoryReady = false,
                azimuthDeg = orientation.azimuthDeg,
                pitchDeg = orientation.pitchDeg,
                rollDeg = orientation.rollDeg,
                displayHeadingDeg = orientation.displayHeadingDeg,
                currentMeanCn0 = currentMeanCn0,
                signalQuality = quality,
                satellitesVisible = visibleCount,
                satellitesWithMeasurements = measuredCount,
                satellitesUsedInFix = fixCount,
                lastUpdateEpochMs = nowMs
            )
        }

        // ==========================================
        // STAGE 1: TEMPORAL RIDGE MODEL INFERENCE (Predicts deltaCn0 = futureCn0 - currentCn0)
        // ==========================================
        var predDeltaSum = 0.0
        var validTemporalPredictions = 0
        var topTemporalContributors: List<RidgeModel.FeatureContribution> = emptyList()
        var allTemporalContributors: List<RidgeModel.FeatureContribution> = emptyList()

        for (obs in currentObs) {
            val track = gnssRepository.tracks[obs.signalKey] ?: continue
            if (buildTemporalFeatures(obs, track, orientation, temporalFeatureBuffer)) {
                val predDelta = temporalModel.predict(temporalFeatureBuffer)
                predDeltaSum += predDelta
                validTemporalPredictions++

                if (topTemporalContributors.isEmpty()) {
                    allTemporalContributors = temporalModel.allContributions(temporalFeatureBuffer)
                    topTemporalContributors = allTemporalContributors.take(3)
                }

                // If shadow evaluation is active, enqueue prediction for delayed ground-truth comparison
                if (shadowConfig.isEvaluationActive) {
                    shadowEngine.enqueuePrediction(
                        signalKey = obs.signalKey,
                        predictTimestampMs = nowMs,
                        initialCn0 = obs.cn0DbHz,
                        predictedDelta = predDelta,
                        predictedCn0 = obs.cn0DbHz + predDelta
                    )
                }
            }
        }

        // Process shadow evaluation matching for ground truth observations arriving at this epoch
        var currentShadowMetrics = ShadowMetrics()
        if (shadowConfig.isEvaluationActive) {
            val (updatedMetrics, matchedPairs) = shadowEngine.processEpoch(currentObs, nowMs)
            currentShadowMetrics = updatedMetrics

            if (shadowConfig.isCsvLoggingEnabled && matchedPairs.isNotEmpty() && shadowDiskLogger != null) {
                shadowDiskLogger.logEvaluationPairs(matchedPairs)
            }
        }

        if (shadowConfig.isRawGnssLoggingEnabled && shadowDiskLogger != null) {
            shadowDiskLogger.logRawObservations(currentObs, orientation)
        }

        val deltaCn0 = if (validTemporalPredictions > 0) {
            predDeltaSum / validTemporalPredictions
        } else {
            0.0
        }
        val predictedCn0 = currentMeanCn0 + deltaCn0
        // Degradation hysteresis: enter <= -1.5 dB-Hz drop or < 28 dB-Hz;
        // exit only when drop > -0.8 dB-Hz and mean >= 29.5 dB-Hz.
        isDegradationActive = if (isDegradationActive) {
            (deltaCn0 <= -0.8) || (currentMeanCn0 < 29.5)
        } else {
            (deltaCn0 <= -1.5) || (currentMeanCn0 < 28.0)
        }
        val isDegradation = isDegradationActive

        // ==========================================
        // STAGE 2: CONDITIONAL ORIENTATION MODEL
        // ==========================================
        var bestYaw = orientation.azimuthDeg
        var deltaYaw = 0.0
        var improvementDb = 0.0
        var candidateResults = emptyList<CandidateResult>()
        var topOrientContributors: List<RidgeModel.FeatureContribution> = emptyList()
        var allOrientContributors: List<RidgeModel.FeatureContribution> = emptyList()

        // Directivity predictions for current orientation
        val currentDirectivityPreds = HashMap<SignalKey, Double>()
        for (obs in currentObs) {
            buildOrientationFeatures(obs, orientation.azimuthDeg, orientationFeatureBuffer)
            val predRelGain = orientationModel.predict(orientationFeatureBuffer)
            currentDirectivityPreds[obs.signalKey] = predRelGain
        }

        if (shadowConfig.isEvaluationActive && currentDirectivityPreds.isNotEmpty()) {
            val dirPairs = shadowEngine.evaluateOrientationDirectivity(
                timestampMs = nowMs,
                headingDeg = orientation.azimuthDeg,
                predictions = currentDirectivityPreds,
                epochObs = currentObs
            )
            if (shadowConfig.isCsvLoggingEnabled && dirPairs.isNotEmpty() && shadowDiskLogger != null) {
                shadowDiskLogger.logOrientationDirectivityPairs(dirPairs)
            }
        }

        // Update active turn recommendation lifecycle
        if (shadowConfig.isEvaluationActive) {
            val turnResult = shadowEngine.onDeviceOrientationUpdated(
                timestampMs = nowMs,
                currentHeadingDeg = orientation.azimuthDeg,
                currentMeanCn0 = currentMeanCn0
            )
            if (shadowConfig.isCsvLoggingEnabled && turnResult != null && shadowDiskLogger != null) {
                shadowDiskLogger.logTurnRecord(turnResult)
            }
        }

        var turnDirectionText = "Maintain Heading"
        var turnDegreesText = "0°"
        var instructionText = "Signal is optimal. No rotation needed."
        var currentStatus = PipelineStatus.MONITORING
        var statusMessage = "Monitoring: GNSS signal stable."

        if (isDegradation) {
            currentStatus = PipelineStatus.DEGRADATION_PREDICTED
            statusMessage = "Degradation predicted (Δ ${String.format("%.1f", deltaCn0)} dB-Hz). Optimizing orientation..."

            // Evaluate all candidate angles
            val evaluated = ArrayList<CandidateResult>(candidateAngles.size)
            var maxCandidateCn0 = -1e9
            var bestAngle = orientation.azimuthDeg

            for (angle in candidateAngles) {
                var candidateSum = 0.0
                var candidateCount = 0

                for (obs in currentObs) {
                    buildOrientationFeatures(obs, angle, orientationFeatureBuffer)
                    val p = orientationModel.predict(orientationFeatureBuffer)
                    candidateSum += p
                    candidateCount++
                }

                val meanCand = if (candidateCount > 0) candidateSum / candidateCount else currentMeanCn0
                evaluated.add(CandidateResult(angle, meanCand))

                if (meanCand > maxCandidateCn0) {
                    maxCandidateCn0 = meanCand
                    bestAngle = angle
                }
            }

            candidateResults = evaluated

            // Find candidate closest to current yaw for baseline comparison
            val currentCandidate = evaluated.minByOrNull {
                abs(FeatureEngineering.circularDeltaDeg(it.angleDeg, orientation.azimuthDeg))
            }
            val currentCandCn0 = currentCandidate?.meanCn0 ?: currentMeanCn0

            // Heading stickiness: keep activeRecommendedYaw unless a new candidate beats it
            // by >= 0.5 dB-Hz OR the active recommendation has been held >= 4s and is beaten.
            val prevYaw = activeRecommendedYaw
            val prevCandidate = prevYaw?.let { p -> evaluated.firstOrNull { it.angleDeg == p } }
            val chosenYaw = if (prevCandidate != null) {
                val gainOverPrev = maxCandidateCn0 - prevCandidate.meanCn0
                val heldMs = nowMs - lastRecommendationChangeMs
                if (bestAngle != prevYaw && (gainOverPrev >= 0.5 || (heldMs >= 4_000L && gainOverPrev > 0.0))) {
                    bestAngle
                } else {
                    prevYaw
                }
            } else {
                bestAngle
            }
            val chosenCandidate = evaluated.firstOrNull { it.angleDeg == chosenYaw }
            val chosenCandCn0 = chosenCandidate?.meanCn0 ?: maxCandidateCn0

            bestYaw = chosenYaw
            improvementDb = (chosenCandCn0 - currentCandCn0).coerceAtLeast(0.0)
            deltaYaw = FeatureEngineering.circularDeltaDeg(bestYaw, orientation.azimuthDeg)

            // Compute top orientation features for the chosen candidate
            if (currentObs.isNotEmpty()) {
                buildOrientationFeatures(currentObs.first(), bestYaw, orientationFeatureBuffer)
                allOrientContributors = orientationModel.allContributions(orientationFeatureBuffer)
                topOrientContributors = allOrientContributors.take(3)
            }

            if (abs(deltaYaw) <= 10.0) {
                activeRecommendedYaw = null
                lastRecommendationChangeMs = 0L
                turnDirectionText = "Aligned — Hold Heading"
                instructionText = "You are aligned with the best heading for the current sky view."
                statusMessage = "Aligned with optimal heading."
            } else if (improvementDb >= 0.5) {
                currentStatus = PipelineStatus.RECOMMENDATION_READY
                val yawChanged = (prevYaw == null) || abs(FeatureEngineering.circularDeltaDeg(bestYaw, prevYaw)) > 1.0
                activeRecommendedYaw = bestYaw
                if (yawChanged) {
                    lastRecommendationChangeMs = nowMs
                }

                val dir = if (deltaYaw > 0) "Right" else "Left"
                val deg = abs(deltaYaw).roundToInt()
                turnDirectionText = "Turn $dir $deg°"
                turnDegreesText = "${if (deltaYaw > 0) "+" else "-"}${deg}°"
                instructionText = "Rotate phone $dir by $deg° to face bearing ${bestYaw.roundToInt()}° (gain: +${String.format("%.1f", improvementDb)} dB-Hz)"
                statusMessage = "Optimization complete: $instructionText"

                // Only issue a shadow turn record when the target heading actually changes
                // (prevents 1Hz SUPERSEDED flood in ShadowEvaluationEngine).
                if (shadowConfig.isEvaluationActive && yawChanged) {
                    shadowEngine.onTurnRecommendationIssued(
                        timestampMs = nowMs,
                        targetHeadingDeg = bestYaw,
                        predictedGainDb = improvementDb,
                        currentMeanCn0 = currentMeanCn0
                    )
                }
            } else {
                activeRecommendedYaw = null
                lastRecommendationChangeMs = 0L
                turnDirectionText = "Near Optimal"
                instructionText = "Current orientation is already near optimal."
                statusMessage = "Orientation optimal for current sky view."
            }
        } else {
            activeRecommendedYaw = null
            lastRecommendationChangeMs = 0L
        }

        // Fetch updated comprehensive shadow metrics
        if (shadowConfig.isEvaluationActive) {
            currentShadowMetrics = shadowEngine.currentMetrics
        }

        return OptimizerUiState(
            status = currentStatus,
            statusMessage = statusMessage,
            bufferProgressSeconds = 30,
            environmentCondition = env.condition,
            environmentDetail = env.detail,
            lagWarmupSeconds = 10,
            isLagHistoryReady = true,
            azimuthDeg = orientation.azimuthDeg,
            pitchDeg = orientation.pitchDeg,
            rollDeg = orientation.rollDeg,
            displayHeadingDeg = orientation.displayHeadingDeg,
            currentMeanCn0 = currentMeanCn0,
            signalQuality = quality,
            satellitesVisible = visibleCount,
            satellitesWithMeasurements = measuredCount,
            satellitesUsedInFix = fixCount,
            predictedCn0Temporal = predictedCn0,
            predictedDeltaTemporal = deltaCn0,
            isDegradationPredicted = isDegradation,
            bestYawDeg = bestYaw,
            deltaYawDeg = deltaYaw,
            turnDirectionText = turnDirectionText,
            turnDegreesText = turnDegreesText,
            recommendationInstruction = instructionText,
            predictedImprovementDb = improvementDb,
            candidates = candidateResults,
            temporalTopFeatures = topTemporalContributors,
            orientationTopFeatures = topOrientContributors,
            temporalAllFeatures = allTemporalContributors,
            orientationAllFeatures = allOrientContributors,
            skyPoints = currentObs.map {
                SkyPoint(it.azimuthDegrees, it.elevationDegrees, it.cn0DbHz, it.usedInFix)
            },
            shadowMetrics = currentShadowMetrics,
            shadowConfig = shadowConfig,
            lastUpdateEpochMs = nowMs
        )
    }

    /**
     * Build 36 temporal features exactly matching 02_future_model.py.
     */
    private fun buildTemporalFeatures(
        obs: SatelliteObservation,
        track: org.isro.gnssoptimizer.gnss.SatelliteTrack,
        orient: OrientationData,
        out: DoubleArray
    ): Boolean {
        val now = obs.timestampMs

        // Find lag observations (nearest within 400ms tolerance)
        val lag1s = track.getLaggedObservation(now, 1000L) ?: obs
        val lag2s = track.getLaggedObservation(now, 2000L) ?: obs
        val lag5s = track.getLaggedObservation(now, 5000L) ?: obs
        val lag10s = track.getLaggedObservation(now, 10000L) ?: obs

        val el = Math.toRadians(obs.elevationDegrees)
        val az = Math.toRadians(obs.azimuthDegrees)
        val yaw = Math.toRadians(orient.azimuthDeg)
        val pitch = Math.toRadians(orient.pitchDeg)
        val roll = Math.toRadians(orient.rollDeg)

        val relAz = az - yaw
        val elSin = sin(el)
        val elCos = cos(el)
        val relAzSin = sin(relAz)
        val relAzCos = cos(relAz)

        val airmass = FeatureEngineering.airmassSimple(obs.elevationDegrees)
        val airmassKy = FeatureEngineering.airmassKY(obs.elevationDegrees)
        val isAboveHorizon = if (obs.elevationDegrees > 0) 1.0 else 0.0

        val freqGhz = obs.signalKey.carrierFrequencyHz / 1e9
        val freqLossDb = FeatureEngineering.freqLossDb(obs.signalKey.carrierFrequencyHz.toDouble())

        val pitchSin = sin(pitch)
        val pitchCos = cos(pitch)
        val rollSin = sin(roll)
        val rollCos = cos(roll)

        val ctype = obs.signalKey.constellationType
        val isGps = if (ctype == 1) 1.0 else 0.0
        val isSbas = if (ctype == 2) 1.0 else 0.0
        val isGlonass = if (ctype == 3) 1.0 else 0.0
        val isQzss = if (ctype == 4) 1.0 else 0.0
        val isBeidou = if (ctype == 5) 1.0 else 0.0
        val isGalileo = if (ctype == 6) 1.0 else 0.0
        val isNavic = if (ctype == 7) 1.0 else 0.0

        val relAzXEl = relAzCos * elSin
        val navicXAirmass = isNavic * airmassKy
        val gpsXAirmass = isGps * airmassKy
        val galileoXAirmass = isGalileo * airmassKy
        val freqLossXElev = freqLossDb * elSin

        val cn0Delta1s = obs.cn0DbHz - lag1s.cn0DbHz
        val cn0Delta2s = obs.cn0DbHz - lag2s.cn0DbHz
        val cn0Delta5s = obs.cn0DbHz - lag5s.cn0DbHz

        val cn0Slope1s = cn0Delta1s / 1.0
        val cn0Slope5s = cn0Delta5s / 5.0

        val elDelta1s = obs.elevationDegrees - lag1s.elevationDegrees
        val elDelta5s = obs.elevationDegrees - lag5s.elevationDegrees
        val azDelta1s = FeatureEngineering.circularDeltaDeg(obs.azimuthDegrees, lag1s.azimuthDegrees)

        // Populate array in exact order of ModelArtifacts.TEMPORAL_FEATURES (36 features)
        out[0] = elSin
        out[1] = relAzSin
        out[2] = relAzCos
        out[3] = airmassKy
        out[4] = isAboveHorizon
        out[5] = freqLossDb
        out[6] = pitchSin
        out[7] = pitchCos
        out[8] = rollSin
        out[9] = rollCos
        out[10] = isGps
        out[11] = isSbas
        out[12] = isGlonass
        out[13] = isGalileo
        out[14] = isBeidou
        out[15] = isQzss
        out[16] = isNavic
        out[17] = relAzXEl
        out[18] = freqLossXElev
        out[19] = obs.cn0DbHz
        out[20] = obs.basebandCn0DbHz
        out[21] = lag1s.cn0DbHz
        out[22] = lag2s.cn0DbHz
        out[23] = lag5s.cn0DbHz
        out[24] = lag10s.cn0DbHz
        out[25] = cn0Delta1s
        out[26] = cn0Delta2s
        out[27] = cn0Delta5s
        out[28] = cn0Slope1s
        out[29] = cn0Slope5s
        out[30] = lag1s.elevationDegrees
        out[31] = lag5s.elevationDegrees
        out[32] = lag1s.azimuthDegrees
        out[33] = elDelta1s
        out[34] = elDelta5s
        out[35] = azDelta1s

        return true
    }

    /**
     * Build 20 orientation features exactly matching ModelArtifacts.ORIENTATION_FEATURES.
     * Delegates to FeatureEngineering.buildOrientationFeatures (flat-tilt candidate yaw).
     */
    private fun buildOrientationFeatures(
        obs: SatelliteObservation,
        targetYawDeg: Double,
        out: DoubleArray
    ) {
        val features = FeatureEngineering.buildOrientationFeatures(
            elevationDeg = obs.elevationDegrees,
            azimuthDeg = obs.azimuthDegrees,
            carrierFrequencyHz = obs.signalKey.carrierFrequencyHz.toDouble(),
            constellationType = obs.signalKey.constellationType,
            targetYawDeg = targetYawDeg
        )
        System.arraycopy(features, 0, out, 0, features.size)
    }
}
