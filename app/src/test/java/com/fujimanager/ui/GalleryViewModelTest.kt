package com.fujimanager.ui

import android.content.SharedPreferences
import androidx.compose.ui.graphics.ImageBitmap
import com.fujimanager.nativeptp.NativeObjectInfo
import com.fujimanager.nativeptp.NativePtpBridge
import com.fujimanager.session.CameraSessionController
import com.fujimanager.session.SessionState
import com.fujimanager.storage.JpegLocalResizer
import com.fujimanager.storage.MediaStoreSaver
import com.fujimanager.storage.ThumbDiskCache
import com.fujimanager.transport.BleWakeGateway
import com.fujimanager.transport.BoundWifiSession
import com.fujimanager.transport.CameraWifiCredentials
import com.fujimanager.transport.TransportMode
import com.fujimanager.transport.UsbCameraGateway
import com.fujimanager.transport.UsbCameraInfo
import com.fujimanager.transport.UsbConnectionHandle
import com.fujimanager.transport.WifiApGateway
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

@OptIn(ExperimentalCoroutinesApi::class)
class GalleryViewModelTest {

    @Rule
    @JvmField
    val tempFolder = TemporaryFolder()

    private lateinit var mainExecutor: ExecutorService
    private lateinit var ptpExecutor: ExecutorService
    private lateinit var testScope: CoroutineScope

    @Before
    fun setUp() {
        mainExecutor = Executors.newSingleThreadExecutor()
        ptpExecutor = Executors.newSingleThreadExecutor()
        Dispatchers.setMain(mainExecutor.asCoroutineDispatcher())
        testScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
        testScope.cancel()
        mainExecutor.shutdownNow()
        ptpExecutor.shutdownNow()
    }

    @Test
    fun computePrefetchOrderPrioritizesVisibleThenAhead18ThenBehind6() {
        val handles = (100 downTo 50).toList() // 51 elementi
        val ordered = GalleryViewModel.computePrefetchOrder(
            handles = handles,
            firstVisible = 10,
            lastVisible = 12
        )

        // Visibili: 10..12 -> handles 90, 89, 88
        assertEquals(listOf(90, 89, 88), ordered.subList(0, 3))
        // Avanti (+18): 13..30 -> 18 elementi
        assertEquals((87 downTo 70).toList(), ordered.subList(3, 21))
        // Indietro (-6): 9..4 -> 6 elementi
        assertEquals((91..96).toList(), ordered.subList(21, 27))
        assertEquals(3 + 18 + 6, ordered.size)
    }

    @Test
    fun filterIndexingAndMixedSelectionCountWorkAcrossTransports() = runBlocking {
        val fakeBridge = object : NativePtpBridge {
            override fun nativeCreate(): Long = 1L
            override fun nativeDestroy(sessionPtr: Long) {}
            override fun nativeConnectIp(
                sessionPtr: Long,
                ip: String,
                port: Int,
                netHandle: Long,
                connectTimeoutMs: Int,
                ioTimeoutMs: Int
            ): Boolean = true

            override fun nativeConnectUsb(
                sessionPtr: Long,
                usbFd: Int,
                bulkInEp: Int,
                bulkOutEp: Int,
                intInEp: Int,
                maxPacketSize: Int
            ): Boolean = true

            override fun nativeOpenSessionAndInit(
                sessionPtr: Long,
                isUsbMode: Boolean,
                resizeForMobile: Boolean
            ): Boolean = true

            override fun nativeSetResizeForMobile(sessionPtr: Long, enabled: Boolean): Boolean = true
            override fun nativeListObjectHandles(sessionPtr: Long): IntArray = intArrayOf(30, 20, 10)
            override fun nativeGetObjectInfo(sessionPtr: Long, objectHandle: Int): NativeObjectInfo {
                val isRaf = objectHandle == 20
                return NativeObjectInfo(
                    objectHandle = objectHandle,
                    storageId = 0x10000001,
                    objectFormat = if (isRaf) NativeObjectInfo.PTP_OF_FUJI_RAF else NativeObjectInfo.PTP_OF_EXIF_JPEG,
                    compressedSize = 1024L,
                    filename = if (isRaf) "DSCF0020.RAF" else "DSCF00$objectHandle.JPG",
                    captureDate = "20261201T130000",
                    imageWidth = 7728,
                    imageHeight = 5152,
                    thumbCompressedSize = 4096
                )
            }

            override fun nativeGetThumb(sessionPtr: Long, objectHandle: Int): ByteArray =
                byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte())

            override fun nativeGetPartialObject(
                sessionPtr: Long,
                objectHandle: Int,
                offset: Long,
                maxBytes: Int,
                outBuffer: ByteArray
            ): Int = 0

            override fun nativeCloseSession(sessionPtr: Long): Boolean = true
            override fun nativeCancelActiveTransfer(sessionPtr: Long, cancelled: Boolean) {}
            override fun nativeNotifyTransportDetached(sessionPtr: Long) {}
        }

        val fakeUsb = object : UsbCameraGateway {
            override val attachedCamera = MutableStateFlow<UsbCameraInfo?>(
                UsbCameraInfo("/dev/bus/usb/001/002", "X-T5", TransportMode.FUJIFILM_VENDOR_ID, 0x02F3)
            )

            override suspend fun openAndClaim(deviceName: String, onDetached: () -> Unit): UsbConnectionHandle =
                UsbConnectionHandle(deviceName, "X-T5", TransportMode.FUJIFILM_VENDOR_ID, 0x02F3, 55, 0x81, 0x02, 0x83, 512)

            override fun release() {}
        }

        val fakeBle = object : BleWakeGateway {
            override suspend fun wakeCameraWifi(cameraMacAddress: String, onWakeStarted: () -> Unit) =
                CameraWifiCredentials("XT5", "pass")

            override fun close() {}
        }

        val fakeWifi = object : WifiApGateway {
            override suspend fun joinCameraAp(
                ssid: String,
                passphrase: String?,
                bssid: String?,
                isHidden: Boolean,
                onNetworkLost: () -> Unit
            ) = BoundWifiSession(1L, ssid)

            override fun release() {}
        }

        val controller = CameraSessionController(
            bleWakeManager = fakeBle,
            wifiManager = fakeWifi,
            usbManager = fakeUsb,
            nativeBridge = fakeBridge,
            externalScope = testScope,
            ptpDispatcher = ptpExecutor.asCoroutineDispatcher(),
            wifiSettlingDelayMs = 0L,
            wifiConnectRetryDelayMs = 0L
        )

        val saver = MediaStoreSaver(contentResolver = null)
        val resizer = JpegLocalResizer(tempFolder.newFolder("resize"), saver)
        val thumbCache = ThumbDiskCache(tempFolder.newFolder("thumbs"))

        val vm = GalleryViewModel(
            sessionController = controller,
            usbManager = fakeUsb,
            thumbDiskCache = thumbCache,
            mediaStoreSaver = saver,
            jpegLocalResizer = resizer,
            decodeThumbnail = { ImageBitmap(4, 4) }
        )

        controller.connectUsb("/dev/bus/usb/001/002")
        waitUntil { vm.uiState.value.sessionState is SessionState.Ready }
        assertEquals(listOf(30, 20, 10), vm.uiState.value.allHandles)

        // Attiva filtro RAW -> indicizza e mostra solo handle 20
        vm.setFilter(MediaFilter.RAF)
        waitUntil { !vm.uiState.value.isFilterIndexing && vm.uiState.value.displayedHandles == listOf(20) }
        assertEquals(listOf(20), vm.uiState.value.displayedHandles)

        // Torna a Tutti e seleziona 1 JPEG (30) + 1 RAW (20)
        vm.setFilter(MediaFilter.ALL)
        vm.toggleSelection(30)
        vm.toggleSelection(20)
        waitUntil { vm.uiState.value.selectedJpegCount == 1 && vm.uiState.value.selectedRafCount == 1 }
        assertEquals(1, vm.uiState.value.selectedJpegCount)
        assertEquals(1, vm.uiState.value.selectedRafCount)

        // Solo RAW -> selectedJpegCount = 0
        vm.toggleSelection(30)
        assertEquals(0, vm.uiState.value.selectedJpegCount)
        assertEquals(1, vm.uiState.value.selectedRafCount)
        assertTrue(vm.uiState.value.attachedUsbCamera != null)
    }

    @Test
    fun sortHandlesOrdersByTimestampAndBurstTieBreakersAndFallbackWithoutTimestamps() {
        val handles = listOf(10, 20, 30, 40)
        fun fakeInfo(handle: Int, filename: String, captureDate: String) = NativeObjectInfo(
            objectHandle = handle,
            storageId = 0x10000001,
            objectFormat = NativeObjectInfo.PTP_OF_EXIF_JPEG,
            compressedSize = 100L,
            filename = filename,
            captureDate = captureDate,
            imageWidth = 6000,
            imageHeight = 4000,
            thumbCompressedSize = 4096
        )

        val fullInfo = mapOf(
            10 to fakeInfo(10, "DSCF0001.JPG", "20261201T100000"),
            20 to fakeInfo(20, "DSCF0002.JPG", "20261201T100000"),
            30 to fakeInfo(30, "DSCF0003.JPG", "20261201T100005"),
            40 to fakeInfo(40, "DSCF0004.JPG", "20261130T235959")
        )

        // Più recenti: prima 10:00:05 (30), poi raffica 10:00:00 con DSCF0002 (20) > DSCF0001 (10), infine giorno precedente (40)
        assertEquals(
            listOf(30, 20, 10, 40),
            GalleryViewModel.sortHandles(handles, fullInfo, GallerySortOrder.NEWEST_FIRST)
        )
        // Meno recenti: ordine inverso esatto
        assertEquals(
            listOf(40, 10, 20, 30),
            GalleryViewModel.sortHandles(handles, fullInfo, GallerySortOrder.OLDEST_FIRST)
        )

        // Fallback senza timestamp: preserva ordine nativo fotocamera (più recenti = lista nativa, meno recenti = inversa)
        val cameraHandles = listOf(103, 102, 101)
        assertEquals(
            listOf(103, 102, 101),
            GalleryViewModel.sortHandles(cameraHandles, emptyMap(), GallerySortOrder.NEWEST_FIRST)
        )
        assertEquals(
            listOf(101, 102, 103),
            GalleryViewModel.sortHandles(cameraHandles, emptyMap(), GallerySortOrder.OLDEST_FIRST)
        )

        // Metadati parziali (lazy load in corso): nessuno spostamento improvviso di griglia
        val partialInfo = mapOf(102 to fakeInfo(102, "DSCF0102.JPG", "20261201T100000"))
        assertEquals(
            listOf(103, 102, 101),
            GalleryViewModel.sortHandles(cameraHandles, partialInfo, GallerySortOrder.NEWEST_FIRST)
        )
        assertEquals(
            listOf(101, 102, 103),
            GalleryViewModel.sortHandles(cameraHandles, partialInfo, GallerySortOrder.OLDEST_FIRST)
        )
    }

    @Test
    fun toggleSortOrderPersistsPreferenceAndPreservesSelectionByHandle() = runBlocking {
        val fakeBridge = object : NativePtpBridge {
            override fun nativeCreate(): Long = 1L
            override fun nativeDestroy(sessionPtr: Long) {}
            override fun nativeConnectIp(
                sessionPtr: Long,
                ip: String,
                port: Int,
                netHandle: Long,
                connectTimeoutMs: Int,
                ioTimeoutMs: Int
            ): Boolean = true

            override fun nativeConnectUsb(
                sessionPtr: Long,
                usbFd: Int,
                bulkInEp: Int,
                bulkOutEp: Int,
                intInEp: Int,
                maxPacketSize: Int
            ): Boolean = true

            override fun nativeOpenSessionAndInit(
                sessionPtr: Long,
                isUsbMode: Boolean,
                resizeForMobile: Boolean
            ): Boolean = true

            override fun nativeSetResizeForMobile(sessionPtr: Long, enabled: Boolean): Boolean = true
            override fun nativeListObjectHandles(sessionPtr: Long): IntArray = intArrayOf(30, 20, 10)
            override fun nativeGetObjectInfo(sessionPtr: Long, objectHandle: Int): NativeObjectInfo =
                NativeObjectInfo(
                    objectHandle = objectHandle,
                    storageId = 0x10000001,
                    objectFormat = NativeObjectInfo.PTP_OF_EXIF_JPEG,
                    compressedSize = 1000L,
                    filename = "DSCF00$objectHandle.JPG",
                    captureDate = "20261201T1200$objectHandle",
                    imageWidth = 7728,
                    imageHeight = 5152,
                    thumbCompressedSize = 4096
                )

            override fun nativeGetThumb(sessionPtr: Long, objectHandle: Int): ByteArray =
                byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte())

            override fun nativeGetPartialObject(
                sessionPtr: Long,
                objectHandle: Int,
                offset: Long,
                maxBytes: Int,
                outBuffer: ByteArray
            ): Int = 0

            override fun nativeCloseSession(sessionPtr: Long): Boolean = true
            override fun nativeCancelActiveTransfer(sessionPtr: Long, cancelled: Boolean) {}
            override fun nativeNotifyTransportDetached(sessionPtr: Long) {}
        }

        val fakeUsb = object : UsbCameraGateway {
            override val attachedCamera = MutableStateFlow<UsbCameraInfo?>(
                UsbCameraInfo("/dev/bus/usb/001/002", "X-T5", TransportMode.FUJIFILM_VENDOR_ID, 0x02F3)
            )

            override suspend fun openAndClaim(deviceName: String, onDetached: () -> Unit): UsbConnectionHandle =
                UsbConnectionHandle(deviceName, "X-T5", TransportMode.FUJIFILM_VENDOR_ID, 0x02F3, 55, 0x81, 0x02, 0x83, 512)

            override fun release() {}
        }

        val fakeBle = object : BleWakeGateway {
            override suspend fun wakeCameraWifi(cameraMacAddress: String, onWakeStarted: () -> Unit) =
                CameraWifiCredentials("XT5", "pass")

            override fun close() {}
        }

        val fakeWifi = object : WifiApGateway {
            override suspend fun joinCameraAp(
                ssid: String,
                passphrase: String?,
                bssid: String?,
                isHidden: Boolean,
                onNetworkLost: () -> Unit
            ) = BoundWifiSession(1L, ssid)

            override fun release() {}
        }

        val controller = CameraSessionController(
            bleWakeManager = fakeBle,
            wifiManager = fakeWifi,
            usbManager = fakeUsb,
            nativeBridge = fakeBridge,
            externalScope = testScope,
            ptpDispatcher = ptpExecutor.asCoroutineDispatcher(),
            wifiSettlingDelayMs = 0L,
            wifiConnectRetryDelayMs = 0L
        )

        val prefs = InMemorySharedPreferences()
        val saver = MediaStoreSaver(contentResolver = null)
        val resizer = JpegLocalResizer(tempFolder.newFolder("resize2"), saver)
        val thumbCache = ThumbDiskCache(tempFolder.newFolder("thumbs2"))

        val vm = GalleryViewModel(
            sessionController = controller,
            usbManager = fakeUsb,
            thumbDiskCache = thumbCache,
            mediaStoreSaver = saver,
            jpegLocalResizer = resizer,
            prefs = prefs,
            decodeThumbnail = { ImageBitmap(4, 4) }
        )

        controller.connectUsb("/dev/bus/usb/001/002")
        waitUntil { vm.uiState.value.sessionState is SessionState.Ready }
        assertEquals(GallerySortOrder.NEWEST_FIRST, vm.uiState.value.sortOrder)
        assertEquals(listOf(30, 20, 10), vm.uiState.value.displayedHandles)

        // Seleziona handle 30, poi inverti l'ordinamento
        vm.toggleSelection(30)
        vm.toggleSortOrder()

        assertEquals(GallerySortOrder.OLDEST_FIRST, vm.uiState.value.sortOrder)
        assertEquals(listOf(10, 20, 30), vm.uiState.value.displayedHandles)
        assertEquals(setOf(30), vm.uiState.value.selectedHandles)
        assertEquals(
            GallerySortOrder.OLDEST_FIRST.name,
            prefs.getString(GalleryViewModel.KEY_GALLERY_SORT_ORDER, null)
        )

        // Verifica ripristino preferenza in una nuova istanza di ViewModel
        val vmRestored = GalleryViewModel(
            sessionController = controller,
            usbManager = fakeUsb,
            thumbDiskCache = thumbCache,
            mediaStoreSaver = saver,
            jpegLocalResizer = resizer,
            prefs = prefs,
            decodeThumbnail = { ImageBitmap(4, 4) }
        )
        assertEquals(GallerySortOrder.OLDEST_FIRST, vmRestored.uiState.value.sortOrder)
    }

    @Test
    fun switchCardSlotReloadsHandlesAndClearsVolatileCachesEvenWithIdenticalHandles() = runBlocking {
        var activeSlot = 1
        val fakeBridge = object : NativePtpBridge {
            override fun nativeCreate(): Long = 1L
            override fun nativeDestroy(sessionPtr: Long) {}
            override fun nativeConnectIp(
                sessionPtr: Long,
                ip: String,
                port: Int,
                netHandle: Long,
                connectTimeoutMs: Int,
                ioTimeoutMs: Int
            ): Boolean = true

            override fun nativeConnectUsb(
                sessionPtr: Long,
                usbFd: Int,
                bulkInEp: Int,
                bulkOutEp: Int,
                intInEp: Int,
                maxPacketSize: Int
            ): Boolean = true

            override fun nativeOpenSessionAndInit(
                sessionPtr: Long,
                isUsbMode: Boolean,
                resizeForMobile: Boolean
            ): Boolean = true

            override fun nativeSetResizeForMobile(sessionPtr: Long, enabled: Boolean): Boolean = true
            override fun nativeListObjectHandles(sessionPtr: Long): IntArray = intArrayOf(3, 2, 1)
            override fun nativeGetObjectInfo(sessionPtr: Long, objectHandle: Int): NativeObjectInfo {
                val isRaf = activeSlot == 1
                return NativeObjectInfo(
                    objectHandle = objectHandle,
                    storageId = 0x10000000 + activeSlot,
                    objectFormat = if (isRaf) NativeObjectInfo.PTP_OF_FUJI_RAF else NativeObjectInfo.PTP_OF_EXIF_JPEG,
                    compressedSize = 2000L,
                    filename = if (isRaf) "DSCF000$objectHandle.RAF" else "DSCF000$objectHandle.JPG",
                    captureDate = "20261202T120000",
                    imageWidth = 7728,
                    imageHeight = 5152,
                    thumbCompressedSize = 4096
                )
            }

            override fun nativeGetThumb(sessionPtr: Long, objectHandle: Int): ByteArray =
                byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte())

            override fun nativeGetPartialObject(
                sessionPtr: Long,
                objectHandle: Int,
                offset: Long,
                maxBytes: Int,
                outBuffer: ByteArray
            ): Int = 0

            override fun nativeCloseSession(sessionPtr: Long): Boolean = true
            override fun nativeCancelActiveTransfer(sessionPtr: Long, cancelled: Boolean) {}
            override fun nativeNotifyTransportDetached(sessionPtr: Long) {}
            override fun nativeGetAvailableCardSlots(sessionPtr: Long): IntArray = intArrayOf(1, 2)
            override fun nativeGetActiveCardSlot(sessionPtr: Long): Int = activeSlot
            override fun nativeSwitchCardSlot(sessionPtr: Long, slotId: Int): Boolean {
                activeSlot = slotId
                return true
            }
        }

        val fakeUsb = object : UsbCameraGateway {
            override val attachedCamera = MutableStateFlow<UsbCameraInfo?>(
                UsbCameraInfo("/dev/bus/usb/001/002", "X-T5", TransportMode.FUJIFILM_VENDOR_ID, 0x02F3)
            )

            override suspend fun openAndClaim(deviceName: String, onDetached: () -> Unit): UsbConnectionHandle =
                UsbConnectionHandle(deviceName, "X-T5", TransportMode.FUJIFILM_VENDOR_ID, 0x02F3, 55, 0x81, 0x02, 0x83, 512)

            override fun release() {}
        }

        val fakeBle = object : BleWakeGateway {
            override suspend fun wakeCameraWifi(cameraMacAddress: String, onWakeStarted: () -> Unit) =
                CameraWifiCredentials("XT5", "pass")

            override fun close() {}
        }

        val fakeWifi = object : WifiApGateway {
            override suspend fun joinCameraAp(
                ssid: String,
                passphrase: String?,
                bssid: String?,
                isHidden: Boolean,
                onNetworkLost: () -> Unit
            ) = BoundWifiSession(1L, ssid)

            override fun release() {}
        }

        val controller = CameraSessionController(
            bleWakeManager = fakeBle,
            wifiManager = fakeWifi,
            usbManager = fakeUsb,
            nativeBridge = fakeBridge,
            externalScope = testScope,
            ptpDispatcher = ptpExecutor.asCoroutineDispatcher(),
            wifiSettlingDelayMs = 0L,
            wifiConnectRetryDelayMs = 0L
        )

        val saver = MediaStoreSaver(contentResolver = null)
        val resizer = JpegLocalResizer(tempFolder.newFolder("resize_slot"), saver)
        val thumbCache = ThumbDiskCache(tempFolder.newFolder("thumbs_slot"))

        val vm = GalleryViewModel(
            sessionController = controller,
            usbManager = fakeUsb,
            thumbDiskCache = thumbCache,
            mediaStoreSaver = saver,
            jpegLocalResizer = resizer,
            decodeThumbnail = { ImageBitmap(4, 4) }
        )

        controller.connectUsb("/dev/bus/usb/001/002")
        waitUntil { vm.uiState.value.sessionState is SessionState.Ready }
        assertEquals(listOf(1, 2), vm.uiState.value.availableCardSlots)
        assertEquals(1, vm.uiState.value.activeCardSlot)

        vm.toggleSelection(3)
        waitUntil { vm.uiState.value.objectInfoMap[3]?.isRaf == true }

        // Passa allo Slot 2 (stessi handle 3,2,1 ma file JPEG) -> azzera selezione/cache e aggiorna activeCardSlot
        vm.switchCardSlot(2)
        waitUntil { vm.uiState.value.activeCardSlot == 2 && !vm.uiState.value.isSwitchingCardSlot }
        assertTrue(vm.uiState.value.selectedHandles.isEmpty())
        waitUntil { vm.uiState.value.objectInfoMap[3]?.isJpeg == true }
    }

    private class InMemorySharedPreferences : SharedPreferences {
        private val data = LinkedHashMap<String, Any?>()

        override fun getAll(): MutableMap<String, *> = HashMap(data)
        override fun getString(key: String?, defValue: String?): String? =
            (data[key] as? String) ?: defValue
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? = defValues
        override fun getInt(key: String?, defValue: Int): Int = (data[key] as? Int) ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = (data[key] as? Long) ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = (data[key] as? Float) ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = (data[key] as? Boolean) ?: defValue
        override fun contains(key: String?): Boolean = data.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}

        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = LinkedHashMap<String, Any?>()
            private var clearAll = false

            override fun putString(key: String?, value: String?): SharedPreferences.Editor {
                if (key != null) pending[key] = value
                return this
            }

            override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor = this
            override fun putInt(key: String?, value: Int): SharedPreferences.Editor = this
            override fun putLong(key: String?, value: Long): SharedPreferences.Editor = this
            override fun putFloat(key: String?, value: Float): SharedPreferences.Editor = this
            override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor = this
            override fun remove(key: String?): SharedPreferences.Editor {
                if (key != null) pending[key] = null
                return this
            }

            override fun clear(): SharedPreferences.Editor {
                clearAll = true
                return this
            }

            override fun commit(): Boolean {
                apply()
                return true
            }

            override fun apply() {
                if (clearAll) data.clear()
                for ((k, v) in pending) {
                    if (v == null) data.remove(k) else data[k] = v
                }
            }
        }
    }

    private fun waitUntil(timeoutMs: Long = 3000L, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition() && System.currentTimeMillis() < deadline) {
            Thread.sleep(10)
        }
        assertTrue("Condition timed out", condition())
    }
}
