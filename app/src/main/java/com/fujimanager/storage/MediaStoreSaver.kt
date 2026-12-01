package com.fujimanager.storage

import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.io.IOException
import java.io.OutputStream
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle
import java.util.Locale

enum class DownloadFormat {
    JPEG_RESIZED,
    JPEG_FULL,
    RAF
}

/**
 * OutputStream in streaming (zero buffering dell'intero file in RAM) che valida
 * magic header, trailer EOI e lunghezza esatta prima della chiusura atomica su MediaStore.
 */
class ValidatingOutputStream(
    private val delegate: OutputStream,
    private val format: DownloadFormat,
    private val expectedSize: Long
) : OutputStream() {

    var totalBytes: Long = 0L
        private set

    private val headBuf = ByteArray(16)
    private var headFilled = 0
    private var tailPrev: Byte = 0
    private var tailLast: Byte = 0

    override fun write(b: Int) {
        val byteVal = (b and 0xFF).toByte()
        delegate.write(b)
        recordByte(byteVal)
    }

    override fun write(b: ByteArray, off: Int, len: Int) {
        if (off < 0 || len < 0 || off + len > b.size) {
            throw IndexOutOfBoundsException("Invalid write bounds off=$off len=$len size=${b.size}")
        }
        if (len == 0) return

        delegate.write(b, off, len)

        if (headFilled < headBuf.size) {
            val toCopy = minOf(headBuf.size - headFilled, len)
            System.arraycopy(b, off, headBuf, headFilled, toCopy)
            headFilled += toCopy
        }

        if (len == 1) {
            tailPrev = tailLast
            tailLast = b[off]
        } else {
            tailPrev = b[off + len - 2]
            tailLast = b[off + len - 1]
        }
        totalBytes += len.toLong()
    }

    override fun flush() {
        delegate.flush()
    }

    override fun close() {
        delegate.close()
    }

    fun validateComplete() {
        when (format) {
            DownloadFormat.JPEG_RESIZED -> {
                validateJpegMarkers()
            }
            DownloadFormat.JPEG_FULL -> {
                validateJpegMarkers()
                if (expectedSize <= 0L || totalBytes != expectedSize) {
                    throw IOException(
                        "JPEG Full incompleto: ricevuti $totalBytes byte su $expectedSize attesi"
                    )
                }
            }
            DownloadFormat.RAF -> {
                if (headFilled < RAF_MAGIC_HEADER.size || !headBuf.contentEquals(RAF_MAGIC_HEADER)) {
                    throw IOException("Header RAF non valido: magic FUJIFILMCCD-RAW assente")
                }
                if (expectedSize <= 0L || totalBytes != expectedSize) {
                    throw IOException(
                        "File RAF incompleto: ricevuti $totalBytes byte su $expectedSize attesi"
                    )
                }
            }
        }
    }

    private fun validateJpegMarkers() {
        if (totalBytes < 4L || headFilled < 2) {
            throw IOException("JPEG troncato: dimensione insufficiente ($totalBytes byte)")
        }
        if (headBuf[0] != JPEG_SOI_0 || headBuf[1] != JPEG_SOI_1) {
            throw IOException("Header JPEG SOI (FF D8) non valido")
        }
        if (tailPrev != JPEG_EOI_0 || tailLast != JPEG_EOI_1) {
            throw IOException("Trailer JPEG EOI (FF D9) mancante: file troncato")
        }
    }

    private fun recordByte(byteVal: Byte) {
        if (headFilled < headBuf.size) {
            headBuf[headFilled++] = byteVal
        }
        tailPrev = tailLast
        tailLast = byteVal
        totalBytes += 1L
    }

    companion object {
        private const val JPEG_SOI_0: Byte = 0xFF.toByte()
        private const val JPEG_SOI_1: Byte = 0xD8.toByte()
        private const val JPEG_EOI_0: Byte = 0xFF.toByte()
        private const val JPEG_EOI_1: Byte = 0xD9.toByte()
        val RAF_MAGIC_HEADER: ByteArray = "FUJIFILMCCD-RAW ".toByteArray(Charsets.US_ASCII)
    }
}

/**
 * Salva in modo atomico (`IS_PENDING = 1 -> 0`) foto JPEG e RAW `.RAF` in MediaStore,
 * eliminando automaticamente l'URI pending su errore, annullamento o validazione fallita.
 */
class MediaStoreSaver(
    private val contentResolver: ContentResolver?,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) {
    constructor(context: Context) : this(
        contentResolver = context.applicationContext.contentResolver
    )

    suspend fun savePhotoAtomically(
        filename: String,
        format: DownloadFormat,
        expectedSize: Long,
        captureDateMillis: Long? = null,
        writer: suspend (OutputStream) -> Unit
    ): Uri = withContext(ioDispatcher) {
        val resolver = contentResolver
            ?: throw IOException("ContentResolver non disponibile")
        val safeName = sanitizeDisplayName(filename, format)
        val (collectionUri, values) = buildInsertSpec(safeName, format, captureDateMillis)

        val pendingUri = resolver.insert(collectionUri, values)
            ?: throw IOException("Impossibile creare entry MediaStore per $safeName")

        try {
            val rawOut = resolver.openOutputStream(pendingUri, "w")
                ?: throw IOException("Impossibile aprire OutputStream MediaStore per $pendingUri")

            val validatingOut = ValidatingOutputStream(rawOut, format, expectedSize)
            validatingOut.use { stream ->
                writer(stream)
                stream.flush()
            }
            validatingOut.validateComplete()

            val publishValues = ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }
            val updated = resolver.update(pendingUri, publishValues, null, null)
            if (updated <= 0) {
                throw IOException("Impossibile pubblicare entry MediaStore $pendingUri (IS_PENDING=0)")
            }

            pendingUri
        } catch (t: Throwable) {
            withContext(NonCancellable) {
                runCatching { resolver.delete(pendingUri, null, null) }
            }
            throw t
        }
    }

    private fun buildInsertSpec(
        displayName: String,
        format: DownloadFormat,
        captureDateMillis: Long?
    ): Pair<Uri, ContentValues> {
        val validDateMs = captureDateMillis?.takeIf { it > 0L }

        return when (format) {
            DownloadFormat.JPEG_RESIZED,
            DownloadFormat.JPEG_FULL -> {
                val uri = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                val cv = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, displayName)
                    put(MediaStore.Images.Media.MIME_TYPE, MIME_JPEG)
                    put(
                        MediaStore.Images.Media.RELATIVE_PATH,
                        "${Environment.DIRECTORY_PICTURES}/FujiManager"
                    )
                    put(MediaStore.Images.Media.IS_PENDING, 1)
                    if (validDateMs != null) {
                        put(MediaStore.Images.Media.DATE_TAKEN, validDateMs)
                        put(MediaStore.Images.Media.DATE_MODIFIED, validDateMs / 1000L)
                    }
                }
                uri to cv
            }

            DownloadFormat.RAF -> {
                val uri = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                val cv = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, displayName)
                    put(MediaStore.Downloads.MIME_TYPE, MIME_FUJI_RAF)
                    put(
                        MediaStore.Downloads.RELATIVE_PATH,
                        "${Environment.DIRECTORY_DOWNLOADS}/FujiManager/RAW"
                    )
                    put(MediaStore.Downloads.IS_PENDING, 1)
                    if (validDateMs != null) {
                        put(MediaStore.MediaColumns.DATE_TAKEN, validDateMs)
                        put(MediaStore.Downloads.DATE_MODIFIED, validDateMs / 1000L)
                    }
                }
                uri to cv
            }
        }
    }

    companion object {
        const val MIME_JPEG = "image/jpeg"
        const val MIME_FUJI_RAF = "image/x-fuji-raf"
        private val UNSAFE_FILENAME_REGEX = Regex("[^A-Za-z0-9._-]")
        private val PTP_DATE_FORMATTER: DateTimeFormatter =
            DateTimeFormatter.ofPattern("uuuuMMdd'T'HHmmss", Locale.ROOT)
                .withResolverStyle(ResolverStyle.STRICT)

        fun sanitizeDisplayName(rawFilename: String, format: DownloadFormat): String {
            val base = rawFilename
                .substringAfterLast('/')
                .substringAfterLast('\\')
                .trim()
                .ifEmpty { "FUJI_IMG" }
                .replace(UNSAFE_FILENAME_REGEX, "_")

            val lower = base.lowercase(Locale.ROOT)
            return when (format) {
                DownloadFormat.JPEG_RESIZED,
                DownloadFormat.JPEG_FULL -> {
                    if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) base else "$base.JPG"
                }
                DownloadFormat.RAF -> {
                    if (lower.endsWith(".raf")) base else "$base.RAF"
                }
            }
        }

        /**
         * Converte una data PTP standard (`YYYYMMDDThhmmss`) in millisecondi epoch.
         */
        fun parsePtpCaptureDateMillis(ptpDate: String): Long? {
            val trimmed = ptpDate.trim()
            if (trimmed.length < 15) return null
            val core = trimmed.substring(0, 15)
            return runCatching {
                LocalDateTime.parse(core, PTP_DATE_FORMATTER)
                    .atZone(ZoneId.systemDefault())
                    .toInstant()
                    .toEpochMilli()
            }.getOrNull()
        }
    }
}
