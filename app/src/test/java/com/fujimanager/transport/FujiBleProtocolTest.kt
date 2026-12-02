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
}
