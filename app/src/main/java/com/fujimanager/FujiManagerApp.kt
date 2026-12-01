package com.fujimanager

import android.app.Application
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.SystemClock
import com.fujimanager.diagnostics.SessionLogBuffer
import com.fujimanager.nativeptp.FujiNativeBridge
import com.fujimanager.session.CameraSessionController
import com.fujimanager.session.CameraSessionService
import com.fujimanager.session.SessionState
import com.fujimanager.storage.JpegLocalResizer
import com.fujimanager.storage.MediaStoreSaver
import com.fujimanager.storage.ThumbDiskCache
import com.fujimanager.transport.BleWakeManager
import com.fujimanager.transport.CameraUsbManager
import com.fujimanager.transport.CameraWifiManager
import com.fujimanager.updates.GitHubReleaseUpdateChecker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * Application singleton di FujiManager: possiede il grafo trasporti/sessione
 * e sincronizza `CameraSessionService` con throttling delle notifiche a 600 ms.
 */
class FujiManagerApp : Application() {

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    lateinit var sessionLogBuffer: SessionLogBuffer
        private set

    lateinit var bleWakeManager: BleWakeManager
        private set

    lateinit var wifiManager: CameraWifiManager
        private set

    lateinit var usbManager: CameraUsbManager
        private set

    lateinit var sessionController: CameraSessionController
        private set

    lateinit var thumbDiskCache: ThumbDiskCache
        private set

    lateinit var mediaStoreSaver: MediaStoreSaver
        private set

    lateinit var jpegLocalResizer: JpegLocalResizer
        private set

    lateinit var updateChecker: GitHubReleaseUpdateChecker
        private set

    private var serviceStarted = false
    private var lastTransferNotificationAtMs = 0L

    override fun onCreate() {
        super.onCreate()

        sessionLogBuffer = SessionLogBuffer()
        bleWakeManager = BleWakeManager(this, sessionLogBuffer)
        wifiManager = CameraWifiManager(this, sessionLogBuffer)
        usbManager = CameraUsbManager(this, sessionLogBuffer)
        thumbDiskCache = ThumbDiskCache(this)
        mediaStoreSaver = MediaStoreSaver(this)
        jpegLocalResizer = JpegLocalResizer(this, mediaStoreSaver)
        sessionController = CameraSessionController(
            bleWakeManager = bleWakeManager,
            wifiManager = wifiManager,
            usbManager = usbManager,
            nativeBridge = FujiNativeBridge,
            externalScope = appScope,
            logBuffer = sessionLogBuffer
        )
        updateChecker = GitHubReleaseUpdateChecker(
            logBuffer = sessionLogBuffer,
            isNetworkAvailable = { hasInternetConnectivity() }
        )

        observeSessionForForegroundService()
    }

    private fun observeSessionForForegroundService() {
        appScope.launch {
            sessionController.state.collectLatest { state ->
                when (state) {
                    SessionState.Idle,
                    is SessionState.Error -> {
                        lastTransferNotificationAtMs = 0L
                        if (serviceStarted) {
                            serviceStarted = false
                            CameraSessionService.stop(this@FujiManagerApp)
                        }
                    }

                    SessionState.BleConnecting -> {
                        lastTransferNotificationAtMs = 0L
                        serviceStarted = true
                        CameraSessionService.startOrUpdate(
                            context = this@FujiManagerApp,
                            title = "FujiManager · Wi-Fi",
                            subtitle = "Connessione BLE alla X-T5...",
                            indeterminate = true
                        )
                    }

                    SessionState.BleWifiWake -> {
                        lastTransferNotificationAtMs = 0L
                        serviceStarted = true
                        CameraSessionService.startOrUpdate(
                            context = this@FujiManagerApp,
                            title = "FujiManager · Wi-Fi",
                            subtitle = "Attivazione Wi-Fi fotocamera...",
                            indeterminate = true
                        )
                    }

                    SessionState.WifiJoining -> {
                        lastTransferNotificationAtMs = 0L
                        serviceStarted = true
                        CameraSessionService.startOrUpdate(
                            context = this@FujiManagerApp,
                            title = "FujiManager · Wi-Fi",
                            subtitle = "Accesso alla rete della X-T5...",
                            indeterminate = true
                        )
                    }

                    SessionState.UsbConnecting -> {
                        lastTransferNotificationAtMs = 0L
                        serviceStarted = true
                        CameraSessionService.startOrUpdate(
                            context = this@FujiManagerApp,
                            title = "FujiManager · USB-C",
                            subtitle = "Apertura connessione USB-C OTG...",
                            indeterminate = true
                        )
                    }

                    is SessionState.PtpHandshaking -> {
                        lastTransferNotificationAtMs = 0L
                        serviceStarted = true
                        CameraSessionService.startOrUpdate(
                            context = this@FujiManagerApp,
                            title = "FujiManager · ${state.transport.badgeLabel}",
                            subtitle = "Inizializzazione sessione PTP...",
                            indeterminate = true
                        )
                    }

                    is SessionState.Ready -> {
                        lastTransferNotificationAtMs = 0L
                        serviceStarted = true
                        CameraSessionService.startOrUpdate(
                            context = this@FujiManagerApp,
                            title = "FujiManager · ${state.transport.badgeLabel}",
                            subtitle = "Connessa (${state.objectHandles.size} file)"
                        )
                    }

                    is SessionState.Transferring -> {
                        val now = SystemClock.elapsedRealtime()
                        val isComplete = state.totalBytes > 0L && state.bytesTransferred >= state.totalBytes
                        val shouldNotify = lastTransferNotificationAtMs == 0L ||
                            isComplete ||
                            (now - lastTransferNotificationAtMs) >= TRANSFER_NOTIFY_THROTTLE_MS

                        if (shouldNotify) {
                            lastTransferNotificationAtMs = now
                            serviceStarted = true
                            val (currentKb, maxKb, indeterminate) = if (state.totalBytes > 0L) {
                                Triple(
                                    (state.bytesTransferred / 1024L).toInt().coerceAtLeast(0),
                                    (state.totalBytes / 1024L).toInt().coerceAtLeast(1),
                                    false
                                )
                            } else {
                                Triple(0, 0, true)
                            }
                            CameraSessionService.startOrUpdate(
                                context = this@FujiManagerApp,
                                title = "FujiManager · ${state.transport.badgeLabel}",
                                subtitle = "Trasferimento ${state.filename}",
                                progressCurrent = currentKb,
                                progressMax = maxKb,
                                indeterminate = indeterminate
                            )
                        }
                    }

                    SessionState.Disconnecting -> {
                        lastTransferNotificationAtMs = 0L
                        if (serviceStarted) {
                            CameraSessionService.startOrUpdate(
                                context = this@FujiManagerApp,
                                title = "FujiManager",
                                subtitle = "Disconnessione in corso...",
                                indeterminate = true
                            )
                        }
                    }
                }
            }
        }
    }

    private fun hasInternetConnectivity(): Boolean {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return true
        val net = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(net) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    companion object {
        private const val TRANSFER_NOTIFY_THROTTLE_MS = 600L
    }
}
