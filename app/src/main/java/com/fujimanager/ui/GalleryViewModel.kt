package com.fujimanager.ui

import android.content.Context
import android.content.SharedPreferences
import android.graphics.BitmapFactory
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.fujimanager.FujiManagerApp
import com.fujimanager.nativeptp.NativeObjectInfo
import com.fujimanager.session.CameraSessionController
import com.fujimanager.session.SessionState
import com.fujimanager.storage.CameraProfileStore
import com.fujimanager.storage.DownloadFormat
import com.fujimanager.storage.JpegLocalResizer
import com.fujimanager.storage.MediaStoreSaver
import com.fujimanager.storage.ThumbDiskCache
import com.fujimanager.transport.CameraPreferredMode
import com.fujimanager.transport.CameraProfile
import com.fujimanager.transport.TransportMode
import com.fujimanager.transport.UsbCameraGateway
import com.fujimanager.transport.UsbCameraInfo
import com.fujimanager.updates.ReleaseUpdateInfo
import com.fujimanager.updates.UpdateCheckGateway
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException

enum class MediaFilter(val label: String) {
    ALL("Tutti"),
    JPEG("JPEG"),
    RAF("RAW")
}

enum class GallerySortOrder(val label: String) {
    NEWEST_FIRST("Più recenti"),
    OLDEST_FIRST("Meno recenti");

    fun toggled(): GallerySortOrder = when (this) {
        NEWEST_FIRST -> OLDEST_FIRST
        OLDEST_FIRST -> NEWEST_FIRST
    }

    companion object {
        fun fromStored(value: String?): GallerySortOrder {
            return entries.firstOrNull { it.name == value } ?: NEWEST_FIRST
        }
    }
}

enum class JpegQualityMode(val label: String) {
    RESIZED_3M("Ridotto 3M"),
    FULL("Full-Res")
}

enum class ItemTransferStatus {
    NONE,
    OK,
    ERR
}

@Immutable
data class BatchProgressUi(
    val currentItemIndex: Int,
    val totalItems: Int,
    val filename: String,
    val bytesTransferred: Long,
    val totalBytes: Long
)

@Immutable
data class BatchSummaryUi(
    val savedJpegCount: Int,
    val savedRafCount: Int,
    val errorCount: Int,
    val cancelled: Boolean
)

@Immutable
data class GalleryUiState(
    val sessionState: SessionState = SessionState.Idle,
    val activeTransport: TransportMode? = null,
    val attachedUsbCamera: UsbCameraInfo? = null,
    val activeProfile: CameraProfile? = null,
    val bondedCameraName: String? = null,
    val bondedCameraMac: String? = null,
    val availableCardSlots: List<Int> = emptyList(),
    val activeCardSlot: Int = 0,
    val isSwitchingCardSlot: Boolean = false,
    val allHandles: List<Int> = emptyList(),
    val displayedHandles: List<Int> = emptyList(),
    val objectInfoMap: Map<Int, NativeObjectInfo> = emptyMap(),
    val activeFilter: MediaFilter = MediaFilter.ALL,
    val sortOrder: GallerySortOrder = GallerySortOrder.NEWEST_FIRST,
    val isFilterIndexing: Boolean = false,
    val indexedCount: Int = 0,
    val selectedHandles: Set<Int> = emptySet(),
    val selectedJpegCount: Int = 0,
    val selectedRafCount: Int = 0,
    val jpegQualityMode: JpegQualityMode = JpegQualityMode.RESIZED_3M,
    val itemStatuses: Map<Int, ItemTransferStatus> = emptyMap(),
    val isBatchActive: Boolean = false,
    val batchSummary: BatchSummaryUi? = null,
    val availableUpdate: ReleaseUpdateInfo? = null,
    val updateStatusMessage: String? = null
)

/**
 * Cache LRU in RAM (default 18 MiB) thread-safe e deterministica anche nei test JVM.
 */
internal class ThumbRamLruCache(
    private val maxBytes: Int = DEFAULT_RAM_CACHE_BYTES
) {
    private val map = LinkedHashMap<Int, ImageBitmap>(64, 0.75f, true)
    private var currentBytes = 0

    @Synchronized
    fun get(handle: Int): ImageBitmap? = map[handle]

    @Synchronized
    fun put(handle: Int, bitmap: ImageBitmap): List<Int> {
        val size = estimateBytes(bitmap)
        if (size > maxBytes) return emptyList()

        map.remove(handle)?.let { prev ->
            currentBytes = (currentBytes - estimateBytes(prev)).coerceAtLeast(0)
        }
        map[handle] = bitmap
        currentBytes += size

        val evicted = mutableListOf<Int>()
        val iter = map.entries.iterator()
        while (currentBytes > maxBytes && iter.hasNext()) {
            val eldest = iter.next()
            currentBytes = (currentBytes - estimateBytes(eldest.value)).coerceAtLeast(0)
            evicted.add(eldest.key)
            iter.remove()
        }
        return evicted
    }

    @Synchronized
    fun clear() {
        map.clear()
        currentBytes = 0
    }

    private fun estimateBytes(bitmap: ImageBitmap): Int {
        return (bitmap.width.coerceAtLeast(1) * bitmap.height.coerceAtLeast(1) * 2)
            .coerceAtLeast(1024)
    }

    companion object {
        const val DEFAULT_RAM_CACHE_BYTES = 32 * 1024 * 1024
    }
}

class GalleryViewModel(
    private val sessionController: CameraSessionController,
    private val usbManager: UsbCameraGateway,
    private val thumbDiskCache: ThumbDiskCache,
    private val mediaStoreSaver: MediaStoreSaver,
    private val jpegLocalResizer: JpegLocalResizer,
    private val updateChecker: UpdateCheckGateway? = null,
    private val prefs: SharedPreferences? = null,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val decodeThumbnail: (ByteArray) -> ImageBitmap? = { bytes ->
        decodeSampledThumbnail(bytes)
    }
) : ViewModel() {

    private val _uiState = MutableStateFlow(
        GalleryUiState(
            sortOrder = GallerySortOrder.fromStored(
                prefs?.getString(KEY_GALLERY_SORT_ORDER, null)
            )
        )
    )
    val uiState: StateFlow<GalleryUiState> = _uiState.asStateFlow()

    private val _batchProgress = MutableStateFlow<BatchProgressUi?>(null)
    val batchProgress: StateFlow<BatchProgressUi?> = _batchProgress.asStateFlow()

    private val _thumbnails = mutableStateMapOf<Int, ImageBitmap>()
    val thumbnails: Map<Int, ImageBitmap> get() = _thumbnails

    private val ramCache = ThumbRamLruCache()
    private val unsupportedHandles = mutableSetOf<Int>()

    private var connectionJob: Job? = null
    private var prefetchJob: Job? = null
    private var filterIndexJob: Job? = null
    private var batchJob: Job? = null

    private var lastReadyTransport: TransportMode? = null
    private var lastReadyHandles: List<Int> = emptyList()
    private var lastReadyCardSlot: Int = 0
    private var lastPrefetchOrder: List<Int> = emptyList()
    private var currentBatchIndex = 0
    private var currentBatchTotal = 0
    private var updateCheckAttempted = false

    init {
        observeSessionState()
        observeAttachedUsb()
    }

    private fun observeSessionState() {
        viewModelScope.launch {
            sessionController.state.collect { state ->
                when (state) {
                    is SessionState.Ready -> {
                        val isNewList = state.objectHandles != lastReadyHandles ||
                            state.transport != lastReadyTransport ||
                            state.activeCardSlot != lastReadyCardSlot

                        lastReadyTransport = state.transport
                        lastReadyHandles = state.objectHandles
                        lastReadyCardSlot = state.activeCardSlot

                        if (isNewList) {
                            resetCatalogCachesAndState(
                                newState = state,
                                transport = state.transport,
                                handles = state.objectHandles,
                                clearItemStatuses = true,
                                availableCardSlots = state.availableCardSlots,
                                activeCardSlot = state.activeCardSlot
                            )
                            if (_uiState.value.activeFilter != MediaFilter.ALL) {
                                startFilterIndexing(_uiState.value.activeFilter)
                            } else if (_uiState.value.displayedHandles.isNotEmpty()) {
                                onVisibleRangeChanged(0, minOf(_uiState.value.displayedHandles.lastIndex, 11))
                            }
                        } else {
                            _uiState.update {
                                it.copy(
                                    sessionState = state,
                                    activeTransport = state.transport,
                                    availableCardSlots = state.availableCardSlots,
                                    activeCardSlot = state.activeCardSlot
                                )
                            }
                        }
                    }

                    is SessionState.Transferring -> {
                        if (currentBatchTotal > 0) {
                            val total = if (state.totalBytes > 0L) {
                                state.totalBytes
                            } else {
                                _batchProgress.value?.totalBytes ?: 0L
                            }
                            _batchProgress.value = BatchProgressUi(
                                currentItemIndex = currentBatchIndex,
                                totalItems = currentBatchTotal,
                                filename = state.filename,
                                bytesTransferred = state.bytesTransferred,
                                totalBytes = total
                            )
                        }
                        if (_uiState.value.sessionState !is SessionState.Transferring ||
                            _uiState.value.activeTransport != state.transport
                        ) {
                            _uiState.update { current ->
                                current.copy(
                                    sessionState = state,
                                    activeTransport = state.transport
                                )
                            }
                        }
                    }

                    SessionState.Idle,
                    is SessionState.Error -> {
                        prefetchJob?.cancel()
                        filterIndexJob?.cancel()
                        lastReadyTransport = null
                        lastReadyHandles = emptyList()
                        lastReadyCardSlot = 0
                        lastPrefetchOrder = emptyList()
                        _batchProgress.value = null
                        resetCatalogCachesAndState(
                            newState = state,
                            transport = null,
                            handles = emptyList(),
                            clearItemStatuses = false
                        )
                    }

                    SessionState.BleConnecting,
                    SessionState.BleWifiWake,
                    SessionState.WifiJoining,
                    SessionState.UsbConnecting,
                    is SessionState.PtpHandshaking,
                    SessionState.Disconnecting -> {
                        _uiState.update { current ->
                            val transport = when (state) {
                                is SessionState.PtpHandshaking -> state.transport
                                else -> current.activeTransport
                            }
                            current.copy(
                                sessionState = state,
                                activeTransport = transport
                            )
                        }
                    }
                }
            }
        }
    }

    private fun observeAttachedUsb() {
        viewModelScope.launch {
            usbManager.attachedCamera.collect { usbInfo ->
                _uiState.update { it.copy(attachedUsbCamera = usbInfo) }
            }
        }
    }

    fun updateBondedCamera(name: String?, macAddress: String?) {
        _uiState.update { current ->
            val updatedProfile = if (macAddress != null) {
                val id = CameraProfile.idForMac(macAddress)
                if (current.activeProfile?.cameraId == id) {
                    current.activeProfile.copy(displayName = name ?: current.activeProfile.displayName)
                } else if (current.activeProfile == null) {
                    CameraProfile(
                        cameraId = id,
                        displayName = name ?: "Fotocamera Fujifilm",
                        macAddress = macAddress,
                        preferredMode = CameraPreferredMode.WIFI_BLE
                    )
                } else {
                    current.activeProfile
                }
            } else {
                current.activeProfile
            }
            current.copy(
                activeProfile = updatedProfile,
                bondedCameraName = name,
                bondedCameraMac = macAddress
            )
        }
    }

    fun updateActiveCameraProfile(profile: CameraProfile?) {
        _uiState.update {
            it.copy(
                activeProfile = profile,
                bondedCameraName = profile?.displayName,
                bondedCameraMac = profile?.macAddress
            )
        }
    }

    fun connectUsb(deviceName: String? = _uiState.value.attachedUsbCamera?.deviceName) {
        val target = deviceName ?: return
        if (connectionJob?.isActive == true) return
        _uiState.update { it.copy(batchSummary = null) }
        connectionJob = viewModelScope.launch {
            sessionController.connectUsb(target)
        }
    }

    fun connectWifi(macAddress: String? = _uiState.value.bondedCameraMac) {
        val targetMac = macAddress ?: return
        if (connectionJob?.isActive == true) return
        _uiState.update { it.copy(batchSummary = null) }
        connectionJob = viewModelScope.launch {
            val resize = _uiState.value.jpegQualityMode == JpegQualityMode.RESIZED_3M
            sessionController.connectWifi(targetMac, resizeForMobile = resize)
        }
    }

    fun connectWifiDirect(
        ssid: String,
        passphrase: String? = null,
        isHidden: Boolean = false
    ) {
        val cleanSsid = ssid.trim()
        if (cleanSsid.isEmpty() || connectionJob?.isActive == true) return
        _uiState.update { it.copy(batchSummary = null) }
        connectionJob = viewModelScope.launch {
            val resize = _uiState.value.jpegQualityMode == JpegQualityMode.RESIZED_3M
            sessionController.connectWifiDirect(
                ssid = cleanSsid,
                passphrase = passphrase,
                isHidden = isHidden,
                resizeForMobile = resize
            )
        }
    }

    fun connectConfiguredWireless() {
        val snapshot = _uiState.value
        val profile = snapshot.activeProfile
        if (profile?.preferredMode == CameraPreferredMode.WIFI_DIRECT &&
            !profile.lastWifiSsid.isNullOrBlank()
        ) {
            connectWifiDirect(
                ssid = profile.lastWifiSsid,
                passphrase = profile.lastWifiPassphrase,
                isHidden = profile.lastWifiHidden
            )
        } else {
            connectWifi(profile?.macAddress ?: snapshot.bondedCameraMac)
        }
    }

    fun disconnect() {
        cancelBatchDownload()
        prefetchJob?.cancel()
        filterIndexJob?.cancel()
        connectionJob?.cancel()
        viewModelScope.launch {
            sessionController.disconnect()
        }
    }

    fun setFilter(filter: MediaFilter) {
        _uiState.update { it.copy(activeFilter = filter) }
        recomputeDisplayedHandles()
        if (filter == MediaFilter.ALL) {
            filterIndexJob?.cancel()
            _uiState.update { it.copy(isFilterIndexing = false) }
        } else {
            startFilterIndexing(filter)
        }
    }

    fun toggleSortOrder() {
        setSortOrder(_uiState.value.sortOrder.toggled())
    }

    fun switchCardSlot(slotId: Int) {
        val current = _uiState.value
        if (current.isBatchActive || current.isSwitchingCardSlot || current.activeCardSlot == slotId) {
            return
        }
        prefetchJob?.cancel()
        filterIndexJob?.cancel()
        lastPrefetchOrder = emptyList()
        _uiState.update { it.copy(isSwitchingCardSlot = true) }
        viewModelScope.launch {
            try {
                sessionController.switchCardSlot(slotId)
            } finally {
                _uiState.update { it.copy(isSwitchingCardSlot = false) }
            }
        }
    }

    fun setSortOrder(order: GallerySortOrder) {
        if (_uiState.value.sortOrder == order) return
        prefs?.edit()?.putString(KEY_GALLERY_SORT_ORDER, order.name)?.apply()
        _uiState.update { current ->
            val sorted = filterAndSortHandles(
                allHandles = current.allHandles,
                infoMap = current.objectInfoMap,
                filter = current.activeFilter,
                sortOrder = order,
                unsupported = unsupportedHandles
            )
            current.copy(
                sortOrder = order,
                displayedHandles = sorted
            )
        }
        val displayed = _uiState.value.displayedHandles
        if (sessionController.state.value is SessionState.Ready && displayed.isNotEmpty()) {
            onVisibleRangeChanged(0, minOf(displayed.lastIndex, 11))
        }
    }

    fun setJpegQualityMode(mode: JpegQualityMode) {
        _uiState.update { it.copy(jpegQualityMode = mode) }
    }

    fun toggleSelection(handle: Int) {
        if (_uiState.value.isBatchActive) return
        val wasSelected = handle in _uiState.value.selectedHandles
        val updatedSelection = _uiState.value.selectedHandles.toMutableSet().apply {
            if (wasSelected) remove(handle) else add(handle)
        }
        updateSelectionState(updatedSelection)

        if (!wasSelected && !_uiState.value.objectInfoMap.containsKey(handle)) {
            viewModelScope.launch {
                val info = sessionController.fetchObjectInfo(handle) ?: return@launch
                applyObjectInfo(handle, info)
            }
        }
    }

    fun clearSelection() {
        updateSelectionState(emptySet())
    }

    fun dismissBatchSummary() {
        _uiState.update { it.copy(batchSummary = null) }
    }

    fun checkForAppUpdates(ignoredTag: String? = null, force: Boolean = false) {
        val checker = updateChecker ?: return
        if (updateCheckAttempted && !force) return
        updateCheckAttempted = true
        viewModelScope.launch {
            val found = checker.checkForUpdate()
            if (found != null && found.tagName != ignoredTag) {
                _uiState.update { it.copy(availableUpdate = found) }
            }
        }
    }

    fun dismissAvailableUpdate() {
        _uiState.update { it.copy(availableUpdate = null) }
    }

    fun onUpdateDownloadEnqueued(startedViaDownloadManager: Boolean, assetName: String?) {
        val message = if (startedViaDownloadManager) {
            "Download di ${assetName ?: "FujiManager"} avviato in Download. Tocca la notifica di sistema al termine per installarlo."
        } else {
            "Pagina release aperta nel browser per scaricare l'aggiornamento."
        }
        _uiState.update {
            it.copy(
                availableUpdate = null,
                updateStatusMessage = message
            )
        }
    }

    fun dismissUpdateStatusMessage() {
        _uiState.update { it.copy(updateStatusMessage = null) }
    }

    fun onVisibleRangeChanged(firstVisibleIndex: Int, lastVisibleIndex: Int) {
        val handles = _uiState.value.displayedHandles
        if (handles.isEmpty()) return
        if (_uiState.value.isBatchActive || sessionController.isTransferActive) return

        val orderedHandles = computePrefetchOrder(
            handles = handles,
            firstVisible = firstVisibleIndex,
            lastVisible = lastVisibleIndex,
            aheadCount = PREFETCH_AHEAD_COUNT,
            behindCount = PREFETCH_BEHIND_COUNT
        )

        if (orderedHandles.all { ramCache.get(it) != null || it in unsupportedHandles }) {
            return
        }
        if (prefetchJob?.isActive == true && lastPrefetchOrder == orderedHandles) {
            return
        }
        lastPrefetchOrder = orderedHandles

        prefetchJob?.cancel()
        prefetchJob = viewModelScope.launch {
            for (handle in orderedHandles) {
                if (sessionController.isTransferActive) break
                if (ramCache.get(handle) != null) continue

                val info = _uiState.value.objectInfoMap[handle]
                    ?: sessionController.fetchObjectInfo(handle)?.also { fetched ->
                        applyObjectInfo(handle, fetched)
                    }
                    ?: continue

                if (!info.isSupportedPhoto) continue

                val diskKey = ThumbDiskCache.buildKey(
                    cameraId = activeCacheCameraId(),
                    filename = info.filename,
                    captureDate = info.captureDate,
                    fileSize = info.compressedSize
                )

                var thumbBytes = thumbDiskCache.get(diskKey)
                if (thumbBytes == null) {
                    if (sessionController.isTransferActive) break
                    thumbBytes = sessionController.fetchThumb(handle)
                    if (thumbBytes != null && thumbBytes.isNotEmpty()) {
                        thumbDiskCache.put(diskKey, thumbBytes)
                    }
                }

                if (thumbBytes != null && thumbBytes.isNotEmpty()) {
                    val bitmap = withContext(ioDispatcher) {
                        decodeThumbnail(thumbBytes)
                    }
                    if (bitmap != null) {
                        val evicted = ramCache.put(handle, bitmap)
                        for (oldHandle in evicted) {
                            _thumbnails.remove(oldHandle)
                        }
                        _thumbnails[handle] = bitmap
                    }
                }
            }
        }
    }

    fun downloadSelected() {
        val snapshot = _uiState.value
        if (snapshot.selectedHandles.isEmpty() || batchJob?.isActive == true) return
        val transport = snapshot.activeTransport ?: return

        val handlesToDownload = snapshot.displayedHandles.filter { it in snapshot.selectedHandles }
            .ifEmpty { snapshot.selectedHandles.toList() }

        prefetchJob?.cancel()
        filterIndexJob?.cancel()

        batchJob = viewModelScope.launch {
            var savedJpeg = 0
            var savedRaf = 0
            var errorCount = 0
            var cancelled = false
            val resizePreference = _uiState.value.jpegQualityMode == JpegQualityMode.RESIZED_3M

            currentBatchTotal = handlesToDownload.size
            _uiState.update { it.copy(isBatchActive = true) }
            try {
                for ((idx, handle) in handlesToDownload.withIndex()) {
                    currentBatchIndex = idx + 1
                    val cachedInfo = _uiState.value.objectInfoMap[handle]

                    var resolvedInfo = sessionController.prepareDownloadObjectInfo(
                        objectHandle = handle,
                        isRaf = cachedInfo?.isRaf == true,
                        resizeJpegTo3M = resizePreference
                    ) ?: cachedInfo

                    if (resolvedInfo == null) {
                        markItemStatus(handle, ItemTransferStatus.ERR)
                        errorCount++
                        continue
                    }

                    // Se lo scatto non era ancora indicizzato ed è un RAF su Wi-Fi,
                    // assicura resize=false prima di leggere compressedSize reale.
                    if (cachedInfo == null &&
                        resolvedInfo.isRaf &&
                        resizePreference &&
                        transport is TransportMode.WifiBle
                    ) {
                        resolvedInfo = sessionController.prepareDownloadObjectInfo(
                            objectHandle = handle,
                            isRaf = true,
                            resizeJpegTo3M = false
                        ) ?: resolvedInfo
                    }

                    applyObjectInfo(handle, resolvedInfo)

                    val isRaf = resolvedInfo.isRaf
                    val format = when {
                        isRaf -> DownloadFormat.RAF
                        resizePreference -> DownloadFormat.JPEG_RESIZED
                        else -> DownloadFormat.JPEG_FULL
                    }
                    val captureMs = MediaStoreSaver.parsePtpCaptureDateMillis(resolvedInfo.captureDate)
                    val filename = resolvedInfo.filename

                    _batchProgress.value = BatchProgressUi(
                        currentItemIndex = currentBatchIndex,
                        totalItems = currentBatchTotal,
                        filename = filename,
                        bytesTransferred = 0L,
                        totalBytes = resolvedInfo.compressedSize
                    )

                    try {
                        val useLocalJpegResize = (format == DownloadFormat.JPEG_RESIZED) &&
                            (transport is TransportMode.UsbOtg || !sessionController.capabilities.supportsCameraSideResize)
                        if (useLocalJpegResize) {
                            jpegLocalResizer.resizeAndSave(
                                filename = filename,
                                captureDateMillis = captureMs
                            ) { out ->
                                sessionController.downloadObject(
                                    objectHandle = handle,
                                    filename = filename,
                                    isRaf = false,
                                    resizeJpegTo3M = false,
                                    expectedSize = resolvedInfo.compressedSize,
                                    output = out
                                )
                            }
                        } else {
                            val expectedSizeForValidation = if (format == DownloadFormat.JPEG_RESIZED) {
                                0L
                            } else {
                                resolvedInfo.compressedSize
                            }
                            mediaStoreSaver.savePhotoAtomically(
                                filename = filename,
                                format = format,
                                expectedSize = expectedSizeForValidation,
                                captureDateMillis = captureMs
                            ) { out ->
                                sessionController.downloadObject(
                                    objectHandle = handle,
                                    filename = filename,
                                    isRaf = isRaf,
                                    resizeJpegTo3M = (format == DownloadFormat.JPEG_RESIZED),
                                    expectedSize = resolvedInfo.compressedSize,
                                    output = out
                                )
                            }
                        }

                        markItemStatus(handle, ItemTransferStatus.OK)
                        updateSelectionState(_uiState.value.selectedHandles - handle)
                        if (isRaf) savedRaf++ else savedJpeg++
                    } catch (ce: CancellationException) {
                        cancelled = true
                        throw ce
                    } catch (_: IOException) {
                        markItemStatus(handle, ItemTransferStatus.ERR)
                        errorCount++
                        if (sessionController.state.value is SessionState.Idle ||
                            sessionController.state.value is SessionState.Error
                        ) {
                            break
                        }
                    }
                }
            } catch (_: CancellationException) {
                cancelled = true
            } finally {
                currentBatchIndex = 0
                currentBatchTotal = 0
                _batchProgress.value = null
                _uiState.update {
                    it.copy(
                        isBatchActive = false,
                        batchSummary = BatchSummaryUi(
                            savedJpegCount = savedJpeg,
                            savedRafCount = savedRaf,
                            errorCount = errorCount,
                            cancelled = cancelled
                        )
                    )
                }
            }
        }
    }

    fun cancelBatchDownload() {
        sessionController.cancelActiveTransfer()
        batchJob?.cancel()
    }

    private fun resetCatalogCachesAndState(
        newState: SessionState,
        transport: TransportMode?,
        handles: List<Int>,
        clearItemStatuses: Boolean,
        availableCardSlots: List<Int> = emptyList(),
        activeCardSlot: Int = 0
    ) {
        unsupportedHandles.clear()
        lastPrefetchOrder = emptyList()
        ramCache.clear()
        _thumbnails.clear()
        _uiState.update { current ->
            val displayed = filterAndSortHandles(
                allHandles = handles,
                infoMap = emptyMap(),
                filter = current.activeFilter,
                sortOrder = current.sortOrder,
                unsupported = unsupportedHandles
            )
            current.copy(
                sessionState = newState,
                activeTransport = transport,
                availableCardSlots = availableCardSlots,
                activeCardSlot = activeCardSlot,
                isSwitchingCardSlot = false,
                allHandles = handles,
                displayedHandles = displayed,
                objectInfoMap = emptyMap(),
                selectedHandles = emptySet(),
                selectedJpegCount = 0,
                selectedRafCount = 0,
                itemStatuses = if (clearItemStatuses) emptyMap() else current.itemStatuses,
                isFilterIndexing = false,
                indexedCount = 0,
                isBatchActive = false
            )
        }
    }

    private fun startFilterIndexing(targetFilter: MediaFilter) {
        filterIndexJob?.cancel()
        val handlesToInspect = _uiState.value.allHandles.filter {
            !_uiState.value.objectInfoMap.containsKey(it) && it !in unsupportedHandles
        }
        if (handlesToInspect.isEmpty()) {
            _uiState.update { it.copy(isFilterIndexing = false) }
            recomputeDisplayedHandles()
            return
        }

        _uiState.update { it.copy(isFilterIndexing = true) }
        filterIndexJob = viewModelScope.launch {
            val pending = ArrayList<Pair<Int, NativeObjectInfo>>(FILTER_INDEX_BATCH_SIZE)
            try {
                for (handle in handlesToInspect) {
                    if (_uiState.value.activeFilter != targetFilter) break
                    if (sessionController.isTransferActive) break

                    val info = sessionController.fetchObjectInfo(handle)
                    if (info != null) {
                        pending.add(handle to info)
                        if (pending.size >= FILTER_INDEX_BATCH_SIZE) {
                            applyObjectInfoBatch(pending.toList())
                            pending.clear()
                        }
                    }
                }
            } finally {
                if (pending.isNotEmpty()) {
                    applyObjectInfoBatch(pending.toList())
                }
                _uiState.update { it.copy(isFilterIndexing = false) }
            }
        }
    }

    private fun applyObjectInfo(handle: Int, info: NativeObjectInfo) {
        applyObjectInfoBatch(listOf(handle to info))
    }

    private fun applyObjectInfoBatch(entries: List<Pair<Int, NativeObjectInfo>>) {
        if (entries.isEmpty()) return
        var hasUnsupported = false
        for ((handle, info) in entries) {
            if (!info.isSupportedPhoto) {
                unsupportedHandles.add(handle)
                hasUnsupported = true
            }
        }
        _uiState.update { current ->
            val updatedMap = HashMap<Int, NativeObjectInfo>(current.objectInfoMap.size + entries.size).apply {
                putAll(current.objectInfoMap)
                for ((handle, info) in entries) {
                    put(handle, info)
                }
            }
            val filtered = if (
                current.activeFilter == MediaFilter.ALL &&
                !hasUnsupported &&
                updatedMap.size < current.allHandles.size
            ) {
                current.displayedHandles
            } else {
                filterAndSortHandles(
                    allHandles = current.allHandles,
                    infoMap = updatedMap,
                    filter = current.activeFilter,
                    sortOrder = current.sortOrder,
                    unsupported = unsupportedHandles
                )
            }
            val (jpegs, rafs) = if (current.selectedHandles.isEmpty()) {
                0 to 0
            } else {
                countSelectedTypes(current.selectedHandles, updatedMap)
            }
            current.copy(
                objectInfoMap = updatedMap,
                displayedHandles = filtered,
                indexedCount = updatedMap.size,
                selectedJpegCount = jpegs,
                selectedRafCount = rafs
            )
        }
    }

    private fun recomputeDisplayedHandles() {
        _uiState.update { current ->
            val filtered = filterAndSortHandles(
                allHandles = current.allHandles,
                infoMap = current.objectInfoMap,
                filter = current.activeFilter,
                sortOrder = current.sortOrder,
                unsupported = unsupportedHandles
            )
            current.copy(displayedHandles = filtered)
        }
    }

    private fun updateSelectionState(newSelection: Set<Int>) {
        _uiState.update { current ->
            val (jpegs, rafs) = countSelectedTypes(newSelection, current.objectInfoMap)
            current.copy(
                selectedHandles = newSelection,
                selectedJpegCount = jpegs,
                selectedRafCount = rafs
            )
        }
    }

    private fun markItemStatus(handle: Int, status: ItemTransferStatus) {
        _uiState.update { current ->
            current.copy(itemStatuses = current.itemStatuses + (handle to status))
        }
    }

    private fun activeCacheCameraId(): String {
        val state = _uiState.value
        state.activeProfile?.let { return it.stableCacheCameraId }
        val transport = state.activeTransport
        if (transport is TransportMode.WifiDirect) {
            return CameraProfile.idForWifiDirect(transport.ssid)
        }
        return STABLE_CAMERA_ID
    }

    companion object {
        const val PREFETCH_AHEAD_COUNT = 18
        const val PREFETCH_BEHIND_COUNT = 6
        const val KEY_GALLERY_SORT_ORDER = "gallery_sort_order"
        private const val MAX_THUMB_DIMENSION_PX = 360
        private const val FILTER_INDEX_BATCH_SIZE = 16
        private const val STABLE_CAMERA_ID = CameraProfile.DEFAULT_XT5_CACHE_ID
        private val FILENAME_SEQUENCE_REGEX = Regex("""(\d+)(?!.*\d)""")

        private fun decodeSampledThumbnail(bytes: ByteArray): ImageBitmap? {
            val bounds = BitmapFactory.Options().apply {
                inJustDecodeBounds = true
            }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            val maxDim = maxOf(bounds.outWidth, bounds.outHeight)
            var sampleSize = 1
            if (maxDim > MAX_THUMB_DIMENSION_PX) {
                while ((maxDim / (sampleSize * 2)) >= MAX_THUMB_DIMENSION_PX) {
                    sampleSize *= 2
                }
            }
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sampleSize
                inPreferredConfig = android.graphics.Bitmap.Config.RGB_565
            }
            return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)?.asImageBitmap()
        }

        fun computePrefetchOrder(
            handles: List<Int>,
            firstVisible: Int,
            lastVisible: Int,
            aheadCount: Int = PREFETCH_AHEAD_COUNT,
            behindCount: Int = PREFETCH_BEHIND_COUNT
        ): List<Int> {
            if (handles.isEmpty()) return emptyList()
            val first = firstVisible.coerceIn(0, handles.lastIndex)
            val last = lastVisible.coerceIn(first, handles.lastIndex)

            val result = ArrayList<Int>((last - first + 1) + aheadCount + behindCount)
            for (i in first..last) {
                result.add(handles[i])
            }
            val aheadEnd = minOf(handles.lastIndex, last + aheadCount)
            for (i in (last + 1)..aheadEnd) {
                result.add(handles[i])
            }
            val behindStart = maxOf(0, first - behindCount)
            for (i in (first - 1) downTo behindStart) {
                result.add(handles[i])
            }
            return result
        }

        internal fun filterAndSortHandles(
            allHandles: List<Int>,
            infoMap: Map<Int, NativeObjectInfo>,
            filter: MediaFilter,
            sortOrder: GallerySortOrder,
            unsupported: Set<Int> = emptySet()
        ): List<Int> {
            val filtered = when (filter) {
                MediaFilter.ALL -> allHandles.filter { it !in unsupported }
                MediaFilter.JPEG -> allHandles.filter { infoMap[it]?.isJpeg == true }
                MediaFilter.RAF -> allHandles.filter { infoMap[it]?.isRaf == true }
            }
            return sortHandles(filtered, infoMap, sortOrder)
        }

        internal fun sortHandles(
            handles: List<Int>,
            infoMap: Map<Int, NativeObjectInfo>,
            sortOrder: GallerySortOrder
        ): List<Int> {
            if (handles.size <= 1) return handles

            val timestamps = HashMap<Int, Long>(handles.size)
            for (handle in handles) {
                val dateStr = infoMap[handle]?.captureDate
                val ts = if (!dateStr.isNullOrBlank()) {
                    MediaStoreSaver.parsePtpCaptureDateMillis(dateStr) ?: 0L
                } else {
                    0L
                }
                if (ts <= 0L) {
                    return when (sortOrder) {
                        GallerySortOrder.NEWEST_FIRST -> handles
                        GallerySortOrder.OLDEST_FIRST -> handles.asReversed()
                    }
                }
                timestamps[handle] = ts
            }

            val nativeIndex = HashMap<Int, Int>(handles.size)
            handles.forEachIndexed { index, handle -> nativeIndex[handle] = index }

            val comparator = Comparator<Int> { a, b ->
                val tsA = timestamps[a] ?: 0L
                val tsB = timestamps[b] ?: 0L
                val tsCmp = tsA.compareTo(tsB)
                if (tsCmp != 0) {
                    return@Comparator if (sortOrder == GallerySortOrder.NEWEST_FIRST) -tsCmp else tsCmp
                }

                val infoA = infoMap[a]
                val infoB = infoMap[b]
                val seqA = extractFilenameSequence(infoA?.filename)
                val seqB = extractFilenameSequence(infoB?.filename)
                if (seqA != null && seqB != null && seqA != seqB) {
                    val seqCmp = seqA.compareTo(seqB)
                    return@Comparator if (sortOrder == GallerySortOrder.NEWEST_FIRST) -seqCmp else seqCmp
                }

                val nameCmp = (infoA?.filename ?: "").compareTo(infoB?.filename ?: "", ignoreCase = true)
                if (nameCmp != 0) {
                    return@Comparator if (sortOrder == GallerySortOrder.NEWEST_FIRST) -nameCmp else nameCmp
                }

                val handleCmp = a.compareTo(b)
                if (handleCmp != 0) {
                    return@Comparator if (sortOrder == GallerySortOrder.NEWEST_FIRST) -handleCmp else handleCmp
                }

                val idxA = nativeIndex[a] ?: 0
                val idxB = nativeIndex[b] ?: 0
                if (sortOrder == GallerySortOrder.NEWEST_FIRST) idxA.compareTo(idxB) else idxB.compareTo(idxA)
            }
            return handles.sortedWith(comparator)
        }

        private fun extractFilenameSequence(filename: String?): Long? {
            if (filename.isNullOrBlank()) return null
            val baseName = filename.substringBeforeLast('.')
            return FILENAME_SEQUENCE_REGEX.find(baseName)?.groupValues?.getOrNull(1)?.toLongOrNull()
        }

        private fun countSelectedTypes(
            selected: Set<Int>,
            infoMap: Map<Int, NativeObjectInfo>
        ): Pair<Int, Int> {
            var jpegs = 0
            var rafs = 0
            for (h in selected) {
                val info = infoMap[h]
                if (info?.isRaf == true) {
                    rafs++
                } else {
                    // Considera JPEG finché i metadati non indicano diversamente,
                    // evitando sfarfallii dell'opzione qualità al tocco.
                    jpegs++
                }
            }
            return jpegs to rafs
        }

        fun provideFactory(app: FujiManagerApp): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T {
                    return GalleryViewModel(
                        sessionController = app.sessionController,
                        usbManager = app.usbManager,
                        thumbDiskCache = app.thumbDiskCache,
                        mediaStoreSaver = app.mediaStoreSaver,
                        jpegLocalResizer = app.jpegLocalResizer,
                        updateChecker = app.updateChecker,
                        prefs = app.getSharedPreferences(CameraProfileStore.PREFS_NAME, Context.MODE_PRIVATE)
                    ) as T
                }
            }
    }
}
