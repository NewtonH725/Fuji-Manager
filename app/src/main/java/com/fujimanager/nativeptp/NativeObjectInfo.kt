package com.fujimanager.nativeptp

import androidx.compose.runtime.Immutable

/**
 * Metadati PTP di un oggetto sulla scheda SD della fotocamera Fujifilm,
 * istanziato direttamente dal layer JNI `fujijni`.
 */
@Immutable
data class NativeObjectInfo(
    val objectHandle: Int,
    val storageId: Int,
    val objectFormat: Int,
    val compressedSize: Long,
    val filename: String,
    val captureDate: String,
    val imageWidth: Int,
    val imageHeight: Int,
    val thumbCompressedSize: Int
) {
    private fun hasExtension(ext: String): Boolean =
        filename.trimEnd().endsWith(ext, ignoreCase = true)

    val isAssociation: Boolean
        get() = objectFormat == PTP_OF_ASSOCIATION

    val isJpeg: Boolean
        get() {
            if (isAssociation) return false
            if (objectFormat == PTP_OF_EXIF_JPEG || objectFormat == PTP_OF_JFIF) {
                return true
            }
            return (objectFormat == PTP_OF_UNDEFINED || objectFormat == 0) &&
                (hasExtension(".jpg") || hasExtension(".jpeg"))
        }

    val isRaf: Boolean
        get() {
            if (isAssociation) return false
            if (objectFormat == PTP_OF_FUJI_RAF || objectFormat == PTP_OF_FUJI_RAF_ALT) {
                return true
            }
            return !isJpeg && hasExtension(".raf")
        }

    val isSupportedPhoto: Boolean
        get() = isJpeg || isRaf

    companion object {
        const val PTP_OF_UNDEFINED = 0x3000
        const val PTP_OF_ASSOCIATION = 0x3001
        const val PTP_OF_EXIF_JPEG = 0x3801
        const val PTP_OF_JFIF = 0x3808
        const val PTP_OF_FUJI_RAF = 0xFFF1
        const val PTP_OF_FUJI_RAF_ALT = 0xF802
    }
}
