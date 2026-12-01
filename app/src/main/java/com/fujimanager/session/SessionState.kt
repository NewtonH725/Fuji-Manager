package com.fujimanager.session

import com.fujimanager.transport.TransportMode

/**
 * Stato unificato della sessione fotocamera (Wi-Fi BLE e USB-C OTG).
 */
sealed interface SessionState {
    data object Idle : SessionState

    data object BleConnecting : SessionState

    data object BleWifiWake : SessionState

    data object WifiJoining : SessionState

    data object UsbConnecting : SessionState

    data class PtpHandshaking(
        val transport: TransportMode
    ) : SessionState

    data class Ready(
        val transport: TransportMode,
        val objectHandles: List<Int>
    ) : SessionState

    data class Transferring(
        val transport: TransportMode,
        val objectHandle: Int,
        val filename: String,
        val bytesTransferred: Long,
        val totalBytes: Long
    ) : SessionState

    data object Disconnecting : SessionState

    data class Error(
        val message: String,
        val transport: TransportMode? = null
    ) : SessionState
}
