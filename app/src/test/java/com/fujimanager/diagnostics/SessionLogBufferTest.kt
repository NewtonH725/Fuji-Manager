package com.fujimanager.diagnostics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionLogBufferTest {

    @Test
    fun `ring buffer keeps latest 300 entries in chronological order`() {
        var fakeTime = 1_700_000_000_000L
        val buffer = SessionLogBuffer(
            maxEntries = SessionLogBuffer.DEFAULT_MAX_ENTRIES,
            isDebugEnabled = true,
            clockMillis = {
                fakeTime += 5L
                fakeTime
            }
        )

        repeat(350) { idx ->
            buffer.log("ptp", "msg-$idx")
        }

        val entries = buffer.entries.value
        assertEquals(300, entries.size)
        assertEquals("msg-50", entries.first().message)
        assertEquals("msg-349", entries.last().message)
        assertEquals("PTP", entries.first().category)
        assertTrue(entries.first().formatted.contains("[PTP] msg-50"))

        val exported = buffer.exportText()
        assertFalse(exported.contains("msg-49\n"))
        assertTrue(exported.contains("msg-50"))
        assertTrue(exported.contains("msg-349"))
    }

    @Test
    fun `disabled debug buffer ignores logs with zero stored entries`() {
        val buffer = SessionLogBuffer(
            maxEntries = 300,
            isDebugEnabled = false,
            clockMillis = { 1_000L }
        )

        buffer.log("BLE", "should-not-be-recorded")

        assertTrue(buffer.entries.value.isEmpty())
        assertEquals("", buffer.exportText())
    }

    @Test
    fun `clear removes all stored entries and helpers format hex previews safely`() {
        val buffer = SessionLogBuffer(
            maxEntries = 10,
            isDebugEnabled = true,
            clockMillis = { 2_000L }
        )
        buffer.log("USB", "opened")
        assertEquals(1, buffer.entries.value.size)

        buffer.clear()
        assertTrue(buffer.entries.value.isEmpty())

        assertEquals("04 00 (2B)", SessionLogBuffer.hexPreview(byteArrayOf(0x04, 0x00)))
        assertEquals(
            "01 02 03 04 05 06 07 08 … (10B)",
            SessionLogBuffer.hexPreview(ByteArray(10) { (it + 1).toByte() })
        )
        val secretPreview = SessionLogBuffer.maskedSecretPreview("MySecretPass".toByteArray())
        assertEquals("first2=[4D 79] (len=12, masked)", secretPreview)
        assertFalse(secretPreview.contains("Secret"))
    }
}
