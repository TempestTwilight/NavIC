package org.isro.gnssoptimizer.ui

import android.app.Application
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.isro.gnssoptimizer.gnss.GnssRepository
import org.isro.gnssoptimizer.pipeline.OptimizerPipeline
import org.isro.gnssoptimizer.pipeline.OptimizerUiState
import org.isro.gnssoptimizer.pipeline.PipelineStatus
import org.isro.gnssoptimizer.sensor.OrientationTracker
import org.isro.gnssoptimizer.shadow.ShadowDiskLogger
import org.isro.gnssoptimizer.shadow.ShadowLogConfig
import org.isro.gnssoptimizer.shadow.LogStorageInfo

class OptimizerViewModel(application: Application) : AndroidViewModel(application) {

    private val gnssRepository = GnssRepository(application)
    private val orientationTracker = OrientationTracker(application)
    private val shadowDiskLogger = ShadowDiskLogger(application)
    private val pipeline = OptimizerPipeline(gnssRepository, shadowDiskLogger)

    private val _uiState = MutableStateFlow(OptimizerUiState())
    val uiState: StateFlow<OptimizerUiState> = _uiState.asStateFlow()
    private val pipelineMutex = Mutex()
    private var watchdogJob: Job? = null

    private val _shadowLogFolderLabel = MutableStateFlow(shadowDiskLogger.getActiveLocationLabel())
    val shadowLogFolderLabel: StateFlow<String> = _shadowLogFolderLabel.asStateFlow()

    private val _shadowLogStorageInfo = MutableStateFlow(LogStorageInfo())
    val shadowLogStorageInfo: StateFlow<LogStorageInfo> = _shadowLogStorageInfo.asStateFlow()

    fun setShadowLogTreeUri(uri: Uri) {
        shadowDiskLogger.setTreeUri(uri)
        _shadowLogFolderLabel.value = shadowDiskLogger.getActiveLocationLabel()
    }

    fun resetShadowLogFolder() {
        shadowDiskLogger.setTreeUri(null)
        _shadowLogFolderLabel.value = shadowDiskLogger.getActiveLocationLabel()
    }

    init {
        orientationTracker.onOrientationChanged = { orient ->
            _uiState.value = _uiState.value.copy(
                azimuthDeg = orient.azimuthDeg,
                pitchDeg = orient.pitchDeg,
                rollDeg = orient.rollDeg,
                displayHeadingDeg = orient.displayHeadingDeg
            )
        }

        gnssRepository.onStatusChanged = { visible, inFix ->
            _uiState.value = _uiState.value.copy(
                satellitesVisible = visible,
                satellitesUsedInFix = inFix,
                statusMessage = if (_uiState.value.status == PipelineStatus.INITIALIZING) {
                    "Tracking $visible satellites ($inFix in fix). Buffering..."
                } else _uiState.value.statusMessage
            )
        }

        gnssRepository.onEpochReceived = { epochObs ->
            viewModelScope.launch(Dispatchers.Default) {
                pipelineMutex.withLock {
                    val orient = orientationTracker.currentOrientation
                    val newState = pipeline.processEpoch(epochObs, orient)
                    _uiState.value = newState
                }
            }
        }
    }

    fun startTracking() {
        orientationTracker.start()
        gnssRepository.start()
        if (!gnssRepository.isGpsProviderEnabled) {
            _uiState.value = _uiState.value.copy(
                status = PipelineStatus.INSUFFICIENT_DATA,
                statusMessage = "Location (GPS) is turned off. Enable Location in system settings."
            )
        } else if (_uiState.value.status == PipelineStatus.PERMISSION_REQUIRED) {
            _uiState.value = _uiState.value.copy(
                status = PipelineStatus.INITIALIZING,
                statusMessage = "Permission granted. Acquiring GNSS signals..."
            )
        }
        watchdogJob?.cancel()
        watchdogJob = viewModelScope.launch(Dispatchers.Default) {
            while (true) {
                delay(1000L)
                if (!gnssRepository.isGpsProviderEnabled) {
                    _uiState.value = _uiState.value.copy(
                        status = PipelineStatus.INSUFFICIENT_DATA,
                        statusMessage = "Location (GPS) is turned off. Enable Location in system settings."
                    )
                } else {
                    pipelineMutex.withLock {
                        val now = System.currentTimeMillis()
                        val last = _uiState.value.lastUpdateEpochMs
                        if (last == 0L || (now - last) >= 1500L) {
                            val newState = pipeline.processEpoch(emptyList(), orientationTracker.currentOrientation, now)
                            _uiState.value = newState
                        }
                    }
                }
                _shadowLogStorageInfo.value = shadowDiskLogger.getStorageInfo()
                _shadowLogFolderLabel.value = shadowDiskLogger.getActiveLocationLabel()
            }
        }
    }

    fun clearShadowLogs() {
        viewModelScope.launch(Dispatchers.IO) {
            shadowDiskLogger.clearLogs()
            _shadowLogStorageInfo.value = shadowDiskLogger.getStorageInfo()
            _shadowLogFolderLabel.value = shadowDiskLogger.getActiveLocationLabel()
        }
    }

    fun stopTracking() {
        watchdogJob?.cancel()
        watchdogJob = null
        gnssRepository.stop()
        orientationTracker.stop()
    }

    fun updateShadowConfig(config: ShadowLogConfig) {
        pipeline.shadowConfig = config
        _uiState.value = _uiState.value.copy(shadowConfig = config)
    }

    /**
     * Zip every CSV in the shadow_logs folder and open the system share sheet
     * (audit §17 P3). Runs off the UI thread; a no-op when nothing was logged.
     */
    fun shareShadowLogs() {
        val app = getApplication<Application>()
        viewModelScope.launch {
            val zipFile = withContext(Dispatchers.IO) { shadowDiskLogger.flushAndZipLogs() }
            if (zipFile == null) return@launch
            val uri = try {
                FileProvider.getUriForFile(
                    app,
                    "${app.packageName}.fileprovider",
                    zipFile
                )
            } catch (e: Exception) {
                return@launch
            }
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "application/zip"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(
                    Intent.EXTRA_SUBJECT,
                    "ISRO GNSS Optimizer shadow logs (${zipFile.name})"
                )
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            app.startActivity(
                Intent.createChooser(intent, "Share shadow logs").apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            )
        }
    }

    fun onPermissionDenied() {
        _uiState.value = _uiState.value.copy(
            status = PipelineStatus.PERMISSION_REQUIRED,
            statusMessage = "Fine Location permission is required to read GNSS satellite signals."
        )
    }

    override fun onCleared() {
        super.onCleared()
        stopTracking()
        shadowDiskLogger.close()
    }
}
