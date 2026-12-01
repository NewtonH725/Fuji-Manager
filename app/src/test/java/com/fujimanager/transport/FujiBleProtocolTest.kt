package com.fujimanager.transport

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
    fun isApReadyIndicationMatchesOnly0x01Prefix() {
        assertTrue(FujiBleProtocol.isApReadyIndication(byteArrayOf(0x01, 0x00)))
        assertFalse(FujiBleProtocol.isApReadyIndication(byteArrayOf(0x02, 0x00)))
        assertFalse(FujiBleProtocol.isApReadyIndication(byteArrayOf()))
    }
}
