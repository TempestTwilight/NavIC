package org.isro.gnssoptimizer.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.*
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.core.content.ContextCompat

enum class AppTab(val label: String) {
    DASHBOARD("Dashboard"),
    SHADOW_LOGGING("Shadow Mode")
}

class MainActivity : ComponentActivity() {

    private val viewModel: OptimizerViewModel by viewModels()

    private val requestPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { permissions ->
        val fineGranted = permissions[Manifest.permission.ACCESS_FINE_LOCATION] == true
        if (fineGranted) {
            viewModel.startTracking()
        } else {
            viewModel.onPermissionDenied()
        }
    }

    private val chooseShadowFolderLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            try {
                contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            } catch (e: SecurityException) {
                // Provider refused a persistable grant; writes will fall back to
                // app storage, but still remember the selection for the label.
                android.util.Log.e("MainActivity", "takePersistableUriPermission failed", e)
            }
            viewModel.setShadowLogTreeUri(uri)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        checkAndRequestPermissions()

        setContent {
            GnssOptimizerTheme {
                val state by viewModel.uiState.collectAsState()
                val folderLabel by viewModel.shadowLogFolderLabel.collectAsState()
                val storageInfo by viewModel.shadowLogStorageInfo.collectAsState()
                var currentTab by remember { mutableStateOf(AppTab.DASHBOARD) }

                Scaffold(
                    modifier = Modifier.fillMaxSize(),
                    containerColor = BgDark,
                    bottomBar = {
                        NavigationBar(
                            containerColor = CardBg,
                            contentColor = Color.White
                        ) {
                            NavigationBarItem(
                                selected = currentTab == AppTab.DASHBOARD,
                                onClick = { currentTab = AppTab.DASHBOARD },
                                label = { Text(AppTab.DASHBOARD.label) },
                                icon = {
                                    // Decorative glyph only; the label carries the meaning.
                                    Text(
                                        text = "📡",
                                        style = MaterialTheme.typography.titleMedium,
                                        modifier = Modifier.clearAndSetSemantics { }
                                    )
                                },
                                colors = NavigationBarItemDefaults.colors(
                                    selectedTextColor = CyanAccent,
                                    unselectedTextColor = TextSecondary,
                                    indicatorColor = CyanAccent.copy(alpha = 0.2f)
                                )
                            )
                            NavigationBarItem(
                                selected = currentTab == AppTab.SHADOW_LOGGING,
                                onClick = { currentTab = AppTab.SHADOW_LOGGING },
                                label = { Text(AppTab.SHADOW_LOGGING.label) },
                                icon = {
                                    Text(
                                        text = "📊",
                                        style = MaterialTheme.typography.titleMedium,
                                        modifier = Modifier.clearAndSetSemantics { }
                                    )
                                },
                                colors = NavigationBarItemDefaults.colors(
                                    selectedTextColor = CyanAccent,
                                    unselectedTextColor = TextSecondary,
                                    indicatorColor = CyanAccent.copy(alpha = 0.2f)
                                )
                            )
                        }
                    }
                ) { innerPadding ->
                    when (currentTab) {
                        AppTab.DASHBOARD -> {
                            OptimizerDashboard(
                                state = state,
                                onGrantPermissionClick = { requestOrOpenLocationSettings() },
                                modifier = Modifier.padding(innerPadding)
                            )
                        }
                        AppTab.SHADOW_LOGGING -> {
                            ShadowLoggingScreen(
                                metrics = state.shadowMetrics,
                                config = state.shadowConfig,
                                onConfigChanged = { newConfig ->
                                    viewModel.updateShadowConfig(newConfig)
                                },
                                onExportClick = { viewModel.shareShadowLogs() },
                                onClearLogsClick = { viewModel.clearShadowLogs() },
                                folderLabel = folderLabel,
                                onChooseFolderClick = { chooseShadowFolderLauncher.launch(null) },
                                onResetFolderClick = { viewModel.resetShadowLogFolder() },
                                storageInfo = storageInfo,
                                modifier = Modifier.padding(innerPadding)
                            )
                        }
                    }
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
    }

    override fun onResume() {
        super.onResume()
        if (hasLocationPermission()) {
            viewModel.startTracking()
        }
    }

    override fun onPause() {
        super.onPause()
        viewModel.stopTracking()
    }

    override fun onStop() {
        super.onStop()
        viewModel.stopTracking()
    }

    private fun requestOrOpenLocationSettings() {
        if (shouldShowRequestPermissionRationale(Manifest.permission.ACCESS_FINE_LOCATION)) {
            requestPermissionLauncher.launch(
                arrayOf(
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION
                )
            )
        } else {
            val intent = Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.fromParts("package", packageName, null)
            )
            startActivity(intent)
        }
    }

    private fun hasLocationPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun checkAndRequestPermissions() {
        if (!hasLocationPermission()) {
            requestPermissionLauncher.launch(
                arrayOf(
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION
                )
            )
        }
    }
}
