package com.fujimanager.transport

import androidx.compose.runtime.Immutable
import java.time.ZonedDateTime
import java.util.UUID

/**
 * Credenziali Wi-Fi dell'Access Point esposte via BLE GATT dalla fotocamera Fujifilm.
 */
@Immutable
data class CameraWifiCredentials(
    val ssid: String,
    val passphrase: String?,
    val bssid: String? = null,
    val isHidden: Boolean = !passphrase.isNullOrEmpty(),
    val detectedVariant: BleProtocolVariant = BleProtocolVariant.XAPP_SECURE
)

data class GattSubscriptionSpec(
    val name: String,
    val serviceUuid: UUID,
    val characteristicUuid: UUID,
    val required: Boolean = false
)

/**
 * Costanti e helper del protocollo BLE GATT Fujifilm estratti da
 * `third_party/libfuji/lib/bluetooth.c` e `gkoh/furble`.
 */
object FujiBleProtocol {
    val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    // Generic Access
    val SVC_GENERIC_ACCESS_UUID: UUID = UUID.fromString("00001800-0000-1000-8000-00805f9b34fb")
    val CHR_DEVICE_NAME_UUID: UUID = UUID.fromString("00002a00-0000-1000-8000-00805f9b34fb")

    // Pairing sicuro (XApp / X-Processor 5)
    val SVC_SECURE_PAIR_UUID: UUID = UUID.fromString("123d8f06-62a1-4935-9322-833c531ee225")
    val CHR_SECURE_STATUS_UUID: UUID = UUID.fromString("f557d96b-8284-4667-8793-b971c1deca2a")

    // Pairing legacy / identificazione client
    val SVC_PAIR_UUID: UUID = UUID.fromString("91f1de68-dff6-466e-8b65-ff13b0f16fb8")
    val CHR_PAIR_UUID: UUID = UUID.fromString("aba356eb-9633-4e60-b73f-f52516dbd671")
    val CHR_IDEN_UUID: UUID = UUID.fromString("85b9163e-62d1-49ff-a6f5-054b4630d4a1")

    // Servizio NOT3
    val SVC_NOT3_UUID: UUID = UUID.fromString("804daa8e-ffeb-4ab3-8e75-6edd7303208d")
    val CHR_NOT3_UUID: UUID = UUID.fromString("7170fd5a-56d9-4c19-b043-7a7047d8e1a0")

    // Servizio notifiche & credenziali Wi-Fi (NOTX_SVC_UUID)
    val SVC_NOTX_UUID: UUID = UUID.fromString("4e941240-d01d-46b9-a5ea-67636806830b")
    val CHR_WIFI_SSID_UUID: UUID = UUID.fromString("bf6dc9cf-3606-4ec9-a4c8-d77576e93ea4")
    val CHR_WIFI_PASSWORD_UUID: UUID = UUID.fromString("e809256a-915c-4967-92e8-53b7d4cad213")
    val CHR_NOT5_UUID: UUID = UUID.fromString("75823784-fbb7-4b71-abae-cd9a34072e3c")
    val CHR_NOT7_UUID: UUID = UUID.fromString("aab609c4-94dd-4d89-bc60-665d5090b828")
    val CHR_NOT8_UUID: UUID = UUID.fromString("2a125640-706d-4dd1-b420-c0f4ab93c361")
    val CHR_WIFI_READY_STATUS_UUID: UUID = UUID.fromString("82a9f452-c5ce-4ef5-8203-3fc9a47f8171")
    val CHR_NOT10_UUID: UUID = UUID.fromString("deef7187-3f43-4364-9e22-11a8c8a15951")
    val CHR_GEOTAG_SYNC_INTERVAL_UUID: UUID = UUID.fromString("c95d91ae-b247-4d6d-8661-7dd5d6a0f85b")

    // Servizio timestamp (quando arriva notifica su CHR_NOT1_UUID)
    val SVC_UNKNOWN3_UUID: UUID = UUID.fromString("e872b11f-d526-4ae1-9bb4-89a99d48fa59")
    val CHR_UNKNOWN_TIME_UUID: UUID = UUID.fromString("b9bfd37f-ccad-4d36-a1ee-018e792b3edf")

    // Servizio sottoscrizioni stato AP Wi-Fi & geotag
    val SVC_CONF_UUID: UUID = UUID.fromString("4c0020fe-f3b6-40de-acc9-77d129067b14")
    val CHR_WIFI_AP_STATE_IND_UUID: UUID = UUID.fromString("a68e3f66-0fcc-4395-8d4c-aa980b5877fa")
    val CHR_IND2_UUID: UUID = UUID.fromString("bd17ba04-b76b-4892-a545-b73ba1f74dae")
    val CHR_NOT1_UUID: UUID = UUID.fromString("f9150137-5d40-4801-a8dc-f7fc5b01da50")
    val CHR_IND3_UUID: UUID = UUID.fromString("049ec406-ef75-4205-a390-08fe209c51f0")
    val CHR_NOT6_UUID: UUID = UUID.fromString("e6692c5c-b7cd-44f4-95fc-eda07ce32560")
    val CHR_GEOTAG_UPDATE_UUID: UUID = UUID.fromString("ad06c7b7-f41a-46f4-a29a-712055319122")

    // Servizio trigger Wi-Fi & shutter
    val SVC_SHUTTER_UUID: UUID = UUID.fromString("6514eb81-4e8f-458d-aa2a-e691336cdfac")
    val CHR_SHUTTER_UUID: UUID = UUID.fromString("7fcf49c6-4ff0-4777-a03d-1a79166af7a8")
    val CHR_WIFI_TRIGGER_UUID: UUID = UUID.fromString("600655e6-3637-42f1-8fb2-44efc5c63b13")

    // Ordine esatto delle sottoscrizioni XApp da third_party/libfuji/lib/bluetooth.c:579-593
    val XAPP_SUBSCRIPTIONS: List<GattSubscriptionSpec> = listOf(
        GattSubscriptionSpec("IND1 (AP state)", SVC_CONF_UUID, CHR_WIFI_AP_STATE_IND_UUID, required = true),
        GattSubscriptionSpec("IND2", SVC_CONF_UUID, CHR_IND2_UUID),
        GattSubscriptionSpec("NOT1 (config/time)", SVC_CONF_UUID, CHR_NOT1_UUID),
        GattSubscriptionSpec("GEOTAG_UPDATE", SVC_CONF_UUID, CHR_GEOTAG_UPDATE_UUID),
        GattSubscriptionSpec("NOT3", SVC_NOT3_UUID, CHR_NOT3_UUID),
        GattSubscriptionSpec("NOT4 (Wi-Fi SSID)", SVC_NOTX_UUID, CHR_WIFI_SSID_UUID),
        GattSubscriptionSpec("NOT5", SVC_NOTX_UUID, CHR_NOT5_UUID),
        GattSubscriptionSpec("NOT6", SVC_CONF_UUID, CHR_NOT6_UUID),
        GattSubscriptionSpec("NOT7", SVC_NOTX_UUID, CHR_NOT7_UUID),
        GattSubscriptionSpec("NOT8", SVC_NOTX_UUID, CHR_NOT8_UUID),
        GattSubscriptionSpec("NOT9 (Wi-Fi ready)", SVC_NOTX_UUID, CHR_WIFI_READY_STATUS_UUID),
        GattSubscriptionSpec("NOT10", SVC_NOTX_UUID, CHR_NOT10_UUID),
        GattSubscriptionSpec("GEOTAG_SYNC_INTERVAL", SVC_NOTX_UUID, CHR_GEOTAG_SYNC_INTERVAL_UUID)
    )

    // Sottoscrizioni Camera Remote legacy da third_party/libfuji/lib/bluetooth.c:622-630
    val LEGACY_SUBSCRIPTIONS: List<GattSubscriptionSpec> = listOf(
        GattSubscriptionSpec("NOT4 (Wi-Fi SSID)", SVC_NOTX_UUID, CHR_WIFI_SSID_UUID),
        GattSubscriptionSpec("IND1 (AP state)", SVC_CONF_UUID, CHR_WIFI_AP_STATE_IND_UUID),
        GattSubscriptionSpec("IND2", SVC_CONF_UUID, CHR_IND2_UUID),
        GattSubscriptionSpec("NOT1", SVC_CONF_UUID, CHR_NOT1_UUID),
        GattSubscriptionSpec("GEOTAG_UPDATE", SVC_CONF_UUID, CHR_GEOTAG_UPDATE_UUID),
        GattSubscriptionSpec("IND3", SVC_CONF_UUID, CHR_IND3_UUID)
    )

    val WIFI_TRIGGER_XAPP_PAYLOAD: ByteArray = byteArrayOf(0x04, 0x00)
    val WIFI_TRIGGER_LEGACY_PAYLOAD: ByteArray = byteArrayOf(0x03, 0x00)
    val GEOTAG_SYNC_INTERVAL_PAYLOAD: ByteArray = byteArrayOf(0x0A, 0x00) // 10s uint16 LE
    val SHUTTER_CMD_PREFIX: ByteArray = byteArrayOf(0x01, 0x00)
    val SHUTTER_RELEASE_PAYLOAD: ByteArray = byteArrayOf(0x00, 0x00)

    const val SECURE_STATUS_ACK_BYTE: Byte = 0x20
    const val DEFAULT_CLIENT_NAME: String = "FujiManager"

    fun isApStartingIndication(payload: ByteArray): Boolean {
        return payload.isNotEmpty() && payload[0] == 0x02.toByte()
    }

    fun isApReadyIndication(payload: ByteArray): Boolean {
        return payload.isNotEmpty() && payload[0] == 0x01.toByte()
    }

    fun isBleConfiguredNotification(payload: ByteArray): Boolean {
        return payload.size >= 2 && payload[0] == 0x02.toByte() && payload[1] == 0x00.toByte()
    }

    /**
     * Costruisce la struct `fujifilm_time_t` (7 byte packed) richiesta da `CHR_UNKNOWN_TIME_UUID`.
     */
    fun buildCameraTimestampPayload(
        year: Int,
        month: Int,
        day: Int,
        hour: Int,
        minute: Int,
        second: Int
    ): ByteArray {
        val clampedYear = year.coerceIn(0, 65535)
        return byteArrayOf(
            (clampedYear and 0xFF).toByte(),
            ((clampedYear shr 8) and 0xFF).toByte(),
            month.toByte(),
            day.toByte(),
            hour.toByte(),
            minute.toByte(),
            second.toByte()
        )
    }

    fun buildCameraTimestampPayload(now: ZonedDateTime = ZonedDateTime.now()): ByteArray {
        return buildCameraTimestampPayload(
            year = now.year,
            month = now.monthValue,
            day = now.dayOfMonth,
            hour = now.hour,
            minute = now.minute,
            second = now.second
        )
    }

    fun parseCredentialString(bytes: ByteArray): String {
        val nullIndex = bytes.indexOf(0.toByte())
        val slice = if (nullIndex >= 0) bytes.copyOfRange(0, nullIndex) else bytes
        return slice.toString(Charsets.UTF_8).trim()
    }

    /**
     * Decodifica la passphrase WPA2 preservando eventuali spazi interni o laterali
     * e rimuovendo solo eventuali NUL terminator (`0x00`) e `\r`/`\n`.
     */
    fun parsePassphraseString(bytes: ByteArray): String {
        val nullIndex = bytes.indexOf(0.toByte())
        val slice = if (nullIndex >= 0) bytes.copyOfRange(0, nullIndex) else bytes
        return slice.toString(Charsets.UTF_8).trimEnd('\r', '\n')
    }
}
