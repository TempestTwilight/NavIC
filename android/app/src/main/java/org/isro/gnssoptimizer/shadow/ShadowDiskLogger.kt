package org.isro.gnssoptimizer.shadow

import android.content.ContentResolver
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import org.isro.gnssoptimizer.gnss.SatelliteObservation
import org.isro.gnssoptimizer.sensor.OrientationData
import java.io.BufferedWriter
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.FileWriter
import java.io.IOException
import java.io.InputStream
import java.io.OutputStreamWriter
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
 * Log files are stored in a user-selected folder via Android SAF (when configured) or
 * in context.getExternalFilesDir("shadow_logs") (default fallback).
 */
class ShadowDiskLogger(
    private val context: Context,
    private val scope: CoroutineScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
) {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    @Volatile var treeUri: Uri? = null
        private set
    @Volatile var isUsingFallbackStorage: Boolean = false
        private set

    private sealed interface LogEntry {
        data class EvalRecord(val pair: ShadowEvaluationPair) : LogEntry
        data class DirectivityRecord(val pair: OrientationDirectivityPair) : LogEntry
        data class TurnRecord(val record: TurnRecommendationRecord) : LogEntry
        data class RawRecord(val obs: SatelliteObservation, val orient: OrientationData?) : LogEntry
        object Close : LogEntry
        class FlushAndAwait(val callback: (Unit) -> Unit) : LogEntry
    }

    private val entryChannel = Channel<LogEntry>(capacity = 2048)

    private var evalFileWriter: BufferedWriter? = null
    private var dirFileWriter: BufferedWriter? = null
    private var turnFileWriter: BufferedWriter? = null
    private var rawFileWriter: BufferedWriter? = null
    private var currentSessionDateStr: String = ""

    @Volatile private var evalRowCount: Long = 0L
    @Volatile private var dirRowCount: Long = 0L
    @Volatile private var turnRowCount: Long = 0L
    @Volatile private var rawRowCount: Long = 0L

    private val dateFormat = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)

    init {
        loadTreeUri()
        scope.launch {
            consumeEntries()
        }
    }

    private fun loadTreeUri() {
        val stored = prefs.getString(KEY_TREE_URI, null)
        treeUri = stored?.let { Uri.parse(it) }
    }

    fun setTreeUri(uri: Uri?) {
        treeUri = uri
        isUsingFallbackStorage = false
        prefs.edit().apply {
            if (uri != null) putString(KEY_TREE_URI, uri.toString()) else remove(KEY_TREE_URI)
        }.apply()
        // Close writers on the consumer thread so an in-flight write never races
        // close(); the next record then opens in the new folder.
        if (!entryChannel.trySend(LogEntry.FlushAndAwait { closeWritersInternal() }).isSuccess) {
            closeWritersInternal()
        }
        evalRowCount = 0L
        dirRowCount = 0L
        turnRowCount = 0L
        rawRowCount = 0L
    }

    fun getActiveLocationLabel(): String {
        val uri = treeUri ?: return DEFAULT_LOCATION_LABEL
        val base = queryDisplayName(uri) ?: uri.lastPathSegment ?: DEFAULT_LOCATION_LABEL
        return formatLocationLabel(base, isUsingFallbackStorage)
    }

    fun getStorageInfo(): LogStorageInfo {
        val size = getTotalLogSizeBytes()
        return LogStorageInfo(
            evalRowCount = evalRowCount,
            dirRowCount = dirRowCount,
            turnRowCount = turnRowCount,
            rawRowCount = rawRowCount,
            totalSizeBytes = size
        )
    }

    private fun getTotalLogSizeBytes(): Long {
        val uri = treeUri
        if (uri != null) {
            return try {
                val childDocsUri = DocumentsContract.buildChildDocumentsUriUsingTree(
                    uri, DocumentsContract.getTreeDocumentId(uri)
                )
                val cursor = context.contentResolver.query(
                    childDocsUri,
                    arrayOf(DocumentsContract.Document.COLUMN_SIZE),
                    null, null, null
                )
                var total = 0L
                cursor?.use {
                    val sizeCol = it.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
                    while (it.moveToNext()) {
                        if (sizeCol >= 0) total += it.getLong(sizeCol)
                    }
                }
                total
            } catch (e: Exception) {
                getLocalLogSizeBytes()
            }
        }
        return getLocalLogSizeBytes()
    }

    private fun getLocalLogSizeBytes(): Long {
        return getLogsDir().listFiles()
            ?.filter { it.isFile && it.name.endsWith(".csv") }
            ?.sumOf { it.length() } ?: 0L
    }

    private fun getLogsDir(): File {
        val dir = context.getExternalFilesDir("shadow_logs") ?: File(context.filesDir, "shadow_logs")
        if (!dir.exists()) {
            dir.mkdirs()
        }
        return dir
    }

    private fun openWriterForCsv(fileName: String, header: String): BufferedWriter? {
        val uri = treeUri
        return if (uri != null) {
            val writer = openSafCsvWriter(uri, fileName, header)
            if (writer != null) {
                isUsingFallbackStorage = false
                writer
            } else {
                isUsingFallbackStorage = true
                openLocalCsvWriter(fileName, header)
            }
        } else {
            isUsingFallbackStorage = false
            openLocalCsvWriter(fileName, header)
        }
    }

    private fun openLocalCsvWriter(fileName: String, header: String): BufferedWriter? {
        val file = File(getLogsDir(), fileName)
        val isNew = !file.exists() || file.length() == 0L
        val writer = BufferedWriter(FileWriter(file, true))
        if (isNew) {
            writer.write(header)
            writer.flush()
        }
        return writer
    }

    private fun openSafCsvWriter(parentTreeUri: Uri, fileName: String, header: String): BufferedWriter? {
        return try {
            val treeDocId = DocumentsContract.getTreeDocumentId(parentTreeUri)
            val parentDocUri = DocumentsContract.buildDocumentUriUsingTree(parentTreeUri, treeDocId)
            val childDocsUri = DocumentsContract.buildChildDocumentsUriUsingTree(parentTreeUri, treeDocId)
            val existingDocId = findExistingDocumentId(context.contentResolver, childDocsUri, fileName)
            val docUri = if (existingDocId != null) {
                DocumentsContract.buildDocumentUriUsingTree(parentTreeUri, existingDocId)
            } else {
                val newDocUri = DocumentsContract.createDocument(
                    context.contentResolver,
                    parentDocUri,
                    "text/csv",
                    fileName
                ) ?: return null
                newDocUri
            }

            val existingSize = queryDocumentSize(context.contentResolver, docUri)
            val outStream = context.contentResolver.openOutputStream(docUri, "wa")
                ?: return null
            val writer = BufferedWriter(OutputStreamWriter(outStream, Charsets.UTF_8))
            // Header only for a file we just created or one confirmed empty; an
            // unknown size (-1) on an existing document must not duplicate it.
            if (existingDocId == null || existingSize == 0L) {
                writer.write(header)
                writer.flush()
            }
            writer
        } catch (e: SecurityException) {
            Log.e(TAG, "SecurityException opening SAF CSV writer for $fileName", e)
            null
        } catch (e: IOException) {
            Log.e(TAG, "IOException opening SAF CSV writer for $fileName", e)
            null
        } catch (e: Exception) {
            Log.e(TAG, "Exception opening SAF CSV writer for $fileName", e)
            null
        }
    }

    private fun findExistingDocumentId(resolver: ContentResolver, parentDocsUri: Uri, displayName: String): String? {
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME
        )
        val cursor: Cursor? = resolver.query(parentDocsUri, projection, null, null, null)
        cursor?.use {
            val idCol = it.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val nameCol = it.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            while (it.moveToNext()) {
                if (it.getString(nameCol) == displayName) {
                    return it.getString(idCol)
                }
            }
        }
        return null
    }

    private fun queryDocumentSize(resolver: ContentResolver, docUri: Uri): Long {
        return try {
            resolver.openFileDescriptor(docUri, "r")?.use { it.statSize } ?: -1L
        } catch (e: Exception) {
            -1L
        }
    }

    private fun queryDisplayName(uri: Uri): String? {
        val resolver = context.contentResolver
        try {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (nameIndex >= 0) {
                        return cursor.getString(nameIndex)
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to query display name for $uri", e)
        }
        return null
    }

    private fun ensureEvalWriter(): BufferedWriter? {
        if (evalFileWriter != null) return evalFileWriter
        try {
            if (currentSessionDateStr.isEmpty()) {
                currentSessionDateStr = dateFormat.format(Date())
            }
            val writer = openWriterForCsv(
                "shadow_eval_${currentSessionDateStr}.csv",
                "timestamp_ms,svid,constellation,initial_cn0,pred_cn0,actual_cn0,error_db,persist_error_db\n"
            )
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
            val writer = openWriterForCsv(
                "shadow_orientation_dir_${currentSessionDateStr}.csv",
                "timestamp_ms,svid,constellation,heading,pred_rel_gain,actual_rel_gain,error_db\n"
            )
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
            val writer = openWriterForCsv(
                "shadow_orientation_turns_${currentSessionDateStr}.csv",
                "timestamp_ms,target_heading,predicted_gain_db,initial_mean_cn0,final_heading,realized_gain_db,duration_ms,status\n"
            )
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
            val writer = openWriterForCsv(
                "gnss_raw_${currentSessionDateStr}.csv",
                RAW_CSV_HEADER
            )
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
                        writer.write(
                            "${p.evaluatedTimestampMs},${p.signalKey.svid},${p.signalKey.constellationType}," +
                            "${String.format(Locale.US, "%.2f", p.initialCn0)}," +
                            "${String.format(Locale.US, "%.2f", p.predictedCn0)}," +
                            "${String.format(Locale.US, "%.2f", p.actualCn0)}," +
                            "${String.format(Locale.US, "%.2f", p.errorDb)}," +
                            "${String.format(Locale.US, "%.2f", p.persistenceErrorDb)}\n"
                        )
                        evalRowCount++
                    }
                    is LogEntry.DirectivityRecord -> {
                        val writer = ensureDirWriter() ?: continue
                        val d = entry.pair
                        writer.write(
                            "${d.timestampMs},${d.svid},${d.constellation}," +
                            "${String.format(Locale.US, "%.1f", d.headingDeg)}," +
                            "${String.format(Locale.US, "%.2f", d.predictedRelGainDb)}," +
                            "${String.format(Locale.US, "%.2f", d.actualRelGainDb)}," +
                            "${String.format(Locale.US, "%.2f", d.errorDb)}\n"
                        )
                        dirRowCount++
                    }
                    is LogEntry.TurnRecord -> {
                        val writer = ensureTurnWriter() ?: continue
                        val t = entry.record
                        writer.write(
                            "${t.timestampMs}," +
                            "${String.format(Locale.US, "%.1f", t.targetHeadingDeg)}," +
                            "${String.format(Locale.US, "%.2f", t.predictedGainDb)}," +
                            "${String.format(Locale.US, "%.2f", t.initialMeanCn0)}," +
                            "${String.format(Locale.US, "%.1f", t.finalHeadingDeg)}," +
                            "${String.format(Locale.US, "%.2f", t.realizedGainDb)}," +
                            "${t.durationMs},${t.status.name}\n"
                        )
                        turnRowCount++
                    }
                    is LogEntry.RawRecord -> {
                        val writer = ensureRawWriter() ?: continue
                        writer.write(formatRawCsvRow(entry.obs, entry.orient))
                        rawRowCount++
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
     * Non-blocking queue of raw satellite observations with optional orientation data.
     */
    fun logRawObservations(observations: List<SatelliteObservation>, orientation: OrientationData? = null) {
        if (observations.isEmpty()) return
        for (obs in observations) {
            entryChannel.trySend(LogEntry.RawRecord(obs, orientation))
        }
    }

    /**
     * Flush every writer, then zip all CSVs in the active log folder into one archive in
     * [getLogsDir] (`getExternalFilesDir("shadow_logs")`) and return it (null when nothing has been logged yet).
     * Call off the UI thread: the zip work is plain IO.
     */
    suspend fun flushAndZipLogs(): File? {
        // Channel order guarantees all queued records land on disk before the flush.
        // Use send() (not trySend) so a full channel back-pressures instead of hanging.
        val flushed = runCatching {
            kotlinx.coroutines.CompletableDeferred<Unit>().also { deferred ->
                entryChannel.send(LogEntry.FlushAndAwait { deferred.complete(Unit) })
                deferred.await()
            }
        }.isSuccess
        if (!flushed) {
            Log.w(TAG, "Log channel closed before flushAndZipLogs completed")
        }

        var csvs: List<Pair<String, InputStream>> = emptyList()
        val activeTree = treeUri
        if (activeTree != null) {
            csvs = try {
                listSafCsvStreams(context.contentResolver, activeTree)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to list CSVs in SAF tree, falling back to app storage", e)
                emptyList()
            }
        }
        if (csvs.isEmpty()) {
            // Local fallback: permission loss or an empty SAF folder still shares
            // whatever CSVs exist in app storage.
            val dir = getLogsDir()
            csvs = dir.listFiles { f -> f.isFile && f.name.endsWith(".csv") && f.length() > 0L }
                ?.sortedBy { it.name }
                ?.map { Pair(it.name, FileInputStream(it)) }
                ?: return null
        }

        if (csvs.isEmpty()) return null

        val stamp = dateFormat.format(Date())
        val zipFile = File(getLogsDir(), "shadow_logs_$stamp.zip")

        try {
            ZipOutputStream(FileOutputStream(zipFile)).use { zip ->
                for ((name, stream) in csvs) {
                    stream.use { input ->
                        zip.putNextEntry(ZipEntry(name))
                        input.copyTo(zip)
                        zip.closeEntry()
                    }
                }
            }
        } catch (e: IOException) {
            Log.e(TAG, "Failed to create shadow logs zip archive", e)
            csvs.forEach { (_, s) -> runCatching { s.close() } }
            return null
        } catch (e: Exception) {
            Log.e(TAG, "Unexpected error creating shadow logs zip archive", e)
            csvs.forEach { (_, s) -> runCatching { s.close() } }
            return null
        }
        return zipFile
    }

    /**
     * Close active writers, reset session counters/date, and delete all shadow CSV/ZIP files
     * inside the consumer coroutine so no in-flight write can race file deletion.
     */
    suspend fun clearLogs(): Int {
        val deleted = kotlinx.coroutines.CompletableDeferred<Int>()
        val sent = runCatching {
            entryChannel.send(LogEntry.FlushAndAwait {
                closeWritersInternal()
                currentSessionDateStr = ""
                evalRowCount = 0L
                dirRowCount = 0L
                turnRowCount = 0L
                rawRowCount = 0L

                var count = deleteLocalLogFiles(getLogsDir())
                val activeTree = treeUri
                if (activeTree != null) {
                    count += deleteSafCsvFiles(context.contentResolver, activeTree)
                }
                deleted.complete(count)
            })
        }.isSuccess
        return if (sent) deleted.await() else 0
    }

    private fun deleteSafCsvFiles(resolver: ContentResolver, treeUri: Uri): Int {
        var count = 0
        try {
            val childDocsUri = DocumentsContract.buildChildDocumentsUriUsingTree(
                treeUri,
                DocumentsContract.getTreeDocumentId(treeUri)
            )
            val projection = arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME
            )
            val toDelete = ArrayList<Uri>()
            resolver.query(childDocsUri, projection, null, null, null)?.use { cursor ->
                val idCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val nameCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                while (cursor.moveToNext()) {
                    val name = cursor.getString(nameCol)
                    if (name != null && name.endsWith(".csv")) {
                        toDelete.add(
                            DocumentsContract.buildDocumentUriUsingTree(
                                treeUri,
                                cursor.getString(idCol)
                            )
                        )
                    }
                }
            }
            for (docUri in toDelete) {
                try {
                    if (DocumentsContract.deleteDocument(resolver, docUri)) count++
                } catch (e: SecurityException) {
                    Log.e(TAG, "SecurityException deleting SAF doc $docUri", e)
                } catch (e: Exception) {
                    Log.e(TAG, "Failed deleting SAF doc $docUri", e)
                }
            }
        } catch (e: SecurityException) {
            Log.e(TAG, "SecurityException listing SAF tree for clearLogs", e)
        } catch (e: Exception) {
            Log.e(TAG, "Failed clearing SAF logs", e)
        }
        return count
    }

    private fun listSafCsvStreams(resolver: ContentResolver, treeUri: Uri): List<Pair<String, InputStream>> {
        val childDocsUri = DocumentsContract.buildChildDocumentsUriUsingTree(
            treeUri,
            DocumentsContract.getTreeDocumentId(treeUri)
        )

        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_SIZE
        )

        // Pass 1: collect matching document URIs (no streams open yet, so a
        // mid-query failure cannot leak descriptors).
        val docs = ArrayList<Pair<String, Uri>>()
        val cursor: Cursor? = resolver.query(childDocsUri, projection, null, null, null)
        cursor?.use {
            val idCol = it.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val nameCol = it.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            val sizeCol = it.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
            while (it.moveToNext()) {
                val docId = it.getString(idCol)
                val name = it.getString(nameCol)
                val size = if (sizeCol >= 0) it.getLong(sizeCol) else 0L
                if (name != null && name.endsWith(".csv") && size > 0L) {
                    docs.add(Pair(name, DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)))
                }
            }
        }

        // Pass 2: open one stream per document; a single failure skips that file.
        val result = ArrayList<Pair<String, InputStream>>(docs.size)
        for ((name, docUri) in docs.sortedBy { it.first }) {
            val inStream = try {
                resolver.openInputStream(docUri)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to open $name from SAF tree", e)
                null
            } ?: continue
            result.add(Pair(name, inStream))
        }
        return result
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
        private const val PREFS_NAME = "shadow_log_prefs"
        private const val KEY_TREE_URI = "tree_uri"
        private const val DEFAULT_LOCATION_LABEL = "App storage (shadow_logs)"

        val RAW_CSV_HEADER: String =
            "timestamp_ms,constellation,svid,freq_hz,cn0,baseband_cn0,azimuth,elevation,used_in_fix,pitch_deg,roll_deg,yaw_deg,multipath_indicator,agc_db,state,has_almanac,has_ephemeris,signal_count\n"

        fun formatLocationLabel(baseLabel: String, usingFallback: Boolean): String =
            if (usingFallback) "$baseLabel (fallback: app storage)" else baseLabel

        fun deleteLocalLogFiles(dir: File): Int {
            val files = dir.listFiles { f ->
                f.isFile && (f.name.endsWith(".csv") || f.name.endsWith(".zip"))
            } ?: return 0
            var count = 0
            for (f in files) {
                if (f.delete()) count++
            }
            return count
        }

        fun formatRawCsvRow(obs: SatelliteObservation, orient: OrientationData?): String {
            val pitch = orient?.pitchDeg ?: 0.0
            val roll = orient?.rollDeg ?: 0.0
            val yaw = orient?.azimuthDeg ?: 0.0
            val multipath = obs.multipathIndicator
            val agcStr = obs.agcDb?.let { String.format(Locale.US, "%.2f", it) } ?: ""

            return String.format(
                Locale.US,
                "%d,%d,%d,%d,%.2f,%.2f,%.1f,%.1f,%d,%.1f,%.1f,%.1f,%d,%s,%d,%d,%d,%d\n",
                obs.timestampMs,
                obs.signalKey.constellationType,
                obs.signalKey.svid,
                obs.signalKey.carrierFrequencyHz,
                obs.cn0DbHz,
                obs.basebandCn0DbHz,
                obs.azimuthDegrees,
                obs.elevationDegrees,
                if (obs.usedInFix) 1 else 0,
                pitch,
                roll,
                yaw,
                multipath,
                agcStr,
                obs.state,
                if (obs.hasAlmanac) 1 else 0,
                if (obs.hasEphemeris) 1 else 0,
                obs.signalCount
            )
        }
    }
}
