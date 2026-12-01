package com.fujimanager.storage

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException

class MediaStoreValidationTest {

    @Test
    fun validJpegResizedPassesEvenWhenWrittenByteByByte() {
        val payload = byteArrayOf(
            0xFF.toByte(), 0xD8.toByte(),
            0x01, 0x02, 0x03, 0x04,
            0xFF.toByte(), 0xD9.toByte()
        )
        val sink = ByteArrayOutputStream()
        val stream = ValidatingOutputStream(sink, DownloadFormat.JPEG_RESIZED, expectedSize = 0L)

        for (b in payload) {
            stream.write(b.toInt() and 0xFF)
        }
        stream.flush()
        stream.validateComplete()

        assertEquals(payload.size.toLong(), stream.totalBytes)
        assertArrayEquals(payload, sink.toByteArray())
    }

    @Test(expected = IOException::class)
    fun truncatedJpegMissingEoiThrowsIOException() {
        val truncated = byteArrayOf(
            0xFF.toByte(), 0xD8.toByte(),
            0x11, 0x22, 0x33, 0x44
        )
        val stream = ValidatingOutputStream(ByteArrayOutputStream(), DownloadFormat.JPEG_RESIZED, 0L)
        stream.write(truncated)
        stream.validateComplete()
    }

    @Test(expected = IOException::class)
    fun jpegWithInvalidSoiHeaderThrowsIOException() {
        val invalidHeader = byteArrayOf(
            0x00, 0xD8.toByte(),
            0x11, 0x22,
            0xFF.toByte(), 0xD9.toByte()
        )
        val stream = ValidatingOutputStream(ByteArrayOutputStream(), DownloadFormat.JPEG_RESIZED, 0L)
        stream.write(invalidHeader)
        stream.validateComplete()
    }

    @Test
    fun validJpegFullPassesWithExactExpectedSize() {
        val payload = byteArrayOf(
            0xFF.toByte(), 0xD8.toByte(),
            0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte(),
            0xFF.toByte(), 0xD9.toByte()
        )
        val stream = ValidatingOutputStream(
            ByteArrayOutputStream(),
            DownloadFormat.JPEG_FULL,
            expectedSize = payload.size.toLong()
        )
        stream.write(payload, 0, 3)
        stream.write(payload, 3, payload.size - 3)
        stream.validateComplete()
    }

    @Test(expected = IOException::class)
    fun jpegFullWithMissingBytesThrowsIOException() {
        val payload = byteArrayOf(
            0xFF.toByte(), 0xD8.toByte(),
            0xAA.toByte(),
            0xFF.toByte(), 0xD9.toByte()
        )
        val stream = ValidatingOutputStream(
            ByteArrayOutputStream(),
            DownloadFormat.JPEG_FULL,
            expectedSize = payload.size.toLong() + 128L
        )
        stream.write(payload)
        stream.validateComplete()
    }

    @Test
    fun validRafPassesWithSplitMagicHeaderAndExactSize() {
        val magic = "FUJIFILMCCD-RAW ".toByteArray(Charsets.US_ASCII)
        val body = ByteArray(64) { 0x42 }
        val fullRaf = magic + body

        val sink = ByteArrayOutputStream()
        val stream = ValidatingOutputStream(
            sink,
            DownloadFormat.RAF,
            expectedSize = fullRaf.size.toLong()
        )
        // Spezza intenzionalmente il magic header su due write()
        stream.write(fullRaf, 0, 7)
        stream.write(fullRaf, 7, fullRaf.size - 7)
        stream.validateComplete()

        assertArrayEquals(fullRaf, sink.toByteArray())
    }

    @Test(expected = IOException::class)
    fun rafWithWrongMagicHeaderThrowsIOException() {
        val badMagic = "NOTAFUJIFILMRAW!".toByteArray(Charsets.US_ASCII)
        val body = ByteArray(32) { 0x10 }
        val payload = badMagic + body

        val stream = ValidatingOutputStream(
            ByteArrayOutputStream(),
            DownloadFormat.RAF,
            expectedSize = payload.size.toLong()
        )
        stream.write(payload)
        stream.validateComplete()
    }

    @Test(expected = IOException::class)
    fun rafWithIncompleteSizeThrowsIOException() {
        val magic = "FUJIFILMCCD-RAW ".toByteArray(Charsets.US_ASCII)
        val payload = magic + ByteArray(16)

        val stream = ValidatingOutputStream(
            ByteArrayOutputStream(),
            DownloadFormat.RAF,
            expectedSize = payload.size.toLong() + 1024L
        )
        stream.write(payload)
        stream.validateComplete()
    }

    @Test
    fun resizerDimensionAndDateHelpersComputeExpectedValues() {
        // Sensore X-T5 40MP: 7728x5152 -> inSampleSize=2 (3864 >= 2048), target 2048x1365
        assertEquals(2, JpegLocalResizer.calculateInSampleSize(7728, 5152, 2048))
        assertEquals(2048 to 1365, JpegLocalResizer.computeTargetDimensions(3864, 2576, 2048))

        // Nessun upscaling per immagini già <= 2048 px
        assertEquals(1, JpegLocalResizer.calculateInSampleSize(1600, 1200, 2048))
        assertEquals(1600 to 1200, JpegLocalResizer.computeTargetDimensions(1600, 1200, 2048))

        // Parsing data PTP standard
        assertNotNull(MediaStoreSaver.parsePtpCaptureDateMillis("20261201T134500"))
        assertNull(MediaStoreSaver.parsePtpCaptureDateMillis("invalid"))
        assertEquals("DSCF0001.RAF", MediaStoreSaver.sanitizeDisplayName("100_FUJI/DSCF0001.RAF", DownloadFormat.RAF))
    }
}
