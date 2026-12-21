package org.isro.gnssoptimizer.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.isro.gnssoptimizer.shadow.LogStorageInfo
import org.isro.gnssoptimizer.shadow.ShadowEvaluationPair
import org.isro.gnssoptimizer.shadow.ShadowLogConfig
import org.isro.gnssoptimizer.shadow.ShadowMetrics
import java.util.Locale
import kotlin.math.abs

@Composable
fun ShadowLoggingScreen(
    metrics: ShadowMetrics,
    config: ShadowLogConfig,
    onConfigChanged: (ShadowLogConfig) -> Unit,
    onExportClick: () -> Unit = {},
    onClearLogsClick: () -> Unit = {},
    folderLabel: String = "",
    onChooseFolderClick: () -> Unit = {},
    onResetFolderClick: () -> Unit = {},
    storageInfo: LogStorageInfo = LogStorageInfo(),
    modifier: Modifier = Modifier
) {
    var showClearConfirm by remember { mutableStateOf(false) }
    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .background(BgDark)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // ================= HEADER =================
        item {
            ShadowHeaderSection()
        }

        // ================= TOP METRICS CARDS =================
        item {
            ShadowSectionTitle("TEMPORAL MODEL (15s HORIZON EVALUATION)")
        }
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                MetricCard(
                    modifier = Modifier.weight(1f),
                    title = "ROLLING RMSE",
                    value = String.format(Locale.US, "%.2f", metrics.rollingRmseDb),
                    unit = "dB-Hz",
                    subtext = "Persistence: ${String.format(Locale.US, "%.2f", metrics.persistenceRmseDb)} dB"
                )
                MetricCard(
                    modifier = Modifier.weight(1f),
                    title = "ROLLING MAE",
                    value = String.format(Locale.US, "%.2f", metrics.rollingMaeDb),
                    unit = "dB-Hz",
                    subtext = "Mean absolute error"
                )
            }
        }
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                MetricCard(
                    modifier = Modifier.weight(1f),
                    title = "WIN RATE VS PERSIST",
                    value = String.format(Locale.US, "%.1f%%", metrics.mlBeatsPersistencePct),
                    unit = "",
                    valueColor = if (metrics.mlBeatsPersistencePct >= 50.0) GreenSignal else YellowWarning,
                    subtext = "ML err < persistence err"
                )
                MetricCard(
                    modifier = Modifier.weight(1f),
                    title = "REGRET REDUCTION",
                    value = (if (metrics.meanRegretReductionDb >= 0) "+" else "") +
                            String.format(Locale.US, "%.2f", metrics.meanRegretReductionDb),
                    unit = "dB-Hz",
                    valueColor = if (metrics.meanRegretReductionDb >= 0) GreenSignal else RedAlert,
                    subtext = "Baseline target: +0.16 dB"
                )
            }
        }
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                MetricCard(
                    modifier = Modifier.weight(1f),
                    title = "EVALUATED PAIRS",
                    value = "${metrics.totalEvaluatedPairs}",
                    unit = "pairs",
                    subtext = "Completed ground-truth matches"
                )
                MetricCard(
                    modifier = Modifier.weight(1f),
                    title = "PENDING QUEUE",
                    value = "${metrics.pendingQueueSize}",
                    unit = "signals",
                    subtext = "Awaiting 15s horizon"
                )
            }
        }

        // ================= ORIENTATION MODEL METRICS =================
        item {
            ShadowSectionTitle("ORIENTATION MODEL DIRECTIVITY (0s LAG)")
        }
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                MetricCard(
                    modifier = Modifier.weight(1f),
                    title = "DIRECTIVITY RMSE",
                    value = String.format(Locale.US, "%.2f", metrics.directivityRmseDb),
                    unit = "dB",
                    subtext = "Instantaneous gain error"
                )
                MetricCard(
                    modifier = Modifier.weight(1f),
                    title = "DIRECTIVITY MAE",
                    value = String.format(Locale.US, "%.2f", metrics.directivityMaeDb),
                    unit = "dB",
                    subtext = "Samples: ${metrics.directivityPairsCount}"
                )
            }
        }

        item {
            ShadowSectionTitle("TURN RECOMMENDATION COMPLIANCE")
        }
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                MetricCard(
                    modifier = Modifier.weight(1f),
                    title = "TURNS COMPLIED",
                    value = "${metrics.turnsCompliedCount} / ${metrics.turnsRecommendedCount}",
                    unit = "turns",
                    subtext = "Within 10s rotation window"
                )
                MetricCard(
                    modifier = Modifier.weight(1f),
                    title = "REALIZED GAIN",
                    value = (if (metrics.meanRealizedTurnGainDb >= 0) "+" else "") +
                            String.format(Locale.US, "%.2f", metrics.meanRealizedTurnGainDb),
                    unit = "dB-Hz",
                    valueColor = if (metrics.meanRealizedTurnGainDb >= 0) GreenSignal else RedAlert,
                    subtext = "Pred: ${String.format(Locale.US, "%.2f", metrics.meanPredictedTurnGainDb)} dB"
                )
            }
        }

        // ================= CONTROLS / TOGGLES =================
        item {
            ShadowSectionTitle("LOGGING & EVALUATION CONTROLS")
        }
        item {
            ControlsSection(
                config = config,
                onConfigChanged = onConfigChanged,
                folderLabel = folderLabel,
                onChooseFolderClick = onChooseFolderClick,
                onResetFolderClick = onResetFolderClick
            )
        }
        item {
            ExportLogsButton(
                onExportClick = onExportClick,
                onClearLogsClick = { showClearConfirm = true }
            )
        }

        // ================= STORAGE INDICATOR =================
        item {
            ShadowSectionTitle("DATA STORAGE")
        }
        item {
            StorageInfoCard(storageInfo = storageInfo, config = config)
        }

        // ================= REAL-TIME FEED =================
        item {
            ShadowSectionTitle("REAL-TIME PREDICTION FEED (LAST ${metrics.recentPairs.size})")
        }

        if (metrics.recentPairs.isEmpty()) {
            item {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    color = CardBg,
                    shape = RoundedCornerShape(8.dp),
                    border = androidx.compose.foundation.BorderStroke(1.dp, CardBorder)
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(24.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = if (config.isEvaluationActive) {
                                "Waiting for horizon window (15s) to match ground truth..."
                            } else {
                                "Shadow evaluation is currently paused."
                            },
                            color = TextSecondary,
                            fontSize = 12.sp,
                            fontFamily = FontFamily.Monospace
                        )
                    }
                }
            }
        } else {
            items(metrics.recentPairs) { pair ->
                RealtimePairItem(pair = pair)
            }
        }
    }

    if (showClearConfirm) {
        AlertDialog(
            onDismissRequest = { showClearConfirm = false },
            containerColor = CardBg,
            title = { Text("Delete all shadow CSV logs?", color = TextPrimary) },
            text = {
                Text(
                    "This deletes all logged CSV and ZIP files in app storage and the selected folder.",
                    color = TextSecondary,
                    fontSize = 13.sp
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showClearConfirm = false
                        onClearLogsClick()
                    }
                ) {
                    Text("Delete", color = RedAlert, fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { showClearConfirm = false }) {
                    Text("Cancel", color = TextSecondary)
                }
            }
        )
    }
}

@Composable
private fun ShadowHeaderSection() {
    Column {
        Text(
            text = "SHADOW TELEMETRY",
            color = TextPrimary,
            fontSize = 18.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = 1.2.sp
        )
        Text(
            text = "Real-time horizon matching & self-supervised dataset",
            color = TextSecondary,
            fontSize = 12.sp
        )
    }
}

@Composable
private fun ShadowSectionTitle(title: String) {
    Text(
        text = title,
        color = TextSecondary,
        fontSize = 10.sp,
        fontWeight = FontWeight.Bold,
        letterSpacing = 0.8.sp,
        modifier = Modifier.padding(top = 4.dp, bottom = 2.dp)
    )
}

@Composable
private fun MetricCard(
    modifier: Modifier = Modifier,
    title: String,
    value: String,
    unit: String,
    subtext: String,
    valueColor: Color = TextPrimary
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
                text = title,
                color = TextSecondary,
                fontSize = 10.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 0.8.sp
            )
            Spacer(modifier = Modifier.height(4.dp))
            Row(verticalAlignment = Alignment.Bottom) {
                Text(
                    text = value,
                    color = valueColor,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace
                )
                if (unit.isNotEmpty()) {
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(
                        text = unit,
                        color = TextSecondary,
                        fontSize = 11.sp,
                        modifier = Modifier.padding(bottom = 2.dp)
                    )
                }
            }
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = subtext,
                color = TextSecondary.copy(alpha = 0.8f),
                fontSize = 10.sp
            )
        }
    }
}

@Composable
private fun ControlsSection(
    config: ShadowLogConfig,
    onConfigChanged: (ShadowLogConfig) -> Unit,
    folderLabel: String,
    onChooseFolderClick: () -> Unit,
    onResetFolderClick: () -> Unit
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = CardBg,
        shape = RoundedCornerShape(8.dp),
        border = androidx.compose.foundation.BorderStroke(1.dp, CardBorder)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                text = "LOG FOLDER",
                color = TextSecondary,
                fontSize = 10.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 0.8.sp
            )
            Text(
                text = folderLabel,
                color = TextPrimary,
                fontSize = 12.sp,
                fontFamily = FontFamily.Monospace,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedButton(
                    onClick = onChooseFolderClick,
                    modifier = Modifier.weight(1f),
                    colors = ButtonDefaults.outlinedButtonColors(
                        contentColor = CyanAccent,
                        containerColor = CyanAccent.copy(alpha = 0.08f)
                    ),
                    border = androidx.compose.foundation.BorderStroke(1.dp, CyanAccent.copy(alpha = 0.5f)),
                    shape = RoundedCornerShape(8.dp)
                ) {
                    Text("Choose Folder", fontWeight = FontWeight.Bold, fontSize = 12.sp)
                }
                OutlinedButton(
                    onClick = onResetFolderClick,
                    modifier = Modifier.weight(1f),
                    colors = ButtonDefaults.outlinedButtonColors(
                        contentColor = TextSecondary,
                        containerColor = MutedBg
                    ),
                    border = androidx.compose.foundation.BorderStroke(1.dp, CardBorder),
                    shape = RoundedCornerShape(8.dp)
                ) {
                    Text("Reset", fontWeight = FontWeight.Bold, fontSize = 12.sp)
                }
            }
            HorizontalDivider(color = CardBorder.copy(alpha = 0.5f), thickness = 0.5.dp)
            ControlToggleRow(
                title = "Shadow Evaluation Active",
                description = "Match predictions at t+15s against ground truth",
                checked = config.isEvaluationActive,
                onCheckedChange = { onConfigChanged(config.copy(isEvaluationActive = it)) }
            )
            HorizontalDivider(color = CardBorder.copy(alpha = 0.5f), thickness = 0.5.dp)
            ControlToggleRow(
                title = "CSV Logging to Disk",
                description = "Export paired self-supervised dataset rows",
                checked = config.isCsvLoggingEnabled,
                onCheckedChange = { onConfigChanged(config.copy(isCsvLoggingEnabled = it)) }
            )
            HorizontalDivider(color = CardBorder.copy(alpha = 0.5f), thickness = 0.5.dp)
            ControlToggleRow(
                title = "Raw GNSS Logging",
                description = "Record full raw GNSS measurements for offline training",
                checked = config.isRawGnssLoggingEnabled,
                onCheckedChange = { onConfigChanged(config.copy(isRawGnssLoggingEnabled = it)) }
            )
        }
    }
}

@Composable
private fun ControlToggleRow(
    title: String,
    description: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(end = 12.dp)
        ) {
            Text(
                text = title,
                color = TextPrimary,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold
            )
            Text(
                text = description,
                color = TextSecondary,
                fontSize = 11.sp
            )
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(
                checkedThumbColor = Color.Black,
                checkedTrackColor = CyanAccent,
                uncheckedThumbColor = TextSecondary,
                uncheckedTrackColor = MutedBg
            )
        )
    }
}

@Composable
private fun RealtimePairItem(pair: ShadowEvaluationPair) {
    val absError = abs(pair.errorDb)
    val (badgeBg, badgeText, statusLabel) = when {
        absError < 1.5 -> Triple(GreenSignal.copy(alpha = 0.15f), GreenSignal, "ACCURATE")
        absError < 3.0 -> Triple(YellowWarning.copy(alpha = 0.15f), YellowWarning, "MODERATE")
        else -> Triple(RedAlert.copy(alpha = 0.15f), RedAlert, "FADE MISSED")
    }

    val constName = getConstellationName(pair.signalKey.constellationType)
    val satLabel = "$constName PRN ${pair.signalKey.svid}"

    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = CardBg,
        shape = RoundedCornerShape(8.dp),
        border = androidx.compose.foundation.BorderStroke(1.dp, CardBorder)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = satLabel,
                    color = TextPrimary,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace
                )
                Surface(
                    color = badgeBg,
                    shape = RoundedCornerShape(4.dp)
                ) {
                    Text(
                        text = "$statusLabel: ${if (pair.errorDb >= 0) "+" else ""}${String.format(Locale.US, "%.1f", pair.errorDb)} dB",
                        color = badgeText,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                    )
                }
            }

            Spacer(modifier = Modifier.height(8.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                ValueColumn(
                    label = "INITIAL",
                    value = String.format(Locale.US, "%.1f", pair.initialCn0)
                )
                ValueColumn(
                    label = "PREDICTED",
                    value = String.format(Locale.US, "%.1f", pair.predictedCn0),
                    valueColor = CyanAccent
                )
                ValueColumn(
                    label = "ACTUAL",
                    value = String.format(Locale.US, "%.1f", pair.actualCn0)
                )
                ValueColumn(
                    label = "PERSIST ERR",
                    value = "${if (pair.persistenceErrorDb >= 0) "+" else ""}${String.format(Locale.US, "%.1f", pair.persistenceErrorDb)}",
                    valueColor = TextSecondary
                )
            }
        }
    }
}

@Composable
private fun ValueColumn(
    label: String,
    value: String,
    valueColor: Color = TextPrimary
) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            text = label,
            color = TextSecondary,
            fontSize = 9.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = 0.5.sp
        )
        Spacer(modifier = Modifier.height(2.dp))
        Text(
            text = value,
            color = valueColor,
            fontSize = 13.sp,
            fontWeight = FontWeight.Bold,
            fontFamily = FontFamily.Monospace
        )
    }
}

// ================= STORAGE INDICATOR =================
@Composable
private fun StorageInfoCard(storageInfo: LogStorageInfo, config: ShadowLogConfig) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = CardBg,
        shape = RoundedCornerShape(8.dp),
        border = androidx.compose.foundation.BorderStroke(1.dp, CardBorder)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = "TOTAL ROWS",
                    color = TextSecondary,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 0.8.sp
                )
                Text(
                    text = "DISK: ${String.format(Locale.US, "%.1f KB", storageInfo.sizeKb)}",
                    color = TextSecondary,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace
                )
            }
            Text(
                text = "${storageInfo.totalRows}",
                color = TextPrimary,
                fontSize = 20.sp,
                fontWeight = FontWeight.Bold,
                fontFamily = FontFamily.Monospace
            )
            Spacer(modifier = Modifier.height(2.dp))
            StorageRow("Eval pairs", storageInfo.evalRowCount)
            StorageRow("Directivity", storageInfo.dirRowCount)
            StorageRow("Turn records", storageInfo.turnRowCount)
            if (config.isRawGnssLoggingEnabled) {
                StorageRow("Raw GNSS", storageInfo.rawRowCount)
            }
        }
    }
}

@Composable
private fun StorageRow(label: String, count: Long) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(
            text = label,
            color = TextSecondary,
            fontSize = 11.sp
        )
        Text(
            text = "$count",
            color = TextPrimary,
            fontSize = 11.sp,
            fontFamily = FontFamily.Monospace
        )
    }
}

private fun getConstellationName(type: Int): String {
    return when (type) {
        1 -> "GPS"
        2 -> "SBAS"
        3 -> "GLONASS"
        4 -> "QZSS"
        5 -> "BeiDou"
        6 -> "Galileo"
        7 -> "NavIC"
        else -> "SAT"
    }
}

// ================= CSV EXPORT (audit §17 P3) =================
@Composable
private fun ExportLogsButton(
    onExportClick: () -> Unit,
    onClearLogsClick: () -> Unit = {}
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = CardBg,
        shape = RoundedCornerShape(8.dp),
        border = androidx.compose.foundation.BorderStroke(1.dp, CardBorder)
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text(
                text = "EXPORT LOGS",
                color = TextSecondary,
                fontSize = 10.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 0.8.sp
            )
            Text(
                text = "Zip every shadow CSV on disk and share it, or clear saved logs.",
                color = TextSecondary,
                fontSize = 11.sp
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedButton(
                    onClick = onExportClick,
                    modifier = Modifier.weight(1f),
                    colors = ButtonDefaults.outlinedButtonColors(
                        contentColor = CyanAccent,
                        containerColor = CyanAccent.copy(alpha = 0.08f)
                    ),
                    border = androidx.compose.foundation.BorderStroke(1.dp, CyanAccent.copy(alpha = 0.5f)),
                    shape = RoundedCornerShape(8.dp)
                ) {
                    Text("Share (.zip)", fontWeight = FontWeight.Bold, fontSize = 13.sp)
                }
                OutlinedButton(
                    onClick = onClearLogsClick,
                    modifier = Modifier.weight(1f),
                    colors = ButtonDefaults.outlinedButtonColors(
                        contentColor = RedAlert,
                        containerColor = RedAlert.copy(alpha = 0.08f)
                    ),
                    border = androidx.compose.foundation.BorderStroke(1.dp, RedAlert.copy(alpha = 0.5f)),
                    shape = RoundedCornerShape(8.dp)
                ) {
                    Text("Clear logs", fontWeight = FontWeight.Bold, fontSize = 13.sp)
                }
            }
        }
    }
}
