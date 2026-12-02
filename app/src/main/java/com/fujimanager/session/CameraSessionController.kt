package com.fujimanager.session

import android.util.Log
import com.fujimanager.diagnostics.SessionLogBuffer
import com.fujimanager.nativeptp.FujiNativeBridge
import com.fujimanager.nativeptp.NativeObjectInfo
import com.fujimanager.nativeptp.NativePtpBridge
import com.fujimanager.transport.BleProtocolVariant
import com.fujimanager.transport.BleWakeGateway
import com.fujimanager.transport.CameraCapabilities
import com.fujimanager.transport.TransportMode
import com.fujimanager.transport.UsbCameraGateway
import com.fujimanager.transport.WifiApGateway
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicInteger

/**
 * Controller centrale della sessione fotocamera Fujifilm X-T5.
 *
 * - Serializza tutte le invocazioni JNI verso `libfuji` su un singolo dispatcher
 *   dedicato (`Dispatchers.IO.limitedParallelism(1)`).
 * - Unifica trasporto Wireless (`TransportMode.WifiBle`) e Cavo (`TransportMode.UsbOtg`).
 * - Applica coda a 2 priorità: `HIGH` (`downloadObject`) sospende immediatamente
 *   `LOW` (`fetchObjectInfo` / `fetchThumb`).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CameraSessionController(
    private val bleWakeManager: BleWakeGateway,
    private val wifiManager: WifiApGateway,
    private val usbManager: UsbCameraGateway,
    private val nativeBridge: NativePtpBridge = FujiNativeBridge,
    private val externalScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val ptpDispatcher: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1),
    private val wifiSettlingDelayMs: Long = DEFAULT_WIFI_SETTLING_DELAY_MS,
    private val wifiConnectRetryDelayMs: Long = DEFAULT_WIFI_CONNECT_RETRY_DELAY_MS,
    private val maxWifiConnectAttempts: Int = DEFAULT_MAX_WIFI_CONNECT_ATTEMPTS,
    private val logBuffer: SessionLogBuffer? = null
) {
    private val _state = MutableStateFlow<SessionState>(SessionState.Idle)
    val state: StateFlow<SessionState> = _state.asStateFlow()

    private val sessionMutex = Mutex()
    private val activeTransferCount = AtomicInteger(0)

    val isTransferActive: Boolean
        get() = activeTransferCount.get() > 0

    @Volatile
    private var sessionPtr: Long = 0L

    @Volatile
    private var activeTransport: TransportMode? = null

    @Volatile
    private var readyObjectHandles: List<Int> = emptyList()

    @Volatile
    private var currentWifiResizeEnabled: Boolean? = null

    @Volatile
    private var transferCancelledFlag: Boolean = false

    @Volatile
    private var transportDetachedFlag: Boolean = false

    @Volatile
    private var currentCapabilities: CameraCapabilities = CameraCapabilities()

    val capabilities: CameraCapabilities
        get() = currentCapabilities

    @Volatile
    private var connectedCameraModelName: String? = null

    val cameraModelName: String?
        get() = connectedCameraModelName

    // Preallocato e riutilizzato esclusivamente dentro ptpDispatcher
    private val chunkBuffer = ByteArray(NativePtpBridge.PARTIAL_OBJECT_CHUNK_SIZE)

    suspend fun connectWifi(
        cameraMacAddress: String,
        resizeForMobile: Boolean = true
    ) {
        sessionMutex.withLock {
            if (sessionPtr != 0L || activeTransport != null) {
                teardownLocked(SessionState.Idle)
            }

            val mode = TransportMode.WifiBle(cameraMacAddress = cameraMacAddress)
            activeTransport = mode
            transportDetachedFlag = false
            transferCancelledFlag = false
            currentCapabilities = CameraCapabilities()
            connectedCameraModelName = null

            try {
                transitionTo(SessionState.BleConnecting)
                val creds = bleWakeManager.wakeCameraWifi(cameraMacAddress) {
                    transitionTo(SessionState.BleWifiWake)
                }

                currentCapabilities = CameraCapabilities(
                    supportsCameraSideResize = true,
                    bleVariant = creds.detectedVariant
                )

                transitionTo(SessionState.WifiJoining)
                val wifiSession = wifiManager.joinCameraAp(
                    ssid = creds.ssid,
                    passphrase = creds.passphrase,
                    bssid = creds.bssid,
                    isHidden = creds.isHidden,
                    onNetworkLost = ::handleUnexpectedTransportDisconnect
                )

                val handles = completeWifiPtpSetup(
                    mode = mode,
                    netHandle = wifiSession.networkHandle,
                    resizeForMobile = resizeForMobile
                )

                readyObjectHandles = handles
                emitReadyState(mode, handles)
            } catch (ce: CancellationException) {
                teardownLocked(SessionState.Idle)
                throw ce
            } catch (t: Throwable) {
                Log.e(TAG, "Wi-Fi connection failed", t)
                teardownLocked(
                    SessionState.Error(
                        message = t.message ?: "Errore connessione Wi-Fi con fotocamera",
                        transport = mode
                    )
                )
            }
        }
    }

    suspend fun connectWifiDirect(
        ssid: String,
        passphrase: String? = null,
        isHidden: Boolean = false,
        resizeForMobile: Boolean = true
    ) {
        sessionMutex.withLock {
            if (sessionPtr != 0L || activeTransport != null) {
                teardownLocked(SessionState.Idle)
            }

            val cleanSsid = ssid.trim()
            val cleanPass = passphrase?.takeIf { it.isNotEmpty() }
            val mode = TransportMode.WifiDirect(
                ssid = cleanSsid,
                passphrase = cleanPass,
                isHidden = isHidden
            )
            activeTransport = mode
            transportDetachedFlag = false
            transferCancelledFlag = false
            currentCapabilities = CameraCapabilities(
                supportsCameraSideResize = true,
                bleVariant = BleProtocolVariant.AUTO
            )
            connectedCameraModelName = null

            try {
                transitionTo(SessionState.WifiJoining)
                val wifiSession = wifiManager.joinCameraAp(
                    ssid = cleanSsid,
                    passphrase = cleanPass,
                    bssid = null,
                    isHidden = isHidden,
                    onNetworkLost = ::handleUnexpectedTransportDisconnect
                )

                val handles = completeWifiPtpSetup(
                    mode = mode,
                    netHandle = wifiSession.networkHandle,
                    resizeForMobile = resizeForMobile
                )

                readyObjectHandles = handles
                emitReadyState(mode, handles)
            } catch (ce: CancellationException) {
                teardownLocked(SessionState.Idle)
                throw ce
            } catch (t: Throwable) {
                Log.e(TAG, "Wi-Fi Direct connection failed", t)
                teardownLocked(
                    SessionState.Error(
                        message = t.message ?: "Errore connessione Wi-Fi diretto",
                        transport = mode
                    )
                )
            }
        }
    }

    private suspend fun completeWifiPtpSetup(
        mode: TransportMode,
        netHandle: Long,
        resizeForMobile: Boolean
    ): List<Int> {
        transitionTo(SessionState.PtpHandshaking(mode))
        if (wifiSettlingDelayMs > 0L) {
            delay(wifiSettlingDelayMs)
        }

        val handles = establishNativeWifiSession(
            netHandle = netHandle,
            resizeForMobile = resizeForMobile
        )

        val ptr = sessionPtr
        if (ptr != 0L) {
            connectedCameraModelName = runCatching { nativeBridge.nativeGetCameraName(ptr) }.getOrNull()
            val supportsResize = runCatching {
                nativeBridge.nativeSupportsCameraSideResize(ptr)
            }.getOrDefault(true)
            if (!supportsResize) {
                currentCapabilities = currentCapabilities.copy(supportsCameraSideResize = false)
                logBuffer?.log("PTP", "Initial setup reported camera-side resize unsupported")
            }
        }
        currentWifiResizeEnabled = resizeForMobile
        return handles
    }

    suspend fun connectUsb(deviceName: String) {
        sessionMutex.withLock {
            if (sessionPtr != 0L || activeTransport != null) {
                teardownLocked(SessionState.Idle)
            }

            val initialMode = TransportMode.UsbOtg(
                deviceName = deviceName,
                productName = "Fujifilm (USB)"
            )
            activeTransport = initialMode
            transportDetachedFlag = false
            transferCancelledFlag = false
            currentCapabilities = CameraCapabilities(
                supportsCameraSideResize = false,
                bleVariant = BleProtocolVariant.AUTO
            )
            connectedCameraModelName = null

            var resolvedMode: TransportMode.UsbOtg = initialMode
            try {
                transitionTo(SessionState.UsbConnecting)
                val usbHandle = usbManager.openAndClaim(
                    deviceName = deviceName,
                    onDetached = ::handleUnexpectedTransportDisconnect
                )

                resolvedMode = TransportMode.UsbOtg(
                    deviceName = usbHandle.deviceName,
                    productName = usbHandle.productName,
                    vendorId = usbHandle.vendorId,
                    productId = usbHandle.productId
                )
                activeTransport = resolvedMode
                connectedCameraModelName = usbHandle.productName

                transitionTo(SessionState.PtpHandshaking(resolvedMode))

                val handles = withContext(ptpDispatcher) {
                    val ptr = nativeBridge.nativeCreate()
                    if (ptr == 0L) {
                        throw IOException("Inizializzazione contesto nativo PTP fallita")
                    }
                    sessionPtr = ptr

                    val connected = nativeBridge.nativeConnectUsb(
                        sessionPtr = ptr,
                        usbFd = usbHandle.fileDescriptor,
                        bulkInEp = usbHandle.bulkInAddress,
                        bulkOutEp = usbHandle.bulkOutAddress,
                        intInEp = usbHandle.intInAddress,
                        maxPacketSize = usbHandle.maxPacketSize
                    )
                    logNativeDiag(ptr, "PTP")
                    if (!connected) {
                        throw IOException("Collegamento trasporto USB nativo fallito")
                    }

                    val initialized = nativeBridge.nativeOpenSessionAndInit(
                        sessionPtr = ptr,
                        isUsbMode = true,
                        resizeForMobile = false
                    )
                    logNativeDiag(ptr, "PTP")
                    if (!initialized) {
                        throw IOException("Handshake PTP USB fallito")
                    }

                    val list = nativeBridge.nativeListObjectHandles(ptr)?.toList()
                    if (list == null) {
                        logNativeDiag(ptr, "PTP")
                    }
                    list ?: emptyList()
                }

                readyObjectHandles = handles
                currentWifiResizeEnabled = null
                emitReadyState(resolvedMode, handles)
            } catch (ce: CancellationException) {
                teardownLocked(SessionState.Idle)
                throw ce
            } catch (t: Throwable) {
                Log.e(TAG, "USB connection failed", t)
                teardownLocked(
                    SessionState.Error(
                        message = t.message ?: "Errore connessione USB-C OTG",
                        transport = resolvedMode
                    )
                )
            }
        }
    }

    suspend fun switchCardSlot(slotId: Int): Boolean {
        if (isTransferActive) return false
        return sessionMutex.withLock {
            val currentReady = _state.value as? SessionState.Ready ?: return@withLock false
            if (currentReady.activeCardSlot == slotId) return@withLock true
            val ptr = sessionPtr
            if (ptr == 0L || transportDetachedFlag) return@withLock false

            val result = withContext(ptpDispatcher) {
                val switched = nativeBridge.nativeSwitchCardSlot(ptr, slotId)
                logNativeDiag(ptr, "PTP")
                if (!switched) return@withContext null
                val handles = nativeBridge.nativeListObjectHandles(ptr)?.toList()
                if (handles.isNullOrEmpty()) {
                    logNativeDiag(ptr, "PTP")
                }
                handles ?: emptyList()
            } ?: return@withLock false

            readyObjectHandles = result
            emitReadyState(currentReady.transport, result)
            true
        }
    }

    private suspend fun emitReadyState(mode: TransportMode, handles: List<Int>) {
        val ptr = sessionPtr
        val (slots, activeSlot) = if (ptr != 0L) {
            withContext(ptpDispatcher) {
                val available = runCatching { nativeBridge.nativeGetAvailableCardSlots(ptr).toList() }
                    .getOrDefault(emptyList())
                val active = runCatching { nativeBridge.nativeGetActiveCardSlot(ptr) }
                    .getOrDefault(0)
                available to active
            }
        } else {
            emptyList<Int>() to 0
        }
        transitionTo(
            SessionState.Ready(
                transport = mode,
                objectHandles = handles,
                capabilities = currentCapabilities,
                availableCardSlots = slots,
                activeCardSlot = activeSlot
            )
        )
    }

    /**
     * Prepara lo stato resize Wi-Fi (se necessario) e recupera i metadati aggiornati
     * prima di avviare `downloadObject`, così `compressedSize` è affidabile per
     * `JPEG_FULL` e `RAF`.
     */
    suspend fun prepareDownloadObjectInfo(
        objectHandle: Int,
        isRaf: Boolean,
        resizeJpegTo3M: Boolean
    ): NativeObjectInfo? {
        if (sessionPtr == 0L || transportDetachedFlag) return null
        return withContext(ptpDispatcher) {
            val ptr = sessionPtr
            if (ptr == 0L || transportDetachedFlag) {
                return@withContext null
            }
            val mode = activeTransport
            if (isWifiIpTransport(mode) && currentCapabilities.supportsCameraSideResize) {
                val targetResize = if (isRaf) false else resizeJpegTo3M
                if (currentWifiResizeEnabled != targetResize) {
                    when (nativeBridge.nativeSetResizeModeStatus(ptr, targetResize)) {
                        NativePtpBridge.RESIZE_STATUS_OK -> {
                            currentWifiResizeEnabled = targetResize
                        }
                        NativePtpBridge.RESIZE_STATUS_UNSUPPORTED -> {
                            markCameraSideResizeUnsupported(ptr)
                        }
                        else -> {
                            logNativeDiag(ptr, "PTP")
                        }
                    }
                }
            }
            val info = nativeBridge.nativeGetObjectInfo(ptr, objectHandle)
            if (info == null) {
                logNativeDiag(ptr, "PTP")
            }
            info
        }
    }

    /**
     * Operazione priorità LOW: ritorna immediatamente `null` se un download HIGH è attivo.
     */
    suspend fun fetchObjectInfo(objectHandle: Int): NativeObjectInfo? {
        if (isTransferActive || sessionPtr == 0L) return null
        return withContext(ptpDispatcher) {
            val ptr = sessionPtr
            if (isTransferActive || ptr == 0L || transportDetachedFlag) {
                return@withContext null
            }
            val info = nativeBridge.nativeGetObjectInfo(ptr, objectHandle)
            if (info == null) {
                logNativeDiag(ptr, "PTP")
            }
            info
        }
    }

    /**
     * Operazione priorità LOW: ritorna immediatamente `null` se un download HIGH è attivo.
     */
    suspend fun fetchThumb(objectHandle: Int): ByteArray? {
        if (isTransferActive || sessionPtr == 0L) return null
        return withContext(ptpDispatcher) {
            val ptr = sessionPtr
            if (isTransferActive || ptr == 0L || transportDetachedFlag) {
                return@withContext null
            }
            val thumb = nativeBridge.nativeGetThumb(ptr, objectHandle)
            if (thumb == null) {
                logNativeDiag(ptr, "PTP")
            }
            thumb
        }
    }

    /**
     * Operazione priorità HIGH: sospende `fetchObjectInfo` / `fetchThumb` e scarica
     * l'oggetto a chunk da 1 MiB riutilizzando `chunkBuffer` (con 1 retry per chunk).
     */
    suspend fun downloadObject(
        objectHandle: Int,
        filename: String,
        isRaf: Boolean,
        resizeJpegTo3M: Boolean,
        expectedSize: Long,
        output: OutputStream
    ): Long {
        activeTransferCount.incrementAndGet()
        transferCancelledFlag = false

        val mode = activeTransport
            ?: run {
                activeTransferCount.decrementAndGet()
                throw IllegalStateException("Nessuna sessione attiva")
            }

        val initialStateBeforeTransfer = _state.value
        val transferStartNs = System.nanoTime()
        transitionTo(
            SessionState.Transferring(
                transport = mode,
                objectHandle = objectHandle,
                filename = filename,
                bytesTransferred = 0L,
                totalBytes = expectedSize
            )
        )

        return try {
            withContext(ptpDispatcher) {
                val ptr = sessionPtr
                if (ptr == 0L || transportDetachedFlag) {
                    throw IOException("Sessione PTP non connessa")
                }

                nativeBridge.nativeCancelActiveTransfer(ptr, false)

                var useCameraSideResize = isWifiIpTransport(mode) &&
                    !isRaf &&
                    resizeJpegTo3M &&
                    currentCapabilities.supportsCameraSideResize
                if (isWifiIpTransport(mode) &&
                    !isRaf &&
                    currentCapabilities.supportsCameraSideResize &&
                    currentWifiResizeEnabled != resizeJpegTo3M
                ) {
                    when (nativeBridge.nativeSetResizeModeStatus(ptr, resizeJpegTo3M)) {
                        NativePtpBridge.RESIZE_STATUS_OK -> {
                            currentWifiResizeEnabled = resizeJpegTo3M
                        }
                        NativePtpBridge.RESIZE_STATUS_UNSUPPORTED -> {
                            markCameraSideResizeUnsupported(ptr)
                            useCameraSideResize = false
                        }
                        else -> {
                            logNativeDiag(ptr, "PTP")
                            throw IOException("Impossibile configurare resize 3M su Wi-Fi")
                        }
                    }
                }

                var offset = 0L
                while (true) {
                    if (transportDetachedFlag) {
                        throw IOException("Trasporto scollegato durante il trasferimento")
                    }
                    if (transferCancelledFlag) {
                        throw CancellationException("Trasferimento annullato")
                    }

                    val reqBytes = if (expectedSize > 0L && !useCameraSideResize) {
                        val remaining = expectedSize - offset
                        if (remaining <= 0L) break
                        minOf(chunkBuffer.size.toLong(), remaining).toInt()
                    } else {
                        chunkBuffer.size
                    }

                    var readBytes = nativeBridge.nativeGetPartialObject(
                        sessionPtr = ptr,
                        objectHandle = objectHandle,
                        offset = offset,
                        maxBytes = reqBytes,
                        outBuffer = chunkBuffer
                    )

                    // 1 retry sullo stesso offset in caso di errore transitorio
                    if (readBytes < 0 &&
                        !transferCancelledFlag &&
                        !transportDetachedFlag &&
                        readBytes != PTP_ERR_CANCELLED &&
                        readBytes != PTP_ERR_CLOSED
                    ) {
                        Log.w(TAG, "Chunk retry at offset=$offset handle=$objectHandle (rc=$readBytes)")
                        logBuffer?.log("PTP", "Chunk retry $filename off=$offset rc=$readBytes")
                        logNativeDiag(ptr, "PTP")
                        readBytes = nativeBridge.nativeGetPartialObject(
                            sessionPtr = ptr,
                            objectHandle = objectHandle,
                            offset = offset,
                            maxBytes = reqBytes,
                            outBuffer = chunkBuffer
                        )
                    }

                    if (transportDetachedFlag || readBytes == PTP_ERR_CLOSED) {
                        logNativeDiag(ptr, "PTP")
                        throw IOException("Connessione con la fotocamera interrotta")
                    }
                    if (transferCancelledFlag || readBytes == PTP_ERR_CANCELLED) {
                        logBuffer?.log("XFER", "$filename cancelled at offset=$offset")
                        throw CancellationException("Trasferimento annullato")
                    }
                    if (readBytes < 0) {
                        logNativeDiag(ptr, "PTP")
                        throw IOException("Errore lettura GetPartialObject (rc=$readBytes, offset=$offset)")
                    }
                    if (readBytes == 0) {
                        break
                    }

                    output.write(chunkBuffer, 0, readBytes)
                    offset += readBytes

                    _state.value = SessionState.Transferring(
                        transport = mode,
                        objectHandle = objectHandle,
                        filename = filename,
                        bytesTransferred = offset,
                        totalBytes = expectedSize
                    )

                    if (readBytes < reqBytes) {
                        break
                    }
                    if (expectedSize > 0L && !useCameraSideResize && offset >= expectedSize) {
                        break
                    }
                }

                val elapsedSec = ((System.nanoTime() - transferStartNs) / 1_000_000_000.0)
                    .coerceAtLeast(0.001)
                val sizeMb = offset / (1024.0 * 1024.0)
                val speedMbPerSec = sizeMb / elapsedSec
                logBuffer?.log(
                    "XFER",
                    "$filename: %.2f MB in %.2fs (%.2f MB/s) [${mode.badgeLabel}]"
                        .format(sizeMb, elapsedSec, speedMbPerSec)
                )

                offset
            }
        } finally {
            activeTransferCount.decrementAndGet()
            if (sessionPtr != 0L && !transportDetachedFlag && _state.value is SessionState.Transferring) {
                val restored = SessionState.Ready(
                    transport = mode,
                    objectHandles = (initialStateBeforeTransfer as? SessionState.Ready)?.objectHandles
                        ?: readyObjectHandles,
                    capabilities = currentCapabilities
                )
                transitionTo(restored)
            }
        }
    }

    fun cancelActiveTransfer() {
        transferCancelledFlag = true
        val ptr = sessionPtr
        if (ptr != 0L) {
            nativeBridge.nativeCancelActiveTransfer(ptr, true)
        }
    }

    suspend fun disconnect() {
        cancelActiveTransfer()
        sessionMutex.withLock {
            teardownLocked(SessionState.Idle)
        }
    }

    private suspend fun establishNativeWifiSession(
        netHandle: Long,
        resizeForMobile: Boolean
    ): List<Int> {
        val maxAttempts = maxOf(1, maxWifiConnectAttempts)
        var lastConnectOk = false
        var ptr = 0L

        for (attempt in 1..maxAttempts) {
            val connected = withContext(ptpDispatcher) {
                if (ptr == 0L) {
                    ptr = nativeBridge.nativeCreate()
                    if (ptr == 0L) {
                        throw IOException("Inizializzazione contesto nativo PTP fallita")
                    }
                    sessionPtr = ptr
                }
                val ok = nativeBridge.nativeConnectIp(
                    sessionPtr = ptr,
                    ip = NativePtpBridge.DEFAULT_CAMERA_IP,
                    port = NativePtpBridge.DEFAULT_CAMERA_PORT,
                    netHandle = netHandle,
                    connectTimeoutMs = NativePtpBridge.DEFAULT_CONNECT_TIMEOUT_MS,
                    ioTimeoutMs = NativePtpBridge.DEFAULT_IO_TIMEOUT_MS
                )
                logNativeDiag(ptr, "SOCKET", fallbackPrefix = "attempt=$attempt/$maxAttempts connected=$ok")
                ok
            }
            if (connected) {
                lastConnectOk = true
                break
            }
            if (attempt < maxAttempts && wifiConnectRetryDelayMs > 0L) {
                delay(wifiConnectRetryDelayMs)
            }
        }

        if (!lastConnectOk) {
            val baseMsg =
                "Connessione TCP a ${NativePtpBridge.DEFAULT_CAMERA_IP}:${NativePtpBridge.DEFAULT_CAMERA_PORT} fallita dopo $maxAttempts tentativi"
            val msg = if (wifiManager.isVpnActive) {
                "$baseMsg con VPN attiva: disattiva temporaneamente la VPN (o 'Blocca connessioni senza VPN') e riprova"
            } else {
                baseMsg
            }
            throw IOException(msg)
        }

        return withContext(ptpDispatcher) {
            val initialized = nativeBridge.nativeOpenSessionAndInit(
                sessionPtr = ptr,
                isUsbMode = false,
                resizeForMobile = resizeForMobile
            )
            logNativeDiag(ptr, "PTP")
            if (!initialized) {
                throw IOException("Handshake PTP/IP Wi-Fi fallito")
            }
            val list = nativeBridge.nativeListObjectHandles(ptr)?.toList()
            if (list.isNullOrEmpty()) {
                logNativeDiag(ptr, "PTP")
            }
            list ?: emptyList()
        }
    }

    private fun handleUnexpectedTransportDisconnect() {
        transportDetachedFlag = true
        transferCancelledFlag = true
        val ptr = sessionPtr
        if (ptr != 0L) {
            nativeBridge.nativeNotifyTransportDetached(ptr)
        }
        externalScope.launch {
            teardownInternal(SessionState.Idle)
        }
    }

    private suspend fun teardownInternal(finalState: SessionState = SessionState.Idle) {
        withContext(NonCancellable) {
            sessionMutex.withLock {
                teardownLocked(finalState)
            }
        }
    }

    private suspend fun teardownLocked(finalState: SessionState) {
        withContext(NonCancellable) {
            val modeToRelease = activeTransport
            val ptr = sessionPtr

            if (ptr != 0L || modeToRelease != null) {
                transitionTo(SessionState.Disconnecting)
            }

            if (ptr != 0L) {
                withContext(ptpDispatcher) {
                    val activePtr = sessionPtr
                    if (activePtr != 0L) {
                        val closedOk = runCatching { nativeBridge.nativeCloseSession(activePtr) }.getOrDefault(false)
                        if (!closedOk) {
                            logNativeDiag(activePtr, "PTP")
                        }
                        runCatching { nativeBridge.nativeDestroy(activePtr) }
                        sessionPtr = 0L
                    }
                }
            }

            when (modeToRelease) {
                is TransportMode.WifiBle -> {
                    runCatching { wifiManager.release() }
                    runCatching { bleWakeManager.close() }
                }
                is TransportMode.WifiDirect -> {
                    runCatching { wifiManager.release() }
                }
                is TransportMode.UsbOtg -> {
                    runCatching { usbManager.release() }
                }
                null -> Unit
            }

            activeTransport = null
            readyObjectHandles = emptyList()
            currentWifiResizeEnabled = null
            currentCapabilities = CameraCapabilities()
            connectedCameraModelName = null
            transferCancelledFlag = false
            transportDetachedFlag = false
            transitionTo(finalState)
        }
    }

    private fun isWifiIpTransport(mode: TransportMode?): Boolean {
        return mode is TransportMode.WifiBle || mode is TransportMode.WifiDirect
    }

    private fun markCameraSideResizeUnsupported(ptr: Long) {
        logNativeDiag(ptr, "PTP")
        if (currentCapabilities.supportsCameraSideResize) {
            currentCapabilities = currentCapabilities.copy(supportsCameraSideResize = false)
            logBuffer?.log(
                "PTP",
                "CompressSmall_D226 unsupported by body; switching to local JpegLocalResizer fallback"
            )
        }
    }

    private fun logNativeDiag(ptr: Long, category: String, fallbackPrefix: String? = null) {
        val diag = runCatching { nativeBridge.nativeGetLastDiagnostic(ptr) }.getOrNull()
        val msg = when {
            !diag.isNullOrBlank() && !fallbackPrefix.isNullOrBlank() -> "$fallbackPrefix: $diag"
            !diag.isNullOrBlank() -> diag
            !fallbackPrefix.isNullOrBlank() -> fallbackPrefix
            else -> return
        }
        logBuffer?.log(category, msg)
    }

    private fun transitionTo(newState: SessionState) {
        val prev = _state.value
        _state.value = newState
        val shouldLog = prev::class != newState::class ||
            (prev is SessionState.Error && newState is SessionState.Error && prev.message != newState.message)
        if (!shouldLog) return

        val transportLabel = activeTransport?.badgeLabel ?: "none"
        val detail = when (newState) {
            SessionState.Idle -> "Idle"
            SessionState.BleConnecting -> "BleConnecting"
            SessionState.BleWifiWake -> "BleWifiWake"
            SessionState.WifiJoining -> "WifiJoining"
            SessionState.UsbConnecting -> "UsbConnecting"
            is SessionState.PtpHandshaking -> "PtpHandshaking(${newState.transport.badgeLabel})"
            is SessionState.Ready -> "Ready(${newState.transport.badgeLabel}, objects=${newState.objectHandles.size})"
            is SessionState.Transferring -> "Transferring(${newState.filename}, ${newState.totalBytes}B)"
            SessionState.Disconnecting -> "Disconnecting"
            is SessionState.Error -> "Error(${newState.transport?.badgeLabel ?: "none"}): ${newState.message}"
        }
        logBuffer?.log("STATE", "$detail [transport=$transportLabel]")
    }

    companion object {
        private const val TAG = "CameraSessionController"
        private const val DEFAULT_WIFI_SETTLING_DELAY_MS = 350L
        private const val DEFAULT_WIFI_CONNECT_RETRY_DELAY_MS = 400L
        private const val DEFAULT_MAX_WIFI_CONNECT_ATTEMPTS = 3
        private const val PTP_ERR_CANCELLED = -9
        private const val PTP_ERR_CLOSED = -11
    }
}
