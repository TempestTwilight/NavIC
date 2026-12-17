package org.isro.gnssoptimizer.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.isro.gnssoptimizer.model.RidgeModel
import org.isro.gnssoptimizer.pipeline.EnvironmentCondition
import org.isro.gnssoptimizer.pipeline.OptimizerUiState
import org.isro.gnssoptimizer.pipeline.PipelineStatus
import org.isro.gnssoptimizer.pipeline.SignalQuality
import org.isro.gnssoptimizer.pipeline.SkyPoint
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

@Composable
fun OptimizerDashboard(
    state: OptimizerUiState,
    modifier: Modifier = Modifier
) {
    // Feature inspector (audit §15.2): which breakdown, if any, is open. Local UI
    // state only — the lists themselves live in OptimizerUiState.
    var inspector by remember { mutableStateOf<InspectorKind?>(null) }
    var showDiagnostics by remember { mutableStateOf(false) }

    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
            // ================= HEADER =================
            item {
                HeaderSection(state)
            }

            // ================= STATUS BANNER (only when non-nominal) =================
            if (state.status != PipelineStatus.MONITORING || state.environmentCondition != EnvironmentCondition.OPEN_SKY) {
                item {
                    StatusBanner(state)
                }
            }

            // ================= HERO: RECOMMENDATION + MODEL PREDICTIONS =================
            item {
                HeroPredictionRecommendationCard(state = state)
            }

            // ================= SKY COMPASS (only when satellites are visible) =================
            if (state.skyPoints.isNotEmpty()) {
                item {
                    SkyCompass(
                        points = state.skyPoints,
                        currentHeadingDeg = state.azimuthDeg,
                        bestHeadingDeg = if (state.isDegradationPredicted) state.bestYawDeg else null
                    )
                }
            }

            // ================= DIAGNOSTICS (collapsed by default) =================
            item {
                DiagnosticsToggleRow(
                    expanded = showDiagnostics,
                    onToggle = { showDiagnostics = !showDiagnostics }
                )
            }

            if (showDiagnostics) {
                item {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        OrientationCard(
                            modifier = Modifier.weight(1f),
                            azimuth = state.azimuthDeg,
                            pitch = state.pitchDeg,
                            roll = state.rollDeg
                        )
                        SignalStrengthCard(
                            modifier = Modifier.weight(1f),
                            cn0 = state.currentMeanCn0,
                            quality = state.signalQuality
                        )
                    }
                }
                item {
                    SatelliteStatusCard(
                        visible = state.satellitesVisible,
                        measured = state.satellitesWithMeasurements,
                        inFix = state.satellitesUsedInFix
                    )
                }
                item {
                    ExpectedSignalChangeCard(state = state)
                }
                item {
                    SectionTitle("FEATURE CONTRIBUTIONS (TOP 3)")
                }
                item {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        FeatureContributionCard(
                            modifier = Modifier.weight(1f),
                            title = "Temporal Model",
                            subtitle = "Predicting t+1s · tap for all",
                            features = state.temporalTopFeatures,
                            onClick = { inspector = InspectorKind.TEMPORAL }
                        )
                        FeatureContributionCard(
                            modifier = Modifier.weight(1f),
                            title = "Orientation Model",
                            subtitle = "Physics Interaction · tap for all",
                            features = state.orientationTopFeatures,
                            onClick = { inspector = InspectorKind.ORIENTATION }
                        )
                    }
                }
            }

            item {
                Spacer(modifier = Modifier.height(24.dp))
            }
        }

    // Full breakdown dialog (audit §15.2). Data may refresh under it every epoch;
    // reading from state keeps it current and costs nothing extra.
    val kind = inspector
    if (kind != null) {
        val features = when (kind) {
            InspectorKind.TEMPORAL -> state.temporalAllFeatures
            InspectorKind.ORIENTATION -> state.orientationAllFeatures
        }
        FeatureInspectorDialog(
            title = when (kind) {
                InspectorKind.TEMPORAL -> "Temporal Model — All Features"
                InspectorKind.ORIENTATION -> "Orientation Model — All Features"
            },
            features = features,
            onDismiss = { inspector = null }
        )
    }
}

@Composable
fun HeaderSection(state: OptimizerUiState) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = "ISRO GNSS OPTIMIZER",
                color = CyanAccent,
                fontSize = 18.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 1.sp
            )
            Text(
                text = "On-Device Ridge Inference Engine",
                color = TextSecondary,
                fontSize = 12.sp
            )
        }
        val envColor = when (state.environmentCondition) {
            EnvironmentCondition.OPEN_SKY -> GreenSignal
            EnvironmentCondition.OBSTRUCTED -> YellowWarning
            EnvironmentCondition.HIGH_MULTIPATH -> YellowWarning
            EnvironmentCondition.INDOOR_OR_BLOCKED -> RedAlert
        }
        val (badgeBg, badgeText, badgeColor) = when (state.status) {
            PipelineStatus.PERMISSION_REQUIRED -> Triple(RedAlert.copy(alpha = 0.2f), "NO PERM", RedAlert)
            PipelineStatus.INITIALIZING -> Triple(YellowWarning.copy(alpha = 0.2f), "BUFFERING", YellowWarning)
            PipelineStatus.INSUFFICIENT_DATA -> Triple(YellowWarning.copy(alpha = 0.2f), "NO GNSS", YellowWarning)
            PipelineStatus.MONITORING -> Triple(GreenSignal.copy(alpha = 0.2f), "TRACKING", GreenSignal)
            PipelineStatus.DEGRADATION_PREDICTED -> Triple(RedAlert.copy(alpha = 0.2f), "ALERT", RedAlert)
            PipelineStatus.RECOMMENDATION_READY -> Triple(CyanAccent.copy(alpha = 0.2f), "OPTIMIZED", CyanAccent)
        }
        Row(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Surface(
                color = envColor.copy(alpha = 0.14f),
                shape = RoundedCornerShape(6.dp),
                border = androidx.compose.foundation.BorderStroke(1.dp, envColor.copy(alpha = 0.35f))
            ) {
                Text(
                    text = state.environmentCondition.label,
                    color = envColor,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 4.dp)
                )
            }
            Surface(
                color = badgeBg,
                shape = RoundedCornerShape(6.dp),
                border = androidx.compose.foundation.BorderStroke(1.dp, badgeColor.copy(alpha = 0.4f))
            ) {
                Text(
                    text = badgeText,
                    color = badgeColor,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                )
            }
        }
    }
}

@Composable
fun StatusBanner(state: OptimizerUiState) {
    if (state.status == PipelineStatus.MONITORING && state.environmentCondition == EnvironmentCondition.OPEN_SKY) {
        return
    }
    Surface(
        color = CardBg,
        shape = RoundedCornerShape(8.dp),
        border = androidx.compose.foundation.BorderStroke(1.dp, CardBorder),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier.padding(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = state.statusMessage,
                    color = TextPrimary,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium
                )
                if (state.environmentDetail.isNotBlank()) {
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = state.environmentDetail,
                        color = TextSecondary,
                        fontSize = 11.sp
                    )
                }
                if (state.status == PipelineStatus.INITIALIZING) {
                    LinearProgressIndicator(
                        progress = { (state.lagWarmupSeconds / 10f).coerceIn(0f, 1f) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 8.dp)
                            .height(4.dp),
                        color = CyanAccent,
                        trackColor = MutedBg
                    )
                }
            }
        }
    }
}

@Composable
private fun DiagnosticsToggleRow(
    expanded: Boolean,
    onToggle: () -> Unit
) {
    Surface(
        color = CardBg,
        shape = RoundedCornerShape(8.dp),
        border = androidx.compose.foundation.BorderStroke(1.dp, CardBorder),
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onToggle() }
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "DIAGNOSTICS",
                color = TextSecondary,
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 1.2.sp
            )
            Text(
                text = if (expanded) "Hide ▴" else "Show ▾",
                color = CyanAccent,
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold
            )
        }
    }
}

@Composable
fun SectionTitle(title: String) {
    Text(
        text = title,
        color = TextSecondary,
        fontSize = 11.sp,
        fontWeight = FontWeight.Bold,
        letterSpacing = 1.2.sp,
        modifier = Modifier.padding(top = 6.dp)
    )
}

// ================= CARD 1: CURRENT ORIENTATION =================
@Composable
fun OrientationCard(
    modifier: Modifier = Modifier,
    azimuth: Double,
    pitch: Double,
    roll: Double
) {
    DashboardCard(modifier = modifier, title = "Current Orientation") {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            OrientationMetric("YAW", "${azimuth.roundToInt()}°")
            OrientationMetric("PITCH", "${pitch.roundToInt()}°")
            OrientationMetric("ROLL", "${roll.roundToInt()}°")
        }
    }
}

@Composable
fun OrientationMetric(label: String, value: String) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(text = label, color = TextSecondary, fontSize = 10.sp, fontWeight = FontWeight.SemiBold)
        Text(
            text = value,
            color = TextPrimary,
            fontSize = 16.sp,
            fontWeight = FontWeight.Bold,
            fontFamily = FontFamily.Monospace
        )
    }
}

// ================= CARD 2: SIGNAL STRENGTH =================
@Composable
fun SignalStrengthCard(
    modifier: Modifier = Modifier,
    cn0: Double,
    quality: SignalQuality
) {
    val (color, label) = when (quality) {
        SignalQuality.EXCELLENT -> Pair(GreenSignal, "Excellent")
        SignalQuality.GOOD -> Pair(GreenSignal, "Good")
        SignalQuality.FAIR -> Pair(YellowWarning, "Fair")
        SignalQuality.POOR -> Pair(RedAlert, "Poor")
    }

    DashboardCard(modifier = modifier, title = "Signal Strength") {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.Bottom
        ) {
            Column {
                Text(
                    text = if (cn0 > 0) String.format("%.1f", cn0) else "--",
                    color = color,
                    fontSize = 24.sp,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace
                )
                Text(text = "dB-Hz (Mean)", color = TextSecondary, fontSize = 10.sp)
            }
            Surface(
                color = color.copy(alpha = 0.15f),
                shape = RoundedCornerShape(4.dp)
            ) {
                Text(
                    text = label,
                    color = color,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                )
            }
        }
    }
}

// ================= CARD 3: SATELLITE STATUS =================
@Composable
fun SatelliteStatusCard(visible: Int, measured: Int, inFix: Int) {
    DashboardCard(modifier = Modifier.fillMaxWidth(), title = "Satellite Status") {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceAround) {
            SatelliteMetric("VISIBLE", visible.toString())
            SatelliteMetric("MEASURED", measured.toString(), CyanAccent)
            SatelliteMetric("IN FIX", inFix.toString(), GreenSignal)
        }
    }
}

@Composable
fun SatelliteMetric(label: String, count: String, highlightColor: Color = TextPrimary) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(text = label, color = TextSecondary, fontSize = 10.sp, fontWeight = FontWeight.SemiBold)
        Text(
            text = count,
            color = highlightColor,
            fontSize = 18.sp,
            fontWeight = FontWeight.Bold,
            fontFamily = FontFamily.Monospace
        )
    }
}

// ================= HERO: RECOMMENDATION + MODEL PREDICTIONS =================
@Composable
fun HeroPredictionRecommendationCard(state: OptimizerUiState) {
    val delta = state.predictedDeltaTemporal
    val deltaColor = if (delta >= 0) GreenSignal else if (delta > -1.5) YellowWarning else RedAlert
    val deltaSign = if (delta >= 0) "+" else ""

    DashboardCard(modifier = Modifier.fillMaxWidth(), title = "MODEL PREDICTION & RECOMMENDATION") {
        // 1. Actionable directive
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = state.turnDirectionText,
                    color = if (state.isDegradationPredicted) CyanAccent else GreenSignal,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Bold
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = state.recommendationInstruction,
                    color = TextSecondary,
                    fontSize = 12.sp
                )
            }
            Surface(
                color = MutedBg,
                shape = RoundedCornerShape(8.dp),
                border = androidx.compose.foundation.BorderStroke(1.dp, CardBorder)
            ) {
                Text(
                    text = state.turnDegreesText,
                    color = if (state.deltaYawDeg != 0.0) CyanAccent else TextSecondary,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                )
            }
        }

        Spacer(modifier = Modifier.height(12.dp))
        HorizontalDivider(color = CardBorder, thickness = 1.dp)
        Spacer(modifier = Modifier.height(10.dp))

        // 2. Temporal (t+1s) + 3. Target Heading
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("TEMPORAL (t+1s)", color = TextSecondary, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = if (state.isLagHistoryReady) String.format("%.1f dB-Hz", state.predictedCn0Temporal) else "Buffering...",
                    color = TextPrimary,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace
                )
                Text(
                    text = if (state.isLagHistoryReady) "Δ $deltaSign${String.format("%.1f", delta)} dB-Hz" else "Horizon: 1000ms",
                    color = deltaColor,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                Text("TARGET HEADING", color = TextSecondary, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = if (state.isDegradationPredicted) "${state.bestYawDeg.roundToInt()}°" else "Optimal",
                    color = if (state.isDegradationPredicted) CyanAccent else GreenSignal,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace
                )
                Text(
                    text = "Current: ${state.azimuthDeg.roundToInt()}°",
                    color = TextSecondary,
                    fontSize = 11.sp
                )
            }
        }
        if (!state.isLagHistoryReady) {
            Spacer(modifier = Modifier.height(10.dp))
            Surface(
                color = YellowWarning.copy(alpha = 0.12f),
                shape = RoundedCornerShape(6.dp),
                border = androidx.compose.foundation.BorderStroke(1.dp, YellowWarning.copy(alpha = 0.35f))
            ) {
                Text(
                    text = "Warming up 10s lags (${state.lagWarmupSeconds}/10s)",
                    color = YellowWarning,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                )
            }
        }
    }
}

// ================= CARD 4: TEMPORAL PREDICTION =================
@Composable
fun TemporalPredictionCard(modifier: Modifier = Modifier, state: OptimizerUiState) {
    val delta = state.predictedDeltaTemporal
    val deltaColor = if (delta >= 0) GreenSignal else if (delta > -1.5) YellowWarning else RedAlert
    val deltaSign = if (delta >= 0) "+" else ""

    DashboardCard(modifier = modifier, title = "Temporal (t+1s)") {
        Text(
            text = if (state.bufferProgressSeconds >= 30) String.format("%.1f dB-Hz", state.predictedCn0Temporal) else "Buffering...",
            color = TextPrimary,
            fontSize = 18.sp,
            fontWeight = FontWeight.Bold,
            fontFamily = FontFamily.Monospace
        )
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = if (state.bufferProgressSeconds >= 30) "Δ $deltaSign${String.format("%.1f", delta)} dB-Hz" else "Horizon: 1000ms",
            color = deltaColor,
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold
        )
    }
}

// ================= CARD 5: ORIENTATION MODEL =================
@Composable
fun OrientationModelCard(modifier: Modifier = Modifier, state: OptimizerUiState) {
    DashboardCard(modifier = modifier, title = "Target Heading") {
        Text(
            text = if (state.isDegradationPredicted) "${state.bestYawDeg.roundToInt()}°" else "Optimal",
            color = if (state.isDegradationPredicted) CyanAccent else GreenSignal,
            fontSize = 18.sp,
            fontWeight = FontWeight.Bold,
            fontFamily = FontFamily.Monospace
        )
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = "Current: ${state.azimuthDeg.roundToInt()}°",
            color = TextSecondary,
            fontSize = 12.sp
        )
    }
}

// ================= CARD 6: RECOMMENDATION =================
@Composable
fun RecommendationCard(state: OptimizerUiState) {
    DashboardCard(modifier = Modifier.fillMaxWidth(), title = "Orientation Recommendation") {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = state.turnDirectionText,
                    color = if (state.isDegradationPredicted) CyanAccent else GreenSignal,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Bold
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = state.recommendationInstruction,
                    color = TextSecondary,
                    fontSize = 12.sp
                )
            }
            Surface(
                color = MutedBg,
                shape = RoundedCornerShape(8.dp),
                border = androidx.compose.foundation.BorderStroke(1.dp, CardBorder)
            ) {
                Text(
                    text = state.turnDegreesText,
                    color = if (state.deltaYawDeg != 0.0) CyanAccent else TextSecondary,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                )
            }
        }
    }
}

// ================= CARD 7: EXPECTED SIGNAL CHANGE =================
@Composable
fun ExpectedSignalChangeCard(state: OptimizerUiState) {
    val gain = state.predictedImprovementDb
    val gainColor = if (gain > 0) GreenSignal else TextSecondary

    DashboardCard(modifier = Modifier.fillMaxWidth(), title = "Expected Signal Change") {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column {
                Text(text = "CURRENT MEASURED", color = TextSecondary, fontSize = 10.sp)
                Text(
                    text = "${String.format("%.1f", state.currentMeanCn0)} dB-Hz",
                    color = TextPrimary,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace
                )
            }
            Text(text = "➔", color = CyanAccent, fontSize = 18.sp)
            Column {
                Text(text = "PROJECTED", color = TextSecondary, fontSize = 10.sp)
                Text(
                    text = "${String.format("%.1f", state.currentMeanCn0 + gain)} dB-Hz",
                    color = CyanAccent,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace
                )
            }
            Surface(
                color = gainColor.copy(alpha = 0.15f),
                shape = RoundedCornerShape(6.dp)
            ) {
                Text(
                    text = "+${String.format("%.1f", gain)} dB-Hz",
                    color = gainColor,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                )
            }
        }
    }
}

// ================= CARD 8 & 9: FEATURE CONTRIBUTIONS =================
@Composable
fun FeatureContributionCard(
    modifier: Modifier = Modifier,
    title: String,
    subtitle: String,
    features: List<RidgeModel.FeatureContribution>,
    onClick: () -> Unit = {}
) {
    DashboardCard(
        modifier = modifier.clickable(enabled = features.isNotEmpty()) { onClick() },
        title = title
    ) {
        Text(text = subtitle, color = TextSecondary, fontSize = 10.sp)
        Spacer(modifier = Modifier.height(6.dp))

        if (features.isEmpty()) {
            Text(text = "Awaiting data...", color = TextSecondary, fontSize = 11.sp)
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                for (f in features) {
                    val sign = if (f.isPositive) "+" else "-"
                    val color = if (f.isPositive) GreenSignal else RedAlert
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = f.name.take(12),
                            color = TextPrimary,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Medium
                        )
                        Text(
                            text = "$sign${String.format("%.2f", f.absContribution)}",
                            color = color,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            fontFamily = FontFamily.Monospace
                        )
                    }
                }
            }
        }
    }
}

// ================= REUSABLE CARD CONTAINER =================
@Composable
fun DashboardCard(
    modifier: Modifier = Modifier,
    title: String,
    content: @Composable ColumnScope.() -> Unit
) {
    Surface(
        modifier = modifier,
        color = CardBg,
        shape = RoundedCornerShape(8.dp),
        border = androidx.compose.foundation.BorderStroke(1.dp, CardBorder)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp)
        ) {
            Text(
                text = title.uppercase(),
                color = TextSecondary,
                fontSize = 10.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 0.8.sp
            )
            Spacer(modifier = Modifier.height(8.dp))
            content()
        }
    }
}

// ================= SKY COMPASS (audit §15.1) =================
private enum class InspectorKind { TEMPORAL, ORIENTATION }

/**
 * Top-down sky plot: center = zenith (90° elevation), rim = horizon. Each satellite
 * is a dot at its azimuth/elevation, radius scaled by C/N0; satellites used in the
 * fix get a cyan ring. The white needle is the current heading, the cyan needle the
 * model's best heading. Cardinal letters sit outside the rim.
 */
@Composable
fun SkyCompass(
    points: List<SkyPoint>,
    currentHeadingDeg: Double,
    bestHeadingDeg: Double?,
    modifier: Modifier = Modifier
) {
    var showLegend by remember { mutableStateOf(false) }
    val inFixCount = points.count { it.usedInFix }
    val facing = if (bestHeadingDeg != null) "best heading ${bestHeadingDeg.roundToInt()}°" else "no turn recommended"
    DashboardCard(
        modifier = modifier
            .fillMaxWidth()
            .semantics {
                contentDescription =
                    "Sky compass, ${points.size} satellites, $inFixCount in fix. " +
                    "Current heading ${currentHeadingDeg.roundToInt()} degrees, $facing."
            },
        title = "Sky Compass"
    ) {
        Box(
            modifier = Modifier.fillMaxWidth(),
            contentAlignment = Alignment.Center
        ) {
            val diameter = 172.dp
            Canvas(
                modifier = Modifier
                    .size(diameter)
                    .clearAndSetSemantics { }
            ) {
                val center = Offset(size.width / 2f, size.height / 2f)
                val radius = size.minDimension / 2f

                // Elevation rings: zenith dot + 60°/30°/horizon.
                listOf(0f, 0.333f, 0.667f, 1f).forEach { frac ->
                    drawCircle(
                        color = CardBorder,
                        radius = radius * frac,
                        center = center,
                        style = Stroke(width = 1.dp.toPx())
                    )
                }
                drawCircle(color = CardBorder, radius = 2.dp.toPx(), center = center)

                // Best-heading needle (cyan), then current-heading needle (white).
                fun drawNeedle(headingDeg: Double, color: Color, widthDp: Float) {
                    val rad = Math.toRadians(headingDeg)
                    val end = Offset(
                        x = center.x + radius * sin(rad).toFloat(),
                        y = center.y - radius * cos(rad).toFloat()
                    )
                    drawLine(color, center, end, strokeWidth = widthDp.dp.toPx())
                }
                if (bestHeadingDeg != null) drawNeedle(bestHeadingDeg, CyanAccent, 2f)
                drawNeedle(currentHeadingDeg, TextPrimary, 1.5f)

                // Satellite dots: radius encodes C/N0 (18→4dp … 50→9dp).
                for (p in points) {
                    val (ux, uy) = p.unitXY()
                    val dotRadius = (4f + ((p.cn0DbHz - 18.0).coerceIn(0.0, 32.0) / 32.0 * 5.0)).dp.toPx()
                    val offset = Offset(
                        x = center.x + ux.toFloat() * radius,
                        y = center.y - uy.toFloat() * radius
                    )
                    drawCircle(color = GreenSignal, radius = dotRadius, center = offset)
                    if (p.usedInFix) {
                        drawCircle(
                            color = CyanAccent,
                            radius = dotRadius + 2.dp.toPx(),
                            center = offset,
                            style = Stroke(width = 1.dp.toPx())
                        )
                    }
                }
            }
            // Cardinal letters at the rim (N/E/S/W at 0/90/180/270).
            Text("N", color = TextSecondary, fontSize = 11.sp, fontWeight = FontWeight.Bold,
                modifier = Modifier.align(Alignment.TopCenter))
            Text("S", color = TextSecondary, fontSize = 11.sp, fontWeight = FontWeight.Bold,
                modifier = Modifier.align(Alignment.BottomCenter))
            Text("E", color = TextSecondary, fontSize = 11.sp, fontWeight = FontWeight.Bold,
                modifier = Modifier.align(Alignment.CenterEnd))
            Text("W", color = TextSecondary, fontSize = 11.sp, fontWeight = FontWeight.Bold,
                modifier = Modifier.align(Alignment.CenterStart))

            // Legend toggle icon + overlay dropdown
            Box(modifier = Modifier.align(Alignment.TopEnd)) {
                Surface(
                    color = MutedBg,
                    shape = RoundedCornerShape(6.dp),
                    border = androidx.compose.foundation.BorderStroke(1.dp, CardBorder),
                    modifier = Modifier
                        .size(24.dp)
                        .clickable { showLegend = true }
                        .semantics { contentDescription = "Show compass legend" }
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Text("?", color = CyanAccent, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                    }
                }
                DropdownMenu(
                    expanded = showLegend,
                    onDismissRequest = { showLegend = false },
                    modifier = Modifier.background(CardBg)
                ) {
                    Column(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text("COMPASS LEGEND", color = TextSecondary, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                        LegendRow("— White line", "Current heading", TextPrimary)
                        LegendRow("— Cyan line", "Recommended heading", CyanAccent)
                        LegendRow("● Green dot", "Satellite (size = C/N0)", GreenSignal)
                        LegendRow("○ Cyan ring", "Used in GNSS fix", CyanAccent)
                        LegendRow("◯ Grid rings", "Elevation (0° / 30° / 60° / 90°)", TextSecondary)
                    }
                }
            }
        }
        Spacer(modifier = Modifier.height(8.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = "● ${points.size} sats · ○ $inFixCount in fix",
                color = TextSecondary,
                fontSize = 10.sp
            )
            Text(
                text = "HDG ${currentHeadingDeg.roundToInt()}°" +
                    (bestHeadingDeg?.let { " → BEST ${it.roundToInt()}°" } ?: ""),
                color = if (bestHeadingDeg != null) CyanAccent else TextSecondary,
                fontSize = 10.sp,
                fontWeight = FontWeight.Bold,
                fontFamily = FontFamily.Monospace
            )
        }
    }
}

@Composable
private fun LegendRow(symbol: String, meaning: String, symbolColor: Color) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = symbol,
            color = symbolColor,
            fontSize = 11.sp,
            fontWeight = FontWeight.Bold,
            fontFamily = FontFamily.Monospace
        )
        Text(
            text = meaning,
            color = TextPrimary,
            fontSize = 11.sp
        )
    }
}

// ================= FEATURE INSPECTOR (audit §15.2) =================
@Composable
private fun FeatureInspectorDialog(
    title: String,
    features: List<RidgeModel.FeatureContribution>,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = CardBg,
        title = { Text(title, color = TextPrimary, fontSize = 16.sp, fontWeight = FontWeight.Bold) },
        text = {
            if (features.isEmpty()) {
                Text("Awaiting data...", color = TextSecondary, fontSize = 12.sp)
            } else {
                val maxAbs = features.maxOf { it.absContribution }.coerceAtLeast(0.01)
                Column(
                    modifier = Modifier.heightIn(max = 420.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    // ponytail: scrollable column (not LazyColumn) — ≤36 rows, dialog is small.
                    val scrollState = rememberScrollState()
                    Column(
                        modifier = Modifier.verticalScroll(scrollState),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        for (f in features) {
                            val color = if (f.isPositive) GreenSignal else RedAlert
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = f.name,
                                    color = TextPrimary,
                                    fontSize = 11.sp,
                                    modifier = Modifier.weight(1f)
                                )
                                Box(
                                    modifier = Modifier
                                        .width((36 * (f.absContribution / maxAbs)).dp.coerceIn(2.dp, 36.dp))
                                        .height(8.dp)
                                        .background(color.copy(alpha = 0.55f), RoundedCornerShape(2.dp))
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    text = "${if (f.isPositive) "+" else "-"}${String.format("%.2f", f.absContribution)}",
                                    color = color,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Bold,
                                    fontFamily = FontFamily.Monospace
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("Close", color = CyanAccent)
            }
        }
    )
}
