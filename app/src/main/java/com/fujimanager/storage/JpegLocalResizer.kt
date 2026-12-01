package com.fujimanager.storage

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.exifinterface.media.ExifInterface
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream

/**
 * Downscaler JPEG locale utilizzato SOLO su `TransportMode.UsbOtg` quando l'utente
 * richiede `JPEG_RESIZED` (3M): scala in modo memory-safe (via `inSampleSize`) il lato
 * lungo a max `2048 px` a qualità `88%` preservando i tag EXIF principali, poi salva
 * tramite [MediaStoreSaver].
 */
class JpegLocalResizer(
    private val cacheDir: File,
    private val mediaStoreSaver: MediaStoreSaver,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) {
    constructor(context: Context, mediaStoreSaver: MediaStoreSaver) : this(
        cacheDir = context.applicationContext.cacheDir,
        mediaStoreSaver = mediaStoreSaver
    )

    suspend fun resizeAndSave(
        filename: String,
        captureDateMillis: Long? = null,
        sourceWriter: suspend (OutputStream) -> Unit
    ): Uri = withContext(ioDispatcher) {
        val workDir = File(cacheDir, TEMP_SUBDIR).apply { mkdirs() }
        val srcTemp = File.createTempFile("usb_src_", ".jpg", workDir)
        val dstTemp = File.createTempFile("usb_dst_", ".jpg", workDir)

        try {
            // 1. Scarica il JPEG USB nativo su file temporaneo verificando SOI + EOI in streaming
            val validatingOut = ValidatingOutputStream(
                delegate = FileOutputStream(srcTemp),
                format = DownloadFormat.JPEG_RESIZED,
                expectedSize = 0L
            )
            validatingOut.use { out ->
                sourceWriter(out)
                out.flush()
            }
            validatingOut.validateComplete()

            // 2. Calcola dimensioni sorgente senza caricare la bitmap in RAM
            val boundsOpts = BitmapFactory.Options().apply {
                inJustDecodeBounds = true
            }
            BitmapFactory.decodeFile(srcTemp.absolutePath, boundsOpts)
            if (boundsOpts.outWidth <= 0 || boundsOpts.outHeight <= 0) {
                throw IOException("Impossibile leggere dimensioni JPEG da $filename")
            }

            // Se già <= MAX_LONG_EDGE_PX, evita decodifica Bitmap e ricompressione lossy
            val fileToSave = if (maxOf(boundsOpts.outWidth, boundsOpts.outHeight) <= MAX_LONG_EDGE_PX) {
                srcTemp
            } else {
                val preservedExif = readPreservedExifTags(srcTemp)
                val sampleSize = calculateInSampleSize(
                    width = boundsOpts.outWidth,
                    height = boundsOpts.outHeight,
                    maxLongEdge = MAX_LONG_EDGE_PX
                )
                val decodeOpts = BitmapFactory.Options().apply {
                    inSampleSize = sampleSize
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                }

                val sampledBitmap = BitmapFactory.decodeFile(srcTemp.absolutePath, decodeOpts)
                    ?: throw IOException("Decodifica JPEG fallita per $filename")

                val (targetW, targetH) = computeTargetDimensions(
                    width = sampledBitmap.width,
                    height = sampledBitmap.height,
                    maxLongEdge = MAX_LONG_EDGE_PX
                )

                val outputBitmap = if (targetW != sampledBitmap.width || targetH != sampledBitmap.height) {
                    try {
                        Bitmap.createScaledBitmap(sampledBitmap, targetW, targetH, true)
                    } finally {
                        sampledBitmap.recycle()
                    }
                } else {
                    sampledBitmap
                }

                try {
                    FileOutputStream(dstTemp).use { out ->
                        if (!outputBitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)) {
                            throw IOException("Compressione JPEG locale fallita per $filename")
                        }
                        out.flush()
                    }
                } finally {
                    outputBitmap.recycle()
                }

                writePreservedExifTags(dstTemp, preservedExif, targetW, targetH)
                dstTemp
            }

            // Salva atomicamente in MediaStore con validazione esatta
            val outputSize = fileToSave.length()
            mediaStoreSaver.savePhotoAtomically(
                filename = filename,
                format = DownloadFormat.JPEG_RESIZED,
                expectedSize = outputSize,
                captureDateMillis = captureDateMillis
            ) { mediaOut ->
                FileInputStream(fileToSave).use { input ->
                    val copyBuf = ByteArray(STREAM_COPY_BUFFER_BYTES)
                    while (true) {
                        val read = input.read(copyBuf)
                        if (read <= 0) break
                        mediaOut.write(copyBuf, 0, read)
                    }
                }
            }
        } finally {
            withContext(NonCancellable) {
                srcTemp.delete()
                dstTemp.delete()
            }
        }
    }

    private fun readPreservedExifTags(srcFile: File): Map<String, String> {
        val result = mutableMapOf<String, String>()
        runCatching {
            val exif = ExifInterface(srcFile)
            for (tag in PRESERVED_EXIF_TAGS) {
                val value = exif.getAttribute(tag)
                if (!value.isNullOrEmpty()) {
                    result[tag] = value
                }
            }
        }
        return result
    }

    private fun writePreservedExifTags(
        dstFile: File,
        tags: Map<String, String>,
        width: Int,
        height: Int
    ) {
        runCatching {
            val dstExif = ExifInterface(dstFile)
            for ((tag, value) in tags) {
                dstExif.setAttribute(tag, value)
            }
            dstExif.setAttribute(ExifInterface.TAG_IMAGE_WIDTH, width.toString())
            dstExif.setAttribute(ExifInterface.TAG_IMAGE_LENGTH, height.toString())
            dstExif.saveAttributes()
        }
    }

    companion object {
        const val MAX_LONG_EDGE_PX = 2048
        const val JPEG_QUALITY = 88
        private const val TEMP_SUBDIR = "fuji_usb_resize"
        private const val STREAM_COPY_BUFFER_BYTES = 64 * 1024

        private val PRESERVED_EXIF_TAGS = listOf(
            ExifInterface.TAG_ORIENTATION,
            ExifInterface.TAG_DATETIME,
            ExifInterface.TAG_DATETIME_ORIGINAL,
            ExifInterface.TAG_DATETIME_DIGITIZED,
            ExifInterface.TAG_SUBSEC_TIME_ORIGINAL,
            ExifInterface.TAG_OFFSET_TIME_ORIGINAL,
            ExifInterface.TAG_MAKE,
            ExifInterface.TAG_MODEL,
            ExifInterface.TAG_F_NUMBER,
            ExifInterface.TAG_EXPOSURE_TIME,
            ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY,
            ExifInterface.TAG_FOCAL_LENGTH,
            ExifInterface.TAG_LENS_MODEL
        )

        fun calculateInSampleSize(
            width: Int,
            height: Int,
            maxLongEdge: Int = MAX_LONG_EDGE_PX
        ): Int {
            if (width <= 0 || height <= 0 || maxLongEdge <= 0) return 1
            var inSampleSize = 1
            val longEdge = maxOf(width, height)
            while ((longEdge / (inSampleSize * 2)) >= maxLongEdge) {
                inSampleSize *= 2
            }
            return inSampleSize
        }

        fun computeTargetDimensions(
            width: Int,
            height: Int,
            maxLongEdge: Int = MAX_LONG_EDGE_PX
        ): Pair<Int, Int> {
            if (width <= 0 || height <= 0 || maxLongEdge <= 0) return width to height
            val longEdge = maxOf(width, height)
            if (longEdge <= maxLongEdge) {
                return width to height
            }
            val scale = maxLongEdge.toDouble() / longEdge.toDouble()
            val targetW = maxOf(1, kotlin.math.round(width * scale).toInt())
            val targetH = maxOf(1, kotlin.math.round(height * scale).toInt())
            return targetW to targetH
        }
    }
}
