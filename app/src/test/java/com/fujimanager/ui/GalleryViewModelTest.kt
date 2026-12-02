package com.fujimanager.ui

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

    private fun waitUntil(timeoutMs: Long = 3000L, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition() && System.currentTimeMillis() < deadline) {
            Thread.sleep(10)
        }
        assertTrue("Condition timed out", condition())
    }
}
