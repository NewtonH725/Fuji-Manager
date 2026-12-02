package com.fujimanager.transport

/**
 * Modalità di trasporto fisica attiva verso la fotocamera Fujifilm.
 */
sealed interface TransportMode {
    val badgeLabel: String

    data class WifiBle(
        val cameraMacAddress: String
    ) : TransportMode {
        override val badgeLabel: String get() = "Wi-Fi"
    }

    data class WifiDirect(
        val ssid: String,
        val passphrase: String? = null,
        val isHidden: Boolean = false
    ) : TransportMode {
        override val badgeLabel: String get() = "Wi-Fi"
    }

    data class UsbOtg(
        val deviceName: String,
        val productName: String,
        val vendorId: Int = FUJIFILM_VENDOR_ID,
        val productId: Int = 0
    ) : TransportMode {
        override val badgeLabel: String get() = "USB-C"
    }

    companion object {
        const val FUJIFILM_VENDOR_ID: Int = 0x04CB // 1227
    }
}
