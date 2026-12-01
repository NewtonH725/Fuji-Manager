package com.fujimanager

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.fujimanager.diagnostics.SessionLogEntry
import com.fujimanager.transport.TransportMode
import com.fujimanager.ui.BondedBluetoothCamera
import com.fujimanager.ui.CameraPickerScreen
import com.fujimanager.ui.GalleryScreen
import com.fujimanager.ui.GalleryViewModel
import com.fujimanager.ui.theme.FujiManagerTheme
import com.fujimanager.updates.AppUpdateDownloader
import java.util.Locale

class MainActivity : ComponentActivity() {

    private val viewModel: GalleryViewModel by viewModels {
        GalleryViewModel.provideFactory(application as FujiManagerApp)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        val app = application as FujiManagerApp
        app.usbManager.refreshAttachedCamera()

        setContent {
            FujiManagerTheme {
                val uiState by viewModel.uiState.collectAsStateWithLifecycle()
                val debugLogs: List<SessionLogEntry> by if (BuildConfig.DEBUG) {
                    app.sessionLogBuffer.entries.collectAsStateWithLifecycle()
                } else {
                    remember { mutableStateOf(emptyList()) }
                }
                var hasBlePerms by remember { mutableStateOf(hasBluetoothPermissions(this)) }
                var bondedCameras by remember { mutableStateOf(emptyList<BondedBluetoothCamera>()) }
                var showCameraPicker by remember { mutableStateOf(false) }

                val permissionLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.RequestMultiplePermissions()
                ) {
                    hasBlePerms = hasBluetoothPermissions(this)
                    if (hasBlePerms) {
                        val list = loadBondedCameras(this)
                        bondedCameras = list
                        autoSelectCamera(this, list, viewModel)
                    }
                }

                val refreshState = {
                    app.usbManager.refreshAttachedCamera()
                    hasBlePerms = hasBluetoothPermissions(this)
                    if (hasBlePerms) {
                        val list = loadBondedCameras(this)
                        bondedCameras = list
                        autoSelectCamera(this, list, viewModel)
                    } else {
                        bondedCameras = emptyList()
                    }
                }

                val lifecycleOwner = LocalLifecycleOwner.current
                DisposableEffect(lifecycleOwner) {
                    val observer = LifecycleEventObserver { _, event ->
                        if (event == Lifecycle.Event.ON_RESUME) {
                            refreshState()
                        }
                    }
                    lifecycleOwner.lifecycle.addObserver(observer)
                    onDispose {
                        lifecycleOwner.lifecycle.removeObserver(observer)
                    }
                }

                LaunchedEffect(Unit) {
                    refreshState()
                    viewModel.checkForAppUpdates(ignoredTag = getIgnoredUpdateTag(this@MainActivity))
                    // Richiede subito eventuali permessi runtime mancanti solo se nessuna X-T5 USB è collegata
                    if (app.usbManager.attachedCamera.value == null && !hasAllRuntimePermissions(this@MainActivity)) {
                        permissionLauncher.launch(requiredRuntimePermissions())
                    }
                }

                // Se una fotocamera USB-C è collegata o già in sessione USB,
                // la GalleryScreen ha precedenza immediata anche senza permessi Bluetooth.
                val usbActiveOrAttached = uiState.attachedUsbCamera != null ||
                    uiState.activeTransport is TransportMode.UsbOtg

                if (showCameraPicker && !usbActiveOrAttached) {
                    CameraPickerScreen(
                        bondedCameras = bondedCameras,
                        selectedMacAddress = uiState.bondedCameraMac,
                        hasBluetoothPermissions = hasBlePerms,
                        attachedUsbCamera = uiState.attachedUsbCamera,
                        onRequestPermissions = {
                            permissionLauncher.launch(requiredRuntimePermissions())
                        },
                        onOpenBluetoothSettings = {
                            startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
                        },
                        onRefreshBonded = refreshState,
                        onSelectCamera = { selected ->
                            savePreferredCamera(this, selected)
                            viewModel.updateBondedCamera(selected.name, selected.address)
                            showCameraPicker = false
                        },
                        onUseUsbInstead = { showCameraPicker = false },
                        onBack = { showCameraPicker = false }
                    )
                } else {
                    GalleryScreen(
                        uiState = uiState,
                        thumbnails = viewModel.thumbnails,
                        hasWirelessReady = hasBlePerms,
                        onConnectUsb = { viewModel.connectUsb() },
                        onConnectWifi = { viewModel.connectWifi() },
                        onConfigureWireless = { showCameraPicker = true },
                        onDisconnect = { viewModel.disconnect() },
                        onSelectFilter = { viewModel.setFilter(it) },
                        onToggleSelection = { viewModel.toggleSelection(it) },
                        onClearSelection = { viewModel.clearSelection() },
                        onSelectQualityMode = { viewModel.setJpegQualityMode(it) },
                        onDownloadSelected = { viewModel.downloadSelected() },
                        onCancelBatch = { viewModel.cancelBatchDownload() },
                        onDismissSummary = { viewModel.dismissBatchSummary() },
                        onVisibleRangeChanged = { first, last ->
                            viewModel.onVisibleRangeChanged(first, last)
                        },
                        debugLogEntries = debugLogs,
                        onClearDebugLogs = { app.sessionLogBuffer.clear() },
                        onDownloadUpdate = { update ->
                            val enqueued = AppUpdateDownloader.startDownload(this@MainActivity, update)
                            viewModel.onUpdateDownloadEnqueued(enqueued, update.apkAssetName)
                        },
                        onOpenUpdatePage = { update ->
                            AppUpdateDownloader.openReleasePage(this@MainActivity, update)
                        },
                        onIgnoreUpdateVersion = { update ->
                            saveIgnoredUpdateTag(this@MainActivity, update.tagName)
                            viewModel.dismissAvailableUpdate()
                        },
                        onDismissUpdate = { viewModel.dismissAvailableUpdate() },
                        onDismissUpdateStatus = { viewModel.dismissUpdateStatusMessage() }
                    )
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        (application as FujiManagerApp).usbManager.refreshAttachedCamera()
    }

    companion object {
        private const val PREFS_NAME = "fujimanager_prefs"
        private const val KEY_CAMERA_MAC = "bonded_camera_mac"
        private const val KEY_CAMERA_NAME = "bonded_camera_name"
        private const val KEY_IGNORED_UPDATE_TAG = "ignored_update_tag"

        private fun getIgnoredUpdateTag(context: Context): String? {
            return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString(KEY_IGNORED_UPDATE_TAG, null)
        }

        private fun saveIgnoredUpdateTag(context: Context, tagName: String) {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_IGNORED_UPDATE_TAG, tagName)
                .apply()
        }

        private fun requiredRuntimePermissions(): Array<String> = buildList {
            add(Manifest.permission.BLUETOOTH_CONNECT)
            add(Manifest.permission.BLUETOOTH_SCAN)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }.toTypedArray()

        private fun hasBluetoothPermissions(context: Context): Boolean {
            val connectOk = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.BLUETOOTH_CONNECT
            ) == PackageManager.PERMISSION_GRANTED
            val scanOk = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.BLUETOOTH_SCAN
            ) == PackageManager.PERMISSION_GRANTED
            return connectOk && scanOk
        }

        private fun hasAllRuntimePermissions(context: Context): Boolean {
            if (!hasBluetoothPermissions(context)) return false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                return ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.POST_NOTIFICATIONS
                ) == PackageManager.PERMISSION_GRANTED
            }
            return true
        }

        @SuppressLint("MissingPermission")
        private fun loadBondedCameras(context: Context): List<BondedBluetoothCamera> {
            if (!hasBluetoothPermissions(context)) return emptyList()
            val btManager = context.getSystemService(BluetoothManager::class.java) ?: return emptyList()
            val adapter = btManager.adapter ?: return emptyList()
            return adapter.bondedDevices
                .orEmpty()
                .map { device ->
                    val name = device.name?.takeIf { it.isNotBlank() } ?: "Dispositivo Bluetooth"
                    val upper = name.uppercase(Locale.ROOT)
                    val isFuji = upper.contains("X-T5") ||
                        upper.contains("XT5") ||
                        upper.contains("FUJIFILM")
                    BondedBluetoothCamera(
                        name = name,
                        address = device.address,
                        isRecommendedFuji = isFuji
                    )
                }
                .sortedWith(
                    compareByDescending<BondedBluetoothCamera> { it.isRecommendedFuji }
                        .thenBy { it.name.lowercase(Locale.ROOT) }
                )
        }

        private fun savePreferredCamera(context: Context, camera: BondedBluetoothCamera) {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_CAMERA_MAC, camera.address)
                .putString(KEY_CAMERA_NAME, camera.name)
                .apply()
        }

        private fun autoSelectCamera(
            context: Context,
            bonded: List<BondedBluetoothCamera>,
            viewModel: GalleryViewModel
        ) {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val savedMac = prefs.getString(KEY_CAMERA_MAC, null)
            val matchedSaved = savedMac?.let { mac ->
                bonded.firstOrNull { it.address.equals(mac, ignoreCase = true) }
            }
            val selected = matchedSaved ?: bonded.firstOrNull { it.isRecommendedFuji }
            if (selected != null) {
                if (matchedSaved == null) {
                    savePreferredCamera(context, selected)
                }
                viewModel.updateBondedCamera(selected.name, selected.address)
            } else if (savedMac != null) {
                viewModel.updateBondedCamera(prefs.getString(KEY_CAMERA_NAME, null), savedMac)
            }
        }
    }
}
