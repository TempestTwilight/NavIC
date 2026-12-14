package org.isro.gnssoptimizer.shadow

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import org.isro.gnssoptimizer.gnss.SatelliteObservation
import java.io.BufferedWriter
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.FileWriter
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine

/**
 * Thread-safe, non-blocking asynchronous disk logger for shadow evaluation pairs and raw GNSS data.
 *
 * Log files are stored in context.getExternalFilesDir("shadow_logs").
 */
class ShadowDiskLogger(
    private val context: Context,
    private val scope: CoroutineScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
) {
    private sealed interface LogEntry {
        data class EvalRecord(val pair: ShadowEvaluationPair) : LogEntry
        data class DirectivityRecord(val pair: OrientationDirectivityPair) : LogEntry
        data class TurnRecord(val record: TurnRecommendationRecord) : LogEntry
        data class RawRecord(val obs: SatelliteObservation) : LogEntry
        object Close : LogEntry
        class FlushAndAwait(val callback: (Unit) -> Unit) : LogEntry
    }

    private val entryChannel = Channel<LogEntry>(capacity = 2048)

    private var evalFileWriter: BufferedWriter? = null
    private var dirFileWriter: BufferedWriter? = null
    private var turnFileWriter: BufferedWriter? = null
    private var rawFileWriter: BufferedWriter? = null
    private var currentSessionDateStr: String = ""

    private val dateFormat = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)

    init {
        scope.launch {
            consumeEntries()
        }
    }

    private fun getLogsDir(): File {
        val dir = context.getExternalFilesDir("shadow_logs") ?: File(context.filesDir, "shadow_logs")
        if (!dir.exists()) {
            dir.mkdirs()
        }
        return dir
    }

    private fun ensureEvalWriter(): BufferedWriter? {
        if (evalFileWriter != null) return evalFileWriter
        try {
            if (currentSessionDateStr.isEmpty()) {
                currentSessionDateStr = dateFormat.format(Date())
            }
            val file = File(getLogsDir(), "shadow_eval_${currentSessionDateStr}.csv")
            val isNew = !file.exists() || file.length() == 0L
            val writer = BufferedWriter(FileWriter(file, true))
            if (isNew) {
                writer.write("timestamp_ms,svid,constellation,initial_cn0,pred_cn0,actual_cn0,error_db,persist_error_db\n")
                writer.flush()
            }
            evalFileWriter = writer
            return writer
        } catch (e: Exception) {
            Log.e(TAG, "Failed to initialize eval CSV writer", e)
            return null
        }
    }

    private fun ensureDirWriter(): BufferedWriter? {
        if (dirFileWriter != null) return dirFileWriter
        try {
            if (currentSessionDateStr.isEmpty()) {
                currentSessionDateStr = dateFormat.format(Date())
            }
            val file = File(getLogsDir(), "shadow_orientation_dir_${currentSessionDateStr}.csv")
            val isNew = !file.exists() || file.length() == 0L
            val writer = BufferedWriter(FileWriter(file, true))
            if (isNew) {
                writer.write("timestamp_ms,svid,constellation,heading,pred_rel_gain,actual_rel_gain,error_db\n")
                writer.flush()
            }
            dirFileWriter = writer
            return writer
        } catch (e: Exception) {
            Log.e(TAG, "Failed to initialize orientation directivity CSV writer", e)
            return null
        }
    }

    private fun ensureTurnWriter(): BufferedWriter? {
        if (turnFileWriter != null) return turnFileWriter
        try {
            if (currentSessionDateStr.isEmpty()) {
                currentSessionDateStr = dateFormat.format(Date())
            }
            val file = File(getLogsDir(), "shadow_orientation_turns_${currentSessionDateStr}.csv")
            val isNew = !file.exists() || file.length() == 0L
            val writer = BufferedWriter(FileWriter(file, true))
            if (isNew) {
                writer.write("timestamp_ms,target_heading,predicted_gain_db,initial_mean_cn0,final_heading,realized_gain_db,duration_ms,status\n")
                writer.flush()
            }
            turnFileWriter = writer
            return writer
        } catch (e: Exception) {
            Log.e(TAG, "Failed to initialize orientation turns CSV writer", e)
            return null
        }
    }

    private fun ensureRawWriter(): BufferedWriter? {
        if (rawFileWriter != null) return rawFileWriter
        try {
            if (currentSessionDateStr.isEmpty()) {
                currentSessionDateStr = dateFormat.format(Date())
            }
            val file = File(getLogsDir(), "gnss_raw_${currentSessionDateStr}.csv")
            val isNew = !file.exists() || file.length() == 0L
            val writer = BufferedWriter(FileWriter(file, true))
            if (isNew) {
                writer.write("timestamp_ms,constellation,svid,freq_hz,cn0,baseband_cn0,azimuth,elevation,used_in_fix\n")
                writer.flush()
            }
            rawFileWriter = writer
            return writer
        } catch (e: Exception) {
            Log.e(TAG, "Failed to initialize raw CSV writer", e)
            return null
        }
    }

    private suspend fun consumeEntries() {
        for (entry in entryChannel) {
            try {
                when (entry) {
                    is LogEntry.EvalRecord -> {
                        val writer = ensureEvalWriter() ?: continue
                        val p = entry.pair
                        // format: timestamp_ms,svid,constellation,initial_cn0,pred_cn0,actual_cn0,error_db,persist_error_db
                        writer.write(
                            "${p.evaluatedTimestampMs},${p.signalKey.svid},${p.signalKey.constellationType}," +
                            "${String.format(Locale.US, "%.2f", p.initialCn0)}," +
                            "${String.format(Locale.US, "%.2f", p.predictedCn0)}," +
                            "${String.format(Locale.US, "%.2f", p.actualCn0)}," +
                            "${String.format(Locale.US, "%.2f", p.errorDb)}," +
                            "${String.format(Locale.US, "%.2f", p.persistenceErrorDb)}\n"
                        )
                    }
                    is LogEntry.DirectivityRecord -> {
                        val writer = ensureDirWriter() ?: continue
                        val d = entry.pair
                        // format: timestamp_ms,svid,constellation,heading,pred_rel_gain,actual_rel_gain,error_db
                        writer.write(
                            "${d.timestampMs},${d.svid},${d.constellation}," +
                            "${String.format(Locale.US, "%.1f", d.headingDeg)}," +
                            "${String.format(Locale.US, "%.2f", d.predictedRelGainDb)}," +
                            "${String.format(Locale.US, "%.2f", d.actualRelGainDb)}," +
                            "${String.format(Locale.US, "%.2f", d.errorDb)}\n"
                        )
                    }
                    is LogEntry.TurnRecord -> {
                        val writer = ensureTurnWriter() ?: continue
                        val t = entry.record
                        // format: timestamp_ms,target_heading,predicted_gain_db,initial_mean_cn0,final_heading,realized_gain_db,duration_ms,status
                        writer.write(
                            "${t.timestampMs}," +
                            "${String.format(Locale.US, "%.1f", t.targetHeadingDeg)}," +
                            "${String.format(Locale.US, "%.2f", t.predictedGainDb)}," +
                            "${String.format(Locale.US, "%.2f", t.initialMeanCn0)}," +
                            "${String.format(Locale.US, "%.1f", t.finalHeadingDeg)}," +
                            "${String.format(Locale.US, "%.2f", t.realizedGainDb)}," +
                            "${t.durationMs},${t.status.name}\n"
                        )
                    }
                    is LogEntry.RawRecord -> {
                        val writer = ensureRawWriter() ?: continue
                        val o = entry.obs
                        writer.write(
                            "${o.timestampMs},${o.signalKey.constellationType},${o.signalKey.svid},${o.signalKey.carrierFrequencyHz}," +
                            "${String.format(Locale.US, "%.2f", o.cn0DbHz)}," +
                            "${String.format(Locale.US, "%.2f", o.basebandCn0DbHz)}," +
                            "${String.format(Locale.US, "%.1f", o.azimuthDegrees)}," +
                            "${String.format(Locale.US, "%.1f", o.elevationDegrees)}," +
                            "${if (o.usedInFix) 1 else 0}\n"
                        )
                    }
                    is LogEntry.FlushAndAwait -> {
                        evalFileWriter?.flush()
                        dirFileWriter?.flush()
                        turnFileWriter?.flush()
                        rawFileWriter?.flush()
                        entry.callback(Unit)
                    }
                    is LogEntry.Close -> {
                        closeWritersInternal()
                        break
                    }
                }
            } catch (e: IOException) {
                Log.e(TAG, "Error writing shadow log entry", e)
            }
        }
    }

    /**
     * Non-blocking queue of evaluation pairs.
     */
    fun logEvaluationPairs(pairs: List<ShadowEvaluationPair>) {
        if (pairs.isEmpty()) return
        for (pair in pairs) {
            entryChannel.trySend(LogEntry.EvalRecord(pair))
        }
    }

    /**
     * Non-blocking queue of single evaluation pair.
     */
    fun logEvaluationPair(pair: ShadowEvaluationPair) {
        entryChannel.trySend(LogEntry.EvalRecord(pair))
    }

    /**
     * Non-blocking queue of orientation directivity pairs.
     */
    fun logOrientationDirectivityPairs(pairs: List<OrientationDirectivityPair>) {
        if (pairs.isEmpty()) return
        for (pair in pairs) {
            entryChannel.trySend(LogEntry.DirectivityRecord(pair))
        }
    }

    /**
     * Non-blocking queue of orientation turn recommendation records.
     */
    fun logTurnRecord(record: TurnRecommendationRecord) {
        entryChannel.trySend(LogEntry.TurnRecord(record))
    }

    /**
     * Non-blocking queue of raw satellite observations.
     */
    fun logRawObservations(observations: List<SatelliteObservation>) {
        if (observations.isEmpty()) return
        for (obs in observations) {
            entryChannel.trySend(LogEntry.RawRecord(obs))
        }
    }

    /**
     * Flush every writer, then zip all CSVs in shadow_logs/ into one archive in the
     * same folder and return it (null when nothing has been logged yet, audit §17 P3).
     * Call off the UI thread: the zip work is plain IO.
     */
    suspend fun flushAndZipLogs(): File? {
        // Channel order guarantees all queued records land on disk before the flush.
        suspendCoroutine<Unit> { cont ->
            entryChannel.trySend(LogEntry.FlushAndAwait { cont.resume(Unit) })
        }
        val dir = getLogsDir()
        val csvs = dir.listFiles { f -> f.isFile && f.name.endsWith(".csv") && f.length() > 0L }
            ?.sortedBy { it.name }
            ?: return null
        if (csvs.isEmpty()) return null
        val stamp = dateFormat.format(Date())
        val zipFile = File(dir, "shadow_logs_$stamp.zip")
        ZipOutputStream(FileOutputStream(zipFile)).use { zip ->
            for (csv in csvs) {
                zip.putNextEntry(ZipEntry(csv.name))
                FileInputStream(csv).use { input -> input.copyTo(zip) }
                zip.closeEntry()
            }
        }
        return zipFile
    }

    fun close() {
        entryChannel.trySend(LogEntry.Close)
        entryChannel.close()
        // Wait or cancel scope if required
    }

    private fun closeWritersInternal() {
        try {
            evalFileWriter?.flush()
            evalFileWriter?.close()
        } catch (_: Exception) {}
        evalFileWriter = null

        try {
            dirFileWriter?.flush()
            dirFileWriter?.close()
        } catch (_: Exception) {}
        dirFileWriter = null

        try {
            turnFileWriter?.flush()
            turnFileWriter?.close()
        } catch (_: Exception) {}
        turnFileWriter = null

        try {
            rawFileWriter?.flush()
            rawFileWriter?.close()
        } catch (_: Exception) {}
        rawFileWriter = null
    }

    companion object {
        private const val TAG = "ShadowDiskLogger"
    }
}
