package com.fujimanager.transport

import androidx.compose.runtime.Immutable
import java.util.Locale

enum class BleProtocolVariant {
    AUTO,
    XAPP_SECURE,
    LEGACY_CAMERA_REMOTE
}

enum class CameraPreferredMode {
    WIFI_BLE,
    WIFI_DIRECT
}

@Immutable
data class CameraCapabilities(
    val supportsCameraSideResize: Boolean = true,
    val bleVariant: BleProtocolVariant = BleProtocolVariant.AUTO
)

@Immutable
data class CameraProfile(
    val cameraId: String,
    val displayName: String,
    val macAddress: String? = null,
    val lastWifiSsid: String? = null,
    val lastWifiPassphrase: String? = null,
    val lastWifiHidden: Boolean = false,
    val preferredMode: CameraPreferredMode = CameraPreferredMode.WIFI_BLE,
    val detectedBleVariant: BleProtocolVariant = BleProtocolVariant.AUTO
) {
    /**
     * Chiave stabile per `ThumbDiskCache`: mantiene `"FUJIFILM_X-T5"` per la X-T5
     * così le miniature già salvate su disco restano valide senza riscaricarle.
     */
    val stableCacheCameraId: String
        get() = if (FujifilmModelMatcher.isXt5Name(displayName) ||
            FujifilmModelMatcher.isXt5Name(lastWifiSsid)
        ) {
            DEFAULT_XT5_CACHE_ID
        } else {
            cameraId
        }

    companion object {
        const val DEFAULT_XT5_CACHE_ID: String = "FUJIFILM_X-T5"

        fun idForMac(macAddress: String): String =
            "ble_${macAddress.trim().uppercase(Locale.ROOT)}"

        fun idForWifiDirect(ssid: String): String =
            "wifi_${ssid.trim().uppercase(Locale.ROOT)}"
    }
}

object FujifilmModelMatcher {
    private val MODEL_REGEX = Regex("""(?:^|[\s_-])(?:FUJIFILM|GFX|X100|X-[A-Z0-9]+|X[THSEM]\d+)""")

    fun isFujifilmCameraName(rawName: String?): Boolean {
        if (rawName.isNullOrBlank()) return false
        val upper = rawName.trim().uppercase(Locale.ROOT)
        return MODEL_REGEX.containsMatchIn(upper)
    }

    fun isXt5Name(rawName: String?): Boolean {
        if (rawName.isNullOrBlank()) return false
        val upper = rawName.trim().uppercase(Locale.ROOT)
        return upper.contains("X-T5") || upper.contains("XT5")
    }
}
