package com.fujimanager.session

import com.fujimanager.nativeptp.NativeObjectInfo
import com.fujimanager.nativeptp.NativePtpBridge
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
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class CameraSessionControllerTest {

    private lateinit var ptpExecutor: ExecutorService
    private lateinit var testScope: CoroutineScope
    private lateinit var fakeBle: FakeBleWakeGateway
    private lateinit var fakeWifi: FakeWifiApGateway
    private lateinit var fakeUsb: FakeUsbCameraGateway
    private lateinit var fakeNative: FakeNativePtpBridge
    private lateinit var controller: CameraSessionController

    @Before
    fun setUp() {
        ptpExecutor = Executors.newSingleThreadExecutor()
        testScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        fakeBle = FakeBleWakeGateway()
        fakeWifi = FakeWifiApGateway()
        fakeUsb = FakeUsbCameraGateway()
        fakeNative = FakeNativePtpBridge()
        controller = CameraSessionController(
            bleWakeManager = fakeBle,
            wifiManager = fakeWifi,
            usbManager = fakeUsb,
            nativeBridge = fakeNative,
            externalScope = testScope,
            ptpDispatcher = ptpExecutor.asCoroutineDispatcher(),
            wifiSettlingDelayMs = 0L,
            wifiConnectRetryDelayMs = 0L,
            maxWifiConnectAttempts = 3
        )
    }

    @After
    fun tearDown() {
        testScope.cancel()
        ptpExecutor.shutdownNow()
    }

    @Test
    fun wifiConnectFlowRetriesTcpAndDisconnectsCleanly() = runBlocking {
        fakeNative.failConnectIpAttempts = 1
        fakeNative.handlesToReturn = intArrayOf(103, 102, 101)

        val observedStates = mutableListOf<SessionState>()
        val collectJob = launch(Dispatchers.Unconfined) {
            controller.state.collect { observedStates.add(it) }
        }

        controller.connectWifi(cameraMacAddress = "AA:BB:CC:DD:EE:FF", resizeForMobile = true)

        assertEquals(1, fakeBle.wakeCalls)
        assertEquals(1, fakeWifi.joinCalls)
        assertEquals(true, fakeWifi.lastIsHidden)
        assertEquals(2, fakeNative.connectIpCalls)
        assertEquals(1, fakeNative.openSessionCalls)
        assertEquals(false, fakeNative.lastOpenIsUsbMode)
        assertEquals(true, fakeNative.lastOpenResizeForMobile)

        val ready = controller.state.value as SessionState.Ready
        assertTrue(ready.transport is TransportMode.WifiBle)
        assertEquals(listOf(103, 102, 101), ready.objectHandles)

        assertTrue(observedStates.any { it == SessionState.BleConnecting })
        assertTrue(observedStates.any { it == SessionState.BleWifiWake })
        assertTrue(observedStates.any { it == SessionState.WifiJoining })
        assertTrue(observedStates.any { it is SessionState.PtpHandshaking })

        controller.disconnect()
        collectJob.cancel()

        assertEquals(SessionState.Idle, controller.state.value)
        assertEquals(1, fakeNative.closeSessionCalls)
        assertEquals(1, fakeNative.destroyCalls)
        assertEquals(1, fakeWifi.releaseCalls)
        assertEquals(1, fakeBle.closeCalls)
    }

    @Test
    fun usbConnectFlowBypassesBleAndWifiCompletely() = runBlocking {
        fakeNative.handlesToReturn = intArrayOf(202, 201)

        controller.connectUsb(deviceName = "/dev/bus/usb/001/002")

        assertEquals(0, fakeBle.wakeCalls)
        assertEquals(0, fakeWifi.joinCalls)
        assertEquals(1, fakeUsb.openCalls)
        assertEquals(1, fakeNative.connectUsbCalls)
        assertEquals(1, fakeNative.openSessionCalls)
        assertEquals(true, fakeNative.lastOpenIsUsbMode)
        assertEquals(false, fakeNative.lastOpenResizeForMobile)

        val ready = controller.state.value as SessionState.Ready
        assertTrue(ready.transport is TransportMode.UsbOtg)
        assertEquals(listOf(202, 201), ready.objectHandles)
    }

    @Test
    fun suddenUsbDetachDuringTransferTriggersImmediateKillAndCleanTeardown() = runBlocking {
        fakeNative.handlesToReturn = intArrayOf(501)
        fakeNative.partialPayload = ByteArray(1024) { 0x5A }
        fakeNative.blockInPartialObject = true

        controller.connectUsb("/dev/bus/usb/001/002")

        val out = ByteArrayOutputStream()
        var downloadException: Throwable? = null
        val downloadJob = launch(Dispatchers.Default) {
            try {
                controller.downloadObject(
                    objectHandle = 501,
                    filename = "DSCF0501.RAF",
                    isRaf = true,
                    resizeJpegTo3M = false,
                    expectedSize = 1024L,
                    output = out
                )
            } catch (t: Throwable) {
                downloadException = t
            }
        }

        assertTrue(fakeNative.partialEnteredLatch.await(3, TimeUnit.SECONDS))
        assertTrue(controller.isTransferActive)

        // Simula scollegamento fisico improvviso del cavo USB-C
        fakeUsb.simulateDetached()

        downloadJob.join()
        assertNotNull(downloadException)
        assertTrue(downloadException is IOException)
        assertTrue(fakeNative.detachedNotified)

        // Attende il completamento di teardownInternal su externalScope
        val deadline = System.currentTimeMillis() + 3000L
        while (controller.state.value != SessionState.Idle && System.currentTimeMillis() < deadline) {
            Thread.sleep(10)
        }

        assertEquals(SessionState.Idle, controller.state.value)
        assertFalse(controller.isTransferActive)
        assertEquals(1, fakeNative.closeSessionCalls)
        assertEquals(1, fakeNative.destroyCalls)
        assertEquals(1, fakeUsb.releaseCalls)
    }

    @Test
    fun highPriorityDownloadBlocksLowPriorityAndRetriesChunkOnce() = runBlocking {
        fakeNative.handlesToReturn = intArrayOf(10, 9)
        fakeNative.partialPayload = ByteArray(4096) { (it % 251).toByte() }
        fakeNative.failPartialAttemptsBeforeSuccess = 1
        fakeNative.blockInPartialObject = true

        controller.connectWifi("AA:BB:CC:DD:EE:FF", resizeForMobile = true)

        val out = ByteArrayOutputStream()
        val downloadJob = launch(Dispatchers.Default) {
            controller.downloadObject(
                objectHandle = 10,
                filename = "DSCF0010.JPG",
                isRaf = false,
                resizeJpegTo3M = false,
                expectedSize = 4096L,
                output = out
            )
        }

        assertTrue(fakeNative.partialEnteredLatch.await(3, TimeUnit.SECONDS))
        assertTrue(controller.isTransferActive)

        // Mentre HIGH è attivo, LOW (fetchObjectInfo / fetchThumb) deve saltare subito
        assertNull(controller.fetchObjectInfo(9))
        assertNull(controller.fetchThumb(9))
        assertEquals(0, fakeNative.getObjectInfoCalls)
        assertEquals(0, fakeNative.getThumbCalls)

        fakeNative.allowPartialProceedLatch.countDown()
        downloadJob.join()

        assertFalse(controller.isTransferActive)
        assertArrayEquals(fakeNative.partialPayload, out.toByteArray())
        assertEquals(2, fakeNative.getPartialObjectCalls) // 1 fallito + 1 retry riuscito

        // A fine trasferimento, LOW riprende normalmente
        assertNotNull(controller.fetchObjectInfo(9))
        assertNotNull(controller.fetchThumb(9))
        assertEquals(1, fakeNative.getObjectInfoCalls)
        assertEquals(1, fakeNative.getThumbCalls)
    }

    @Test
    fun resizeToggleInvokedOnlyOnWifiJpegChangesAndNeverOnUsbOrRaf() = runBlocking {
        fakeNative.handlesToReturn = intArrayOf(1, 2)
        fakeNative.partialPayload = ByteArray(512) { 0x11 }

        // 1. Sessione Wi-Fi inizializzata con resizeForMobile = true
        controller.connectWifi("AA:BB:CC:DD:EE:FF", resizeForMobile = true)

        // JPEG con 3M (già true -> nessuna chiamata extra)
        controller.downloadObject(1, "A.JPG", isRaf = false, resizeJpegTo3M = true, expectedSize = 512L, ByteArrayOutputStream())
        assertEquals(0, fakeNative.setResizeCalls.size)

        // RAF non deve mai toccare nativeSetResizeForMobile
        controller.downloadObject(2, "A.RAF", isRaf = true, resizeJpegTo3M = false, expectedSize = 512L, ByteArrayOutputStream())
        assertEquals(0, fakeNative.setResizeCalls.size)

        // JPEG Full-Res (cambia da true a false -> 1 chiamata)
        controller.downloadObject(1, "A.JPG", isRaf = false, resizeJpegTo3M = false, expectedSize = 512L, ByteArrayOutputStream())
        assertEquals(listOf(false), fakeNative.setResizeCalls)

        // JPEG Full-Res di nuovo (già false -> nessuna chiamata)
        controller.downloadObject(1, "A.JPG", isRaf = false, resizeJpegTo3M = false, expectedSize = 512L, ByteArrayOutputStream())
        assertEquals(listOf(false), fakeNative.setResizeCalls)

        controller.disconnect()

        // 2. Sessione USB-C OTG: zero chiamate anche alternando resizeJpegTo3M
        fakeNative.setResizeCalls.clear()
        controller.connectUsb("/dev/bus/usb/001/002")
        controller.downloadObject(1, "A.JPG", isRaf = false, resizeJpegTo3M = true, expectedSize = 512L, ByteArrayOutputStream())
        controller.downloadObject(1, "A.JPG", isRaf = false, resizeJpegTo3M = false, expectedSize = 512L, ByteArrayOutputStream())
        assertTrue(fakeNative.setResizeCalls.isEmpty())
    }

    @Test
    fun wifiTcpFailureWithActiveVpnIncludesVpnHint() = runBlocking {
        fakeWifi.vpnActive = true
        fakeNative.failConnectIpAttempts = 10

        controller.connectWifi(cameraMacAddress = "AA:BB:CC:DD:EE:FF", resizeForMobile = true)

        val error = controller.state.value as SessionState.Error
        assertTrue(error.message.contains("VPN", ignoreCase = true))
        assertEquals(1, fakeWifi.releaseCalls)
        assertEquals(1, fakeBle.closeCalls)
    }

    @Test
    fun wifiDirectSkipsBleAndTransitionsThroughWifiJoiningToReady() = runBlocking {
        fakeNative.handlesToReturn = intArrayOf(401, 400)
        val observed = mutableListOf<SessionState>()
        val job = launch(Dispatchers.Unconfined) {
            controller.state.collect { observed.add(it) }
        }

        controller.connectWifiDirect(
            ssid = "FUJIFILM-X-T3-1234",
            passphrase = null,
            isHidden = false,
            resizeForMobile = true
        )
        job.cancel()

        assertEquals(0, fakeBle.wakeCalls)
        assertEquals(1, fakeWifi.joinCalls)
        assertEquals(false, fakeWifi.lastIsHidden)
        assertEquals(1, fakeNative.openSessionCalls)
        assertFalse(observed.any { it == SessionState.BleConnecting || it == SessionState.BleWifiWake })
        assertTrue(observed.any { it == SessionState.WifiJoining })
        val ready = controller.state.value as SessionState.Ready
        assertTrue(ready.transport is TransportMode.WifiDirect)
        assertEquals(listOf(401, 400), ready.objectHandles)
    }

    @Test
    fun wifiResizeUnsupportedFlipsCapabilityToLocalFallbackWithoutBreakingDownload() = runBlocking {
        fakeNative.handlesToReturn = intArrayOf(77)
        fakeNative.partialPayload = ByteArray(256) { 0x42 }
        fakeNative.resizeModeStatusToReturn = NativePtpBridge.RESIZE_STATUS_UNSUPPORTED

        controller.connectWifi(cameraMacAddress = "AA:BB:CC:DD:EE:FF", resizeForMobile = false)
        assertTrue(controller.capabilities.supportsCameraSideResize)

        val info = controller.prepareDownloadObjectInfo(
            objectHandle = 77,
            isRaf = false,
            resizeJpegTo3M = true
        )
        assertNotNull(info)
        assertFalse(controller.capabilities.supportsCameraSideResize)

        val out = ByteArrayOutputStream()
        val downloaded = controller.downloadObject(
            objectHandle = 77,
            filename = "DSCF0077.JPG",
            isRaf = false,
            resizeJpegTo3M = false,
            expectedSize = 256L,
            output = out
        )
        assertEquals(256L, downloaded)
        assertArrayEquals(fakeNative.partialPayload, out.toByteArray())
    }

    private class FakeBleWakeGateway : BleWakeGateway {
        var wakeCalls = 0
        var closeCalls = 0

        override suspend fun wakeCameraWifi(
            cameraMacAddress: String,
            onWakeStarted: () -> Unit
        ): CameraWifiCredentials {
            wakeCalls++
            onWakeStarted()
            return CameraWifiCredentials(ssid = "FUJIFILM-X-T5", passphrase = "secret")
        }

        override fun close() {
            closeCalls++
        }
    }

    private class FakeWifiApGateway : WifiApGateway {
        var joinCalls = 0
        var releaseCalls = 0
        var lastIsHidden: Boolean? = null
        var vpnActive: Boolean = false

        override val isVpnActive: Boolean
            get() = vpnActive

        override suspend fun joinCameraAp(
            ssid: String,
            passphrase: String?,
            bssid: String?,
            isHidden: Boolean,
            onNetworkLost: () -> Unit
        ): BoundWifiSession {
            joinCalls++
            lastIsHidden = isHidden
            return BoundWifiSession(networkHandle = 42L, ssid = ssid)
        }

        override fun release() {
            releaseCalls++
        }
    }

    private class FakeUsbCameraGateway : UsbCameraGateway {
        override val attachedCamera = kotlinx.coroutines.flow.MutableStateFlow<UsbCameraInfo?>(null)
        var openCalls = 0
        var releaseCalls = 0
        private var detachedCallback: (() -> Unit)? = null

        override suspend fun openAndClaim(
            deviceName: String,
            onDetached: () -> Unit
        ): UsbConnectionHandle {
            openCalls++
            detachedCallback = onDetached
            return UsbConnectionHandle(
                deviceName = deviceName,
                productName = "X-T5",
                vendorId = TransportMode.FUJIFILM_VENDOR_ID,
                productId = 0x02F3,
                fileDescriptor = 77,
                bulkInAddress = 0x81,
                bulkOutAddress = 0x02,
                intInAddress = 0x83,
                maxPacketSize = 512
            )
        }

        fun simulateDetached() {
            detachedCallback?.invoke()
        }

        override fun release() {
            releaseCalls++
            detachedCallback = null
        }
    }

    private class FakeNativePtpBridge : NativePtpBridge {
        var failConnectIpAttempts = 0
        var connectIpCalls = 0
        var connectUsbCalls = 0
        var openSessionCalls = 0
        var closeSessionCalls = 0
        var destroyCalls = 0
        var getObjectInfoCalls = 0
        var getThumbCalls = 0
        var getPartialObjectCalls = 0
        var failPartialAttemptsBeforeSuccess = 0
        var blockInPartialObject = false

        var lastOpenIsUsbMode: Boolean? = null
        var lastOpenResizeForMobile: Boolean? = null
        val setResizeCalls = mutableListOf<Boolean>()
        var resizeModeStatusToReturn: Int = NativePtpBridge.RESIZE_STATUS_OK

        var handlesToReturn: IntArray = intArrayOf()
        var partialPayload: ByteArray = ByteArray(0)

        @Volatile
        var detachedNotified = false

        @Volatile
        var cancelled = false

        val partialEnteredLatch = CountDownLatch(1)
        val allowPartialProceedLatch = CountDownLatch(1)

        override fun nativeCreate(): Long = 1001L

        override fun nativeDestroy(sessionPtr: Long) {
            destroyCalls++
        }

        override fun nativeConnectIp(
            sessionPtr: Long,
            ip: String,
            port: Int,
            netHandle: Long,
            connectTimeoutMs: Int,
            ioTimeoutMs: Int
        ): Boolean {
            connectIpCalls++
            return connectIpCalls > failConnectIpAttempts
        }

        override fun nativeConnectUsb(
            sessionPtr: Long,
            usbFd: Int,
            bulkInEp: Int,
            bulkOutEp: Int,
            intInEp: Int,
            maxPacketSize: Int
        ): Boolean {
            connectUsbCalls++
            return true
        }

        override fun nativeOpenSessionAndInit(
            sessionPtr: Long,
            isUsbMode: Boolean,
            resizeForMobile: Boolean
        ): Boolean {
            openSessionCalls++
            lastOpenIsUsbMode = isUsbMode
            lastOpenResizeForMobile = resizeForMobile
            return true
        }

        override fun nativeSetResizeForMobile(sessionPtr: Long, enabled: Boolean): Boolean {
            setResizeCalls.add(enabled)
            return resizeModeStatusToReturn >= 0
        }

        override fun nativeSetResizeModeStatus(sessionPtr: Long, enabled: Boolean): Int {
            setResizeCalls.add(enabled)
            return resizeModeStatusToReturn
        }

        override fun nativeListObjectHandles(sessionPtr: Long): IntArray = handlesToReturn

        override fun nativeGetObjectInfo(sessionPtr: Long, objectHandle: Int): NativeObjectInfo {
            getObjectInfoCalls++
            return NativeObjectInfo(
                objectHandle = objectHandle,
                storageId = 0x10000001,
                objectFormat = NativeObjectInfo.PTP_OF_EXIF_JPEG,
                compressedSize = 1024L,
                filename = "DSCF%04d.JPG".format(objectHandle),
                captureDate = "20261201T130000",
                imageWidth = 7728,
                imageHeight = 5152,
                thumbCompressedSize = 4096
            )
        }

        override fun nativeGetThumb(sessionPtr: Long, objectHandle: Int): ByteArray {
            getThumbCalls++
            return byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte())
        }

        override fun nativeGetPartialObject(
            sessionPtr: Long,
            objectHandle: Int,
            offset: Long,
            maxBytes: Int,
            outBuffer: ByteArray
        ): Int {
            getPartialObjectCalls++
            partialEnteredLatch.countDown()
            if (blockInPartialObject) {
                allowPartialProceedLatch.await(5, TimeUnit.SECONDS)
            }
            if (detachedNotified) return -11
            if (cancelled) return -9
            if (getPartialObjectCalls <= failPartialAttemptsBeforeSuccess) {
                return -5 // PTP_IO_ERR transitorio
            }
            val off = offset.toInt()
            if (off >= partialPayload.size) return 0
            val len = minOf(maxBytes, partialPayload.size - off)
            System.arraycopy(partialPayload, off, outBuffer, 0, len)
            return len
        }

        override fun nativeCloseSession(sessionPtr: Long): Boolean {
            closeSessionCalls++
            return true
        }

        override fun nativeCancelActiveTransfer(sessionPtr: Long, cancelled: Boolean) {
            this.cancelled = cancelled
            if (cancelled) {
                allowPartialProceedLatch.countDown()
            }
        }

        override fun nativeNotifyTransportDetached(sessionPtr: Long) {
            detachedNotified = true
            allowPartialProceedLatch.countDown()
        }
    }
}
