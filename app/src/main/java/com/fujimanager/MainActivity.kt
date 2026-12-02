package com.fujimanager

import android.Manifest
import android.animation.ObjectAnimator
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.view.View
import android.view.ViewTreeObserver
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.core.animation.doOnEnd
import androidx.core.content.ContextCompat
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.fujimanager.storage.CameraProfileStore
import com.fujimanager.transport.CameraPreferredMode
import com.fujimanager.transport.CameraProfile
import com.fujimanager.transport.FujifilmModelMatcher
import com.fujimanager.transport.TransportMode
import com.fujimanager.ui.BondedBluetoothCamera
import com.fujimanager.ui.CameraPickerScreen
import com.fujimanager.ui.GalleryScreen
import com.fujimanager.ui.GalleryViewModel
import com.fujimanager.ui.theme.FujiManagerTheme
import com.fujimanager.updates.AppUpdateDownloader
import kotlinx.coroutines.delay
import java.util.Locale

class MainActivity : ComponentActivity() {

    private val viewModel: GalleryViewModel by viewModels {
        GalleryViewModel.provideFactory(application as FujiManagerApp)
    }

    private var isSplashFinished by mutableStateOf(true)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        val isColdStart = savedInstanceState == null
        isSplashFinished = !isColdStart
        if (isColdStart) {
            splashScreen.setOnExitAnimationListener { splashScreenView ->
                splashScreenView.remove()
            }
        }

        val app = application as FujiManagerApp
        val profileStore = rememberProfileStore(this)

        setContent {
            FujiManagerTheme {
                val uiState by viewModel.uiState.collectAsStateWithLifecycle()
                var hasBlePerms by remember { mutableStateOf(hasBluetoothPermissions(this)) }
                var bondedCameras by remember { mutableStateOf(emptyList<BondedBluetoothCamera>()) }
                var savedWifiDirectProfiles by remember { mutableStateOf(emptyList<CameraProfile>()) }
                var showCameraPicker by remember { mutableStateOf(false) }

                val permissionLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.RequestMultiplePermissions()
                ) {
                    hasBlePerms = hasBluetoothPermissions(this)
                    val bonded = if (hasBlePerms) loadBondedCameras(this) else emptyList()
                    bondedCameras = bonded
                    savedWifiDirectProfiles = loadWifiDirectProfiles(profileStore)
                    autoSelectCamera(profileStore, bonded, viewModel)
                }

                val refreshState = {
                    app.usbManager.refreshAttachedCamera()
                    hasBlePerms = hasBluetoothPermissions(this)
                    val bonded = if (hasBlePerms) loadBondedCameras(this) else emptyList()
                    bondedCameras = bonded
                    savedWifiDirectProfiles = loadWifiDirectProfiles(profileStore)
                    autoSelectCamera(profileStore, bonded, viewModel)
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

                var runtimePermissionsRequested by rememberSaveable { mutableStateOf(false) }

                LaunchedEffect(Unit) {
                    viewModel.checkForAppUpdates(ignoredTag = getIgnoredUpdateTag(this@MainActivity))
                    if (!isSplashFinished) {
                        delay(SPLASH_DURATION_MS)
                        isSplashFinished = true
                    }
                }

                LaunchedEffect(isSplashFinished) {
                    if (isSplashFinished && !runtimePermissionsRequested) {
                        runtimePermissionsRequested = true
                        // Richiede subito eventuali permessi runtime mancanti solo dopo lo splash e se nessuna camera USB è collegata
                        if (app.usbManager.attachedCamera.value == null && !hasAllRuntimePermissions(this@MainActivity)) {
                            permissionLauncher.launch(requiredRuntimePermissions())
                        }
                    }
                }

                // Se una fotocamera USB-C è collegata o già in sessione USB,
                // la GalleryScreen ha precedenza immediata anche senza permessi Bluetooth.
                val usbActiveOrAttached = uiState.attachedUsbCamera != null ||
                    uiState.activeTransport is TransportMode.UsbOtg

                if (showCameraPicker && !usbActiveOrAttached) {
                    BackHandler {
                        showCameraPicker = false
                    }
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
                            val saved = savePreferredBleCamera(profileStore, selected)
                            viewModel.updateActiveCameraProfile(saved)
                            showCameraPicker = false
                        },
                        onUseUsbInstead = { showCameraPicker = false },
                        onBack = { showCameraPicker = false },
                        savedWifiDirectProfiles = savedWifiDirectProfiles,
                        selectedProfileId = uiState.activeProfile?.cameraId,
                        onSelectWifiDirectProfile = { profile ->
                            profileStore.setActiveProfile(profile.cameraId)
                            viewModel.updateActiveCameraProfile(profile)
                            showCameraPicker = false
                        },
                        onConnectWifiDirect = { ssid, passphrase, isHidden ->
                            val directProfile = CameraProfile(
                                cameraId = CameraProfile.idForWifiDirect(ssid),
                                displayName = ssid,
                                lastWifiSsid = ssid,
                                lastWifiPassphrase = passphrase,
                                lastWifiHidden = isHidden,
                                preferredMode = CameraPreferredMode.WIFI_DIRECT
                            )
                            profileStore.upsertProfile(directProfile, setActive = true)
                            savedWifiDirectProfiles = loadWifiDirectProfiles(profileStore)
                            viewModel.updateActiveCameraProfile(directProfile)
                            showCameraPicker = false
                            viewModel.connectWifiDirect(ssid, passphrase, isHidden)
                        }
                    )
                } else {
                    GalleryScreen(
                        uiState = uiState,
                        thumbnails = viewModel.thumbnails,
                        hasWirelessReady = hasBlePerms,
                        onConnectUsb = { viewModel.connectUsb() },
                        onConnectWifi = { viewModel.connectConfiguredWireless() },
                        onConfigureWireless = { showCameraPicker = true },
                        onDisconnect = { viewModel.disconnect() },
                        onSelectFilter = { viewModel.setFilter(it) },
                        onToggleSortOrder = { viewModel.toggleSortOrder() },
                        onSwitchCardSlot = { viewModel.switchCardSlot(it) },
                        onToggleSelection = { viewModel.toggleSelection(it) },
                        onClearSelection = { viewModel.clearSelection() },
                        onSelectQualityMode = { viewModel.setJpegQualityMode(it) },
                        onDownloadSelected = { viewModel.downloadSelected() },
                        onCancelBatch = { viewModel.cancelBatchDownload() },
                        onDismissSummary = { viewModel.dismissBatchSummary() },
                        onVisibleRangeChanged = { first, last ->
                            viewModel.onVisibleRangeChanged(first, last)
                        },
                        logEntriesFlow = app.sessionLogBuffer.entries,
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
                        onDismissUpdateStatus = { viewModel.dismissUpdateStatusMessage() },
                        batchProgressFlow = viewModel.batchProgress
                    )
                }

                AnimatedVisibility(
                    visible = !isSplashFinished,
                    exit = fadeOut(animationSpec = tween(durationMillis = SPLASH_EXIT_FADE_MS.toInt()))
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(Color(0xFF202020)),
                        contentAlignment = Alignment.Center
                    ) {
                        Image(
                            painter = painterResource(id = R.drawable.ic_splash_logo),
                            contentDescription = "FujiManager",
                            contentScale = ContentScale.Fit,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 20.dp)
                                .aspectRatio(1f)
                        )
                    }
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
        private const val PREFS_NAME = CameraProfileStore.PREFS_NAME
        private const val KEY_IGNORED_UPDATE_TAG = "ignored_update_tag"

        private fun rememberProfileStore(context: Context): CameraProfileStore {
            return CameraProfileStore(context)
        }

        private fun loadWifiDirectProfiles(store: CameraProfileStore): List<CameraProfile> {
            return store.loadProfiles().filter { it.preferredMode == CameraPreferredMode.WIFI_DIRECT }
        }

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
                    BondedBluetoothCamera(
                        name = name,
                        address = device.address,
                        isRecommendedFuji = FujifilmModelMatcher.isFujifilmCameraName(name)
                    )
                }
                .sortedWith(
                    compareByDescending<BondedBluetoothCamera> { it.isRecommendedFuji }
                        .thenBy { it.name.lowercase(Locale.ROOT) }
                )
        }

        private fun savePreferredBleCamera(
            store: CameraProfileStore,
            camera: BondedBluetoothCamera
        ): CameraProfile {
            val profile = CameraProfile(
                cameraId = CameraProfile.idForMac(camera.address),
                displayName = camera.name,
                macAddress = camera.address,
                preferredMode = CameraPreferredMode.WIFI_BLE
            )
            store.upsertProfile(profile, setActive = true)
            return store.getActiveProfile() ?: profile
        }

        private fun autoSelectCamera(
            store: CameraProfileStore,
            bonded: List<BondedBluetoothCamera>,
            viewModel: GalleryViewModel
        ) {
            val active = store.getActiveProfile()
            if (active?.preferredMode == CameraPreferredMode.WIFI_DIRECT &&
                !active.lastWifiSsid.isNullOrBlank()
            ) {
                viewModel.updateActiveCameraProfile(active)
                return
            }

            val matchedActiveBle = active?.macAddress?.let { mac ->
                bonded.firstOrNull { it.address.equals(mac, ignoreCase = true) }
            }
            if (matchedActiveBle != null) {
                viewModel.updateActiveCameraProfile(active)
                return
            }

            val recommended = bonded.firstOrNull { it.isRecommendedFuji }
            if (recommended != null && active == null) {
                val saved = savePreferredBleCamera(store, recommended)
                viewModel.updateActiveCameraProfile(saved)
                return
            }

            if (active != null) {
                viewModel.updateActiveCameraProfile(active)
            }
        }

        private const val SPLASH_DURATION_MS = 750L
        private const val SPLASH_EXIT_FADE_MS = 150L
    }
}
