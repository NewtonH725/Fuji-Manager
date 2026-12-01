package com.fujimanager.nativeptp

/**
 * Contratto testabile per il bridge nativo PTP/Fujifilm.
 */
interface NativePtpBridge {
    fun nativeCreate(): Long

    fun nativeDestroy(sessionPtr: Long)

    fun nativeConnectIp(
        sessionPtr: Long,
        ip: String,
        port: Int,
        netHandle: Long,
        connectTimeoutMs: Int,
        ioTimeoutMs: Int
    ): Boolean

    fun nativeConnectUsb(
        sessionPtr: Long,
        usbFd: Int,
        bulkInEp: Int,
        bulkOutEp: Int,
        intInEp: Int,
        maxPacketSize: Int
    ): Boolean

    fun nativeOpenSessionAndInit(
        sessionPtr: Long,
        isUsbMode: Boolean,
        resizeForMobile: Boolean
    ): Boolean

    fun nativeSetResizeForMobile(
        sessionPtr: Long,
        enabled: Boolean
    ): Boolean

    fun nativeListObjectHandles(sessionPtr: Long): IntArray?

    fun nativeGetObjectInfo(
        sessionPtr: Long,
        objectHandle: Int
    ): NativeObjectInfo?

    fun nativeGetThumb(
        sessionPtr: Long,
        objectHandle: Int
    ): ByteArray?

    fun nativeGetPartialObject(
        sessionPtr: Long,
        objectHandle: Int,
        offset: Long,
        maxBytes: Int,
        outBuffer: ByteArray
    ): Int

    fun nativeCloseSession(sessionPtr: Long): Boolean

    fun nativeCancelActiveTransfer(
        sessionPtr: Long,
        cancelled: Boolean
    )

    fun nativeNotifyTransportDetached(sessionPtr: Long)

    fun nativeGetLastDiagnostic(sessionPtr: Long): String? = null

    companion object {
        const val PARTIAL_OBJECT_CHUNK_SIZE: Int = 0x100000 // 1 MiB
        const val DEFAULT_CAMERA_IP: String = "192.168.0.1"
        const val DEFAULT_CAMERA_PORT: Int = 55740
        const val DEFAULT_CONNECT_TIMEOUT_MS: Int = 4000
        const val DEFAULT_IO_TIMEOUT_MS: Int = 6000
    }
}

/**
 * Bridge JNI sincrono verso la libreria nativa `fujijni` (libfuji + libpict).
 *
 * Tutte le chiamate su una stessa sessione (`sessionPtr`) DEVONO essere serializzate
 * da `CameraSessionController` su un singolo thread/dispatcher (`limitedParallelism(1)`),
 * fatta eccezione per `nativeCancelActiveTransfer` e `nativeNotifyTransportDetached`
 * che operano su flag atomici/kill-switch per interrompere I/O bloccati.
 */
object FujiNativeBridge : NativePtpBridge {
    const val PARTIAL_OBJECT_CHUNK_SIZE: Int = NativePtpBridge.PARTIAL_OBJECT_CHUNK_SIZE
    const val DEFAULT_CAMERA_IP: String = NativePtpBridge.DEFAULT_CAMERA_IP
    const val DEFAULT_CAMERA_PORT: Int = NativePtpBridge.DEFAULT_CAMERA_PORT
    const val DEFAULT_CONNECT_TIMEOUT_MS: Int = NativePtpBridge.DEFAULT_CONNECT_TIMEOUT_MS
    const val DEFAULT_IO_TIMEOUT_MS: Int = NativePtpBridge.DEFAULT_IO_TIMEOUT_MS

    init {
        System.loadLibrary("fujijni")
    }

    override external fun nativeCreate(): Long

    override external fun nativeDestroy(sessionPtr: Long)

    override external fun nativeConnectIp(
        sessionPtr: Long,
        ip: String,
        port: Int,
        netHandle: Long,
        connectTimeoutMs: Int,
        ioTimeoutMs: Int
    ): Boolean

    override external fun nativeConnectUsb(
        sessionPtr: Long,
        usbFd: Int,
        bulkInEp: Int,
        bulkOutEp: Int,
        intInEp: Int,
        maxPacketSize: Int
    ): Boolean

    override external fun nativeOpenSessionAndInit(
        sessionPtr: Long,
        isUsbMode: Boolean,
        resizeForMobile: Boolean
    ): Boolean

    override external fun nativeSetResizeForMobile(
        sessionPtr: Long,
        enabled: Boolean
    ): Boolean

    override external fun nativeListObjectHandles(sessionPtr: Long): IntArray?

    override external fun nativeGetObjectInfo(
        sessionPtr: Long,
        objectHandle: Int
    ): NativeObjectInfo?

    override external fun nativeGetThumb(
        sessionPtr: Long,
        objectHandle: Int
    ): ByteArray?

    override external fun nativeGetPartialObject(
        sessionPtr: Long,
        objectHandle: Int,
        offset: Long,
        maxBytes: Int,
        outBuffer: ByteArray
    ): Int

    override external fun nativeCloseSession(sessionPtr: Long): Boolean

    override external fun nativeCancelActiveTransfer(
        sessionPtr: Long,
        cancelled: Boolean
    )

    override external fun nativeNotifyTransportDetached(sessionPtr: Long)

    override external fun nativeGetLastDiagnostic(sessionPtr: Long): String?
}
