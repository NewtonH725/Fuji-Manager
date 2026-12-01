package com.fujimanager.transport

import java.util.UUID

/**
 * Credenziali Wi-Fi dell'Access Point esposte via BLE GATT dalla fotocamera Fujifilm.
 */
data class CameraWifiCredentials(
    val ssid: String,
    val passphrase: String?,
    val bssid: String? = null
)

/**
 * Costanti e helper del protocollo BLE GATT Fujifilm estratti da
 * `third_party/libfuji/lib/bluetooth.c`.
 *
 * I dettagli specifici del firmware Fujifilm X-T5 (dispositivo già bondato in Android)
 * sono isolati qui e marcati con `TODO_VERIFY_WITH_BTSNOOP`.
 */
object FujiBleProtocol {
    val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    // Pairing sicuro (XApp / X-Processor 5)
    val SVC_SECURE_PAIR_UUID: UUID = UUID.fromString("123d8f06-62a1-4935-9322-833c531ee225")
    val CHR_SECURE_STATUS_UUID: UUID = UUID.fromString("f557d96b-8284-4667-8793-b971c1deca2a")

    // Pairing legacy / identificazione client
    val SVC_PAIR_UUID: UUID = UUID.fromString("91f1de68-dff6-466e-8b65-ff13b0f16fb8")
    val CHR_IDEN_UUID: UUID = UUID.fromString("85b9163e-62d1-49ff-a6f5-054b4630d4a1")

    // Servizio notifiche & credenziali Wi-Fi
    val SVC_NOTX_UUID: UUID = UUID.fromString("4e941240-d01d-46b9-a5ea-67636806830b")
    val CHR_WIFI_SSID_UUID: UUID = UUID.fromString("bf6dc9cf-3606-4ec9-a4c8-d77576e93ea4")
    val CHR_WIFI_PASSWORD_UUID: UUID = UUID.fromString("e809256a-915c-4967-92e8-53b7d4cad213")
    val CHR_WIFI_READY_STATUS_UUID: UUID = UUID.fromString("82a9f452-c5ce-4ef5-8203-3fc9a47f8171")

    // Servizio sottoscrizioni stato AP Wi-Fi
    val SVC_CONF_UUID: UUID = UUID.fromString("4c0020fe-f3b6-40de-acc9-77d129067b14")
    val CHR_WIFI_AP_STATE_IND_UUID: UUID = UUID.fromString("a68e3f66-0fcc-4395-8d4c-aa980b5877fa")
    val CHR_IND2_UUID: UUID = UUID.fromString("bd17ba04-b76b-4892-a545-b73ba1f74dae")
    val CHR_NOT1_UUID: UUID = UUID.fromString("f9150137-5d40-4801-a8dc-f7fc5b01da50")

    // Servizio trigger Wi-Fi & shutter
    val SVC_SHUTTER_UUID: UUID = UUID.fromString("6514eb81-4e8f-458d-aa2a-e691336cdfac")
    val CHR_SHUTTER_UUID: UUID = UUID.fromString("7fcf49c6-4ff0-4777-a03d-1a79166af7a8")
    val CHR_WIFI_TRIGGER_UUID: UUID = UUID.fromString("600655e6-3637-42f1-8fb2-44efc5c63b13")

    // TODO_VERIFY_WITH_BTSNOOP: su X-T5 in modalità XApp il trigger Wi-Fi usa {0x04, 0x00}
    // (legacy CR usa {0x03, 0x00}).
    val WIFI_TRIGGER_XAPP_PAYLOAD: ByteArray = byteArrayOf(0x04, 0x00)
    val SHUTTER_CMD_PREFIX: ByteArray = byteArrayOf(0x01, 0x00)
    val SHUTTER_RELEASE_PAYLOAD: ByteArray = byteArrayOf(0x00, 0x00)

    // TODO_VERIFY_WITH_BTSNOOP: byte[3] = 0x20 su CHR_SECURE_STATUS_UUID durante handshake XApp.
    const val SECURE_STATUS_ACK_BYTE: Byte = 0x20
    const val DEFAULT_CLIENT_NAME: String = "FujiManager"

    // TODO_VERIFY_WITH_BTSNOOP: su CHR_WIFI_AP_STATE_IND_UUID (a68e3f66-...),
    // {0x02, 0x00} indica servizio Wi-Fi avviato e {0x01, 0x00} indica AP disponibile.
    fun isApReadyIndication(payload: ByteArray): Boolean {
        return payload.isNotEmpty() && payload[0] == 0x01.toByte()
    }

    // TODO_VERIFY_WITH_BTSNOOP: verificare eventuale prefisso lunghezza su firmware X-T5 recenti.
    fun parseCredentialString(bytes: ByteArray): String {
        val nullIndex = bytes.indexOf(0.toByte())
        val slice = if (nullIndex >= 0) bytes.copyOfRange(0, nullIndex) else bytes
        return slice.toString(Charsets.UTF_8).trim()
    }
}
