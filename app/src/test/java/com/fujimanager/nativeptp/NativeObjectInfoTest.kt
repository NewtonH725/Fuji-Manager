package com.fujimanager.nativeptp

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NativeObjectInfoTest {

    private fun sample(format: Int, filename: String): NativeObjectInfo = NativeObjectInfo(
        objectHandle = 1,
        storageId = 0x10000001,
        objectFormat = format,
        compressedSize = 1024L,
        filename = filename,
        captureDate = "20261201T120000",
        imageWidth = 7728,
        imageHeight = 5152,
        thumbCompressedSize = 8192
    )

    @Test
    fun standardJpegFormatIsDetected() {
        val info = sample(NativeObjectInfo.PTP_OF_EXIF_JPEG, "DSCF0001.JPG")
        assertTrue(info.isJpeg)
        assertFalse(info.isRaf)
        assertTrue(info.isSupportedPhoto)
    }

    @Test
    fun fujiRafFormatAndUndefinedExtensionFallbackAreDetected() {
        val fujiFormat = sample(NativeObjectInfo.PTP_OF_FUJI_RAF, "DSCF0002.RAF")
        assertFalse(fujiFormat.isJpeg)
        assertTrue(fujiFormat.isRaf)
        assertTrue(fujiFormat.isSupportedPhoto)

        val usbUndefinedRaf = sample(NativeObjectInfo.PTP_OF_UNDEFINED, "DSCF0003.raf")
        assertFalse(usbUndefinedRaf.isJpeg)
        assertTrue(usbUndefinedRaf.isRaf)
        assertTrue(usbUndefinedRaf.isSupportedPhoto)

        val usbUndefinedJpg = sample(NativeObjectInfo.PTP_OF_UNDEFINED, "DSCF0004.jpeg")
        assertTrue(usbUndefinedJpg.isJpeg)
        assertFalse(usbUndefinedJpg.isRaf)
        assertTrue(usbUndefinedJpg.isSupportedPhoto)
    }

    @Test
    fun foldersAndVideosAreExcludedFromSupportedPhotos() {
        val folder = sample(NativeObjectInfo.PTP_OF_ASSOCIATION, "100_FUJI")
        assertTrue(folder.isAssociation)
        assertFalse(folder.isJpeg)
        assertFalse(folder.isRaf)
        assertFalse(folder.isSupportedPhoto)

        val mov = sample(0x300D, "DSCF0005.MOV")
        assertFalse(mov.isJpeg)
        assertFalse(mov.isRaf)
        assertFalse(mov.isSupportedPhoto)
    }
}
