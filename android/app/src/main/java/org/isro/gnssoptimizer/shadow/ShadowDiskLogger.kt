package org.isro.gnssoptimizer.shadow

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import org.isro.gnssoptimizer.gnss.SatelliteObservation
import java.io.BufferedWriter
import java.io.File
import java.io.FileWriter
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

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
        data class RawRecord(val obs: SatelliteObservation) : LogEntry
        object Flush : LogEntry
        object Close : LogEntry
    }

    private val entryChannel = Channel<LogEntry>(capacity = 2048)

    private var evalFileWriter: BufferedWriter? = null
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
                    is LogEntry.Flush -> {
                        evalFileWriter?.flush()
                        rawFileWriter?.flush()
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
     * Non-blocking queue of raw satellite observations.
     */
    fun logRawObservations(observations: List<SatelliteObservation>) {
        if (observations.isEmpty()) return
        for (obs in observations) {
            entryChannel.trySend(LogEntry.RawRecord(obs))
        }
    }

    fun flush() {
        entryChannel.trySend(LogEntry.Flush)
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
            rawFileWriter?.flush()
            rawFileWriter?.close()
        } catch (_: Exception) {}
        rawFileWriter = null
    }

    companion object {
        private const val TAG = "ShadowDiskLogger"
    }
}
