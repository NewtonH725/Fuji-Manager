package com.fujimanager.transport

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FujiBleProtocolTest {

    @Test
    fun parseCredentialStringStripsNullTerminatorAndWhitespace() {
        val raw = "FUJIFILM-X-T5-1234\u0000\u0000 ".toByteArray(Charsets.UTF_8)
        assertEquals("FUJIFILM-X-T5-1234", FujiBleProtocol.parseCredentialString(raw))
    }

    @Test
    fun parsePassphraseStringPreservesSpacesAndStripsNulAndNewlines() {
        val raw = "pass with space\r\n\u0000extra".toByteArray(Charsets.UTF_8)
        assertEquals("pass with space", FujiBleProtocol.parsePassphraseString(raw))
    }

    @Test
    fun cameraWifiCredentialsDefaultsIsHiddenFromPassphrasePresence() {
        val xappCreds = CameraWifiCredentials(ssid = "FUJIFILM-X-T5-CBE5", passphrase = "secret")
        assertTrue(xappCreds.isHidden)

        val openCreds = CameraWifiCredentials(ssid = "FUJIFILM-X-T5-OPEN", passphrase = null)
        assertFalse(openCreds.isHidden)
    }

    @Test
    fun apIndicationHelpersRecognizeStartingReadyAndConfiguredStates() {
        assertTrue(FujiBleProtocol.isApStartingIndication(byteArrayOf(0x02, 0x00)))
        assertFalse(FujiBleProtocol.isApStartingIndication(byteArrayOf(0x01, 0x00)))

        assertTrue(FujiBleProtocol.isApReadyIndication(byteArrayOf(0x01, 0x00)))
        assertFalse(FujiBleProtocol.isApReadyIndication(byteArrayOf(0x02, 0x00)))
        assertFalse(FujiBleProtocol.isApReadyIndication(byteArrayOf()))

        assertTrue(FujiBleProtocol.isBleConfiguredNotification(byteArrayOf(0x02, 0x00)))
        assertFalse(FujiBleProtocol.isBleConfiguredNotification(byteArrayOf(0x01, 0x00)))
    }

    @Test
    fun buildCameraTimestampPayloadEncodesSevenByteLittleEndianYearStruct() {
        val payload = FujiBleProtocol.buildCameraTimestampPayload(
            year = 2026,
            month = 12,
            day = 2,
            hour = 6,
            minute = 30,
            second = 45
        )
        // 2026 = 0x07EA -> LE: EA 07
        assertArrayEquals(
            byteArrayOf(0xEA.toByte(), 0x07, 12, 2, 6, 30, 45),
            payload
        )
    }

    @Test
    fun xappBaselinePayloadsMatchAndLegacyCameraRemoteOpenApWorks() {
        // Verifica bit-a-bit dei payload XApp verificati su X-T5
        assertArrayEquals(byteArrayOf(0x04, 0x00), FujiBleProtocol.WIFI_TRIGGER_XAPP_PAYLOAD)
        assertArrayEquals(byteArrayOf(0x0A, 0x00), FujiBleProtocol.GEOTAG_SYNC_INTERVAL_PAYLOAD)
        assertEquals(0x20.toByte(), FujiBleProtocol.SECURE_STATUS_ACK_BYTE)
        assertEquals(13, FujiBleProtocol.XAPP_SUBSCRIPTIONS.size)

        // Verifica ramo Legacy Camera Remote
        assertArrayEquals(byteArrayOf(0x03, 0x00), FujiBleProtocol.WIFI_TRIGGER_LEGACY_PAYLOAD)
        assertEquals(6, FujiBleProtocol.LEGACY_SUBSCRIPTIONS.size)

        val legacyOpenCreds = CameraWifiCredentials(
            ssid = "FUJIFILM-X-T3-9901",
            passphrase = null,
            detectedVariant = BleProtocolVariant.LEGACY_CAMERA_REMOTE
        )
        assertFalse(legacyOpenCreds.isHidden)
        assertEquals(BleProtocolVariant.LEGACY_CAMERA_REMOTE, legacyOpenCreds.detectedVariant)
    }

    @Test
    fun fujifilmModelMatcherRecognizesMultiCameraLineup() {
        assertTrue(FujifilmModelMatcher.isFujifilmCameraName("FUJIFILM X-T5"))
        assertTrue(FujifilmModelMatcher.isFujifilmCameraName("X-T3"))
        assertTrue(FujifilmModelMatcher.isFujifilmCameraName("X-H2S"))
        assertTrue(FujifilmModelMatcher.isFujifilmCameraName("X100VI"))
        assertTrue(FujifilmModelMatcher.isFujifilmCameraName("GFX100 II"))
        assertFalse(FujifilmModelMatcher.isFujifilmCameraName("Sony WH-1000XM5"))
        assertTrue(FujifilmModelMatcher.isXt5Name("FUJIFILM-X-T5-CBE5"))
        assertFalse(FujifilmModelMatcher.isXt5Name("FUJIFILM-X-T3-9901"))
    }
}
