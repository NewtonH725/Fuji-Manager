package com.fujimanager.transport

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Build
import android.util.Log
import androidx.compose.runtime.Immutable
import androidx.core.content.ContextCompat
import com.fujimanager.diagnostics.SessionLogBuffer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeout
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Metadati di una fotocamera Fujifilm collegata via USB-C OTG.
 */
@Immutable
data class UsbCameraInfo(
    val deviceName: String,
    val productName: String,
    val vendorId: Int,
    val productId: Int
)

/**
 * Connessione USB Host aperta e claimata, pronta per il trasporto nativo C.
 */
data class UsbConnectionHandle(
    val deviceName: String,
    val productName: String,
    val vendorId: Int,
    val productId: Int,
    val fileDescriptor: Int,
    val bulkInAddress: Int,
    val bulkOutAddress: Int,
    val intInAddress: Int,
    val maxPacketSize: Int
)

/**
 * Contratto per la gestione USB-C OTG Fujifilm.
 */
interface UsbCameraGateway {
    val attachedCamera: StateFlow<UsbCameraInfo?>

    suspend fun openAndClaim(
        deviceName: String,
        onDetached: () -> Unit
    ): UsbConnectionHandle

    fun release()
}

/**
 * Gestore USB Host per Fujifilm (Vendor ID `0x04CB` = 1227, classe Still Image/PTP `6`).
 */
class CameraUsbManager(
    context: Context,
    private val logBuffer: SessionLogBuffer? = null
) : UsbCameraGateway {

    private val appContext = context.applicationContext
    private val usbManager =
        appContext.getSystemService(UsbManager::class.java)
            ?: error("UsbManager non disponibile")

    private val _attachedCamera = MutableStateFlow<UsbCameraInfo?>(null)
    override val attachedCamera: StateFlow<UsbCameraInfo?> = _attachedCamera.asStateFlow()

    private class ActiveUsbConnection(
        val deviceName: String,
        val connection: UsbDeviceConnection,
        val usbInterface: UsbInterface,
        val onDetached: () -> Unit,
        val detachedFired: AtomicBoolean = AtomicBoolean(false)
    )

    private val activeConnection = AtomicReference<ActiveUsbConnection?>(null)
    private val permissionAction = "${appContext.packageName}.USB_PERMISSION"

    private val usbEventsReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val device = extractUsbDevice(intent)
            when (intent.action) {
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                    if (device != null && isSupportedFujifilmPtpDevice(device)) {
                        Log.d(TAG, "USB Fujifilm attached: ${device.deviceName}")
                        logBuffer?.log(
                            "USB",
                            "Attached VID=0x%04X PID=0x%04X dev=${device.deviceName} name=${device.productName ?: "unknown"}"
                                .format(device.vendorId, device.productId)
                        )
                        _attachedCamera.value = device.toInfo()
                    } else {
                        if (device != null) {
                            logBuffer?.log(
                                "USB",
                                "Attached non-PTP USB VID=0x%04X PID=0x%04X dev=${device.deviceName}"
                                    .format(device.vendorId, device.productId)
                            )
                        }
                        refreshAttachedCamera()
                    }
                }
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    val detachedName = device?.deviceName
                    logBuffer?.log("USB", "Detached event dev=${detachedName ?: "unknown"}")
                    val active = activeConnection.get()
                    if (active != null && (detachedName == null || detachedName == active.deviceName)) {
                        if (active.detachedFired.compareAndSet(false, true)) {
                            Log.w(TAG, "Active USB camera detached: ${active.deviceName}")
                            logBuffer?.log("USB", "Active USB camera detached: ${active.deviceName}")
                            active.onDetached()
                        }
                    }
                    refreshAttachedCamera()
                }
            }
        }
    }

    init {
        refreshAttachedCamera()
        val filter = IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        ContextCompat.registerReceiver(
            appContext,
            usbEventsReceiver,
            filter,
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
    }

    fun refreshAttachedCamera() {
        val found = usbManager.deviceList.values
            .firstOrNull { isSupportedFujifilmPtpDevice(it) }
            ?.toInfo()
        _attachedCamera.value = found
    }

    override suspend fun openAndClaim(
        deviceName: String,
        onDetached: () -> Unit
    ): UsbConnectionHandle {
        release()

        val device = usbManager.deviceList[deviceName]
            ?: usbManager.deviceList.values.firstOrNull { isSupportedFujifilmPtpDevice(it) }
            ?: throw IOException("Nessuna fotocamera Fujifilm USB rilevata ($deviceName)")

        if (!isSupportedFujifilmPtpDevice(device)) {
            throw IOException("Dispositivo USB non compatibile PTP/Still Image (${device.vendorId})")
        }

        val ptpInterface = findStillImageInterface(device)
            ?: throw IOException("Interfaccia Still Image/PTP (classe 6) non trovata")

        logBuffer?.log(
            "USB",
            "Device VID=0x%04X PID=0x%04X dev=${device.deviceName} ifId=${ptpInterface.id} ifClass=${ptpInterface.interfaceClass}"
                .format(device.vendorId, device.productId)
        )

        val alreadyPermitted = usbManager.hasPermission(device)
        if (!alreadyPermitted) {
            val permStartNs = System.nanoTime()
            val granted = requestRuntimePermission(device)
            val permElapsedMs = SessionLogBuffer.elapsedMsSince(permStartNs)
            val finalPerm = granted && usbManager.hasPermission(device)
            logBuffer?.log("USB", "USB permission dialog result=$finalPerm (${permElapsedMs}ms)")
            if (!finalPerm) {
                throw SecurityException("Permesso USB negato per ${device.productName ?: device.deviceName}")
            }
        } else {
            logBuffer?.log("USB", "USB permission already granted")
        }

        var bulkIn: UsbEndpoint? = null
        var bulkOut: UsbEndpoint? = null
        var intIn: UsbEndpoint? = null
        for (i in 0 until ptpInterface.endpointCount) {
            val ep = ptpInterface.getEndpoint(i)
            when (ep.type) {
                UsbConstants.USB_ENDPOINT_XFER_BULK -> {
                    if (ep.direction == UsbConstants.USB_DIR_IN && bulkIn == null) {
                        bulkIn = ep
                    } else if (ep.direction == UsbConstants.USB_DIR_OUT && bulkOut == null) {
                        bulkOut = ep
                    }
                }
                UsbConstants.USB_ENDPOINT_XFER_INT -> {
                    if (ep.direction == UsbConstants.USB_DIR_IN && intIn == null) {
                        intIn = ep
                    }
                }
            }
        }

        val inEp = bulkIn ?: throw IOException("Endpoint USB BULK IN mancante")
        val outEp = bulkOut ?: throw IOException("Endpoint USB BULK OUT mancante")
        val maxPacket = maxOf(inEp.maxPacketSize, outEp.maxPacketSize, 512)
        logBuffer?.log(
            "USB",
            "Endpoints bulkIn=0x%02X bulkOut=0x%02X intIn=0x%02X maxPkt=%d"
                .format(inEp.address, outEp.address, intIn?.address ?: 0, maxPacket)
        )

        val connection = usbManager.openDevice(device)
            ?: run {
                logBuffer?.log("USB", "openDevice() returned null")
                throw IOException("openDevice() fallito per ${device.deviceName}")
            }

        val claimed = connection.claimInterface(ptpInterface, true)
        logBuffer?.log("USB", "claimInterface(id=${ptpInterface.id}, force=true) -> $claimed")
        if (!claimed) {
            runCatching { connection.close() }
            throw IOException("claimInterface() fallito per interfaccia Still Image")
        }

        val fd = connection.fileDescriptor
        logBuffer?.log("USB", "Opened USB fd=$fd")
        if (fd < 0) {
            runCatching { connection.releaseInterface(ptpInterface) }
            runCatching { connection.close() }
            throw IOException("File descriptor USB non valido ($fd)")
        }

        val active = ActiveUsbConnection(
            deviceName = device.deviceName,
            connection = connection,
            usbInterface = ptpInterface,
            onDetached = onDetached
        )
        activeConnection.set(active)

        val productLabel = device.productName?.takeIf { it.isNotBlank() } ?: "Fujifilm Camera"
        return UsbConnectionHandle(
            deviceName = device.deviceName,
            productName = productLabel,
            vendorId = device.vendorId,
            productId = device.productId,
            fileDescriptor = fd,
            bulkInAddress = inEp.address,
            bulkOutAddress = outEp.address,
            intInAddress = intIn?.address ?: 0,
            maxPacketSize = maxPacket
        )
    }

    override fun release() {
        val active = activeConnection.getAndSet(null) ?: return
        active.detachedFired.set(true)
        logBuffer?.log("USB", "release() dev=${active.deviceName}")
        runCatching { active.connection.releaseInterface(active.usbInterface) }
        runCatching { active.connection.close() }
    }

    private suspend fun requestRuntimePermission(device: UsbDevice): Boolean {
        val resultDeferred = CompletableDeferred<Boolean>()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action != permissionAction) return
                val target = extractUsbDevice(intent)
                if (target == null || target.deviceName == device.deviceName) {
                    val grantedExtra = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    resultDeferred.complete(grantedExtra || usbManager.hasPermission(device))
                }
            }
        }

        // RECEIVER_EXPORTED necessario su Android 14+ perché il dialog di sistema invia il PendingIntent
        ContextCompat.registerReceiver(
            appContext,
            receiver,
            IntentFilter(permissionAction),
            ContextCompat.RECEIVER_EXPORTED
        )

        return try {
            val permissionIntent = Intent(permissionAction).apply {
                setPackage(appContext.packageName)
            }
            val pendingIntent = PendingIntent.getBroadcast(
                appContext,
                0,
                permissionIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
            )
            usbManager.requestPermission(device, pendingIntent)
            withTimeout(PERMISSION_TIMEOUT_MS) {
                resultDeferred.await()
            }
        } finally {
            runCatching { appContext.unregisterReceiver(receiver) }
        }
    }

    @Suppress("DEPRECATION")
    private fun extractUsbDevice(intent: Intent): UsbDevice? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
        } else {
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
        }
    }

    private fun UsbDevice.toInfo(): UsbCameraInfo = UsbCameraInfo(
        deviceName = deviceName,
        productName = productName?.takeIf { it.isNotBlank() } ?: "Fujifilm X-T5 (USB)",
        vendorId = vendorId,
        productId = productId
    )

    companion object {
        private const val TAG = "CameraUsbManager"
        private const val PERMISSION_TIMEOUT_MS = 30_000L

        fun isSupportedFujifilmPtpDevice(device: UsbDevice): Boolean {
            return device.vendorId == TransportMode.FUJIFILM_VENDOR_ID &&
                findStillImageInterface(device) != null
        }

        private fun findStillImageInterface(device: UsbDevice): UsbInterface? {
            for (i in 0 until device.interfaceCount) {
                val intf = device.getInterface(i)
                if (intf.interfaceClass == UsbConstants.USB_CLASS_STILL_IMAGE) {
                    return intf
                }
            }
            return null
        }
    }
}
