package com.fujimanager.storage

import android.content.Context
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Locale

/**
 * Cache LRU persistente su disco per le miniature (`cacheDir/fuji_thumbs`, default 64 MiB).
 *
 * - Chiave SHA-256 indipendente dagli `ObjectHandle` PTP e condivisa tra sessioni Wi-Fi e USB-C.
 * - Scrittura atomica `.tmp -> .jpg` e pulizia automatica `.tmp` orfani all'avvio.
 * - Ricostruzione ordine LRU da `lastModified()` all'avvio, throttling `setLastModified` a 60 s.
 */
class ThumbDiskCache(
    private val directory: File,
    private val maxSizeBytes: Long = DEFAULT_MAX_SIZE_BYTES,
    private val clockMillis: () -> Long = System::currentTimeMillis,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) {
    constructor(
        context: Context,
        maxSizeBytes: Long = DEFAULT_MAX_SIZE_BYTES
    ) : this(
        directory = File(context.applicationContext.cacheDir, CACHE_DIR_NAME),
        maxSizeBytes = maxSizeBytes
    )

    private data class CacheEntry(
        val file: File,
        var sizeBytes: Long,
        var lastMtimeWriteMs: Long
    )

    private val mutex = Mutex()
    private val lruMap = LinkedHashMap<String, CacheEntry>(128, 0.75f, true)
    private var initialized = false
    private var totalSizeBytes = 0L

    suspend fun get(key: String): ByteArray? = withContext(ioDispatcher) {
        mutex.withLock {
            ensureInitializedLocked()
            val entry = lruMap[key] ?: return@withLock null
            if (!entry.file.exists() || !entry.file.isFile) {
                totalSizeBytes = (totalSizeBytes - entry.sizeBytes).coerceAtLeast(0L)
                lruMap.remove(key)
                return@withLock null
            }

            val bytes = runCatching { entry.file.readBytes() }.getOrNull() ?: return@withLock null
            val now = clockMillis()
            if ((now - entry.lastMtimeWriteMs) >= MTIME_THROTTLE_MS) {
                if (entry.file.setLastModified(now)) {
                    entry.lastMtimeWriteMs = now
                }
            }
            bytes
        }
    }

    suspend fun put(key: String, bytes: ByteArray) = withContext(ioDispatcher) {
        if (bytes.isEmpty() || maxSizeBytes <= 0L) return@withContext
        val byteLen = bytes.size.toLong()
        if (byteLen > maxSizeBytes) return@withContext

        mutex.withLock {
            ensureInitializedLocked()

            val targetFile = File(directory, "$key$THUMB_EXT")
            val tmpFile = File(directory, "$key$TMP_EXT")

            try {
                FileOutputStream(tmpFile).use { fos ->
                    fos.write(bytes)
                    fos.flush()
                    fos.fd.sync()
                }
                moveAtomically(tmpFile, targetFile)
            } catch (t: Throwable) {
                tmpFile.delete()
                throw t
            }

            val now = clockMillis()
            targetFile.setLastModified(now)

            val previous = lruMap.remove(key)
            if (previous != null) {
                totalSizeBytes = (totalSizeBytes - previous.sizeBytes).coerceAtLeast(0L)
            }
            lruMap[key] = CacheEntry(
                file = targetFile,
                sizeBytes = byteLen,
                lastMtimeWriteMs = now
            )
            totalSizeBytes += byteLen

            evictIfNeededLocked()
        }
    }

    suspend fun contains(key: String): Boolean = withContext(ioDispatcher) {
        mutex.withLock {
            ensureInitializedLocked()
            val entry = lruMap[key] ?: return@withLock false
            entry.file.exists()
        }
    }

    suspend fun currentSizeBytes(): Long = withContext(ioDispatcher) {
        mutex.withLock {
            ensureInitializedLocked()
            totalSizeBytes
        }
    }

    suspend fun clear() = withContext(ioDispatcher) {
        mutex.withLock {
            if (directory.exists()) {
                directory.listFiles()?.forEach { it.delete() }
            }
            lruMap.clear()
            totalSizeBytes = 0L
            initialized = true
        }
    }

    private fun ensureInitializedLocked() {
        if (initialized) return
        if (!directory.exists()) {
            directory.mkdirs()
        }

        val candidates = mutableListOf<Pair<String, CacheEntry>>()
        directory.listFiles()?.forEach { file ->
            if (!file.isFile) return@forEach
            val name = file.name
            if (name.endsWith(TMP_EXT)) {
                file.delete()
                return@forEach
            }
            if (!name.endsWith(THUMB_EXT)) return@forEach

            val size = file.length()
            if (size <= 0L) {
                file.delete()
                return@forEach
            }

            val key = name.removeSuffix(THUMB_EXT)
            candidates.add(
                key to CacheEntry(
                    file = file,
                    sizeBytes = size,
                    lastMtimeWriteMs = file.lastModified()
                )
            )
        }

        // Ordina per lastModified() crescente: il meno recente viene inserito per primo (eldest)
        candidates.sortWith(
            compareBy<Pair<String, CacheEntry>> { it.second.lastMtimeWriteMs }
                .thenBy { it.first }
        )

        lruMap.clear()
        totalSizeBytes = 0L
        for ((key, entry) in candidates) {
            lruMap[key] = entry
            totalSizeBytes += entry.sizeBytes
        }

        initialized = true
        evictIfNeededLocked()
    }

    private fun evictIfNeededLocked() {
        val iterator = lruMap.entries.iterator()
        while (totalSizeBytes > maxSizeBytes && iterator.hasNext()) {
            val eldest = iterator.next()
            eldest.value.file.delete()
            totalSizeBytes = (totalSizeBytes - eldest.value.sizeBytes).coerceAtLeast(0L)
            iterator.remove()
        }
    }

    private fun moveAtomically(src: File, dst: File) {
        try {
            Files.move(
                src.toPath(),
                dst.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE
            )
        } catch (_: UnsupportedOperationException) {
            Files.move(
                src.toPath(),
                dst.toPath(),
                StandardCopyOption.REPLACE_EXISTING
            )
        }
    }

    companion object {
        const val CACHE_DIR_NAME = "fuji_thumbs"
        const val DEFAULT_MAX_SIZE_BYTES = 64L * 1024L * 1024L // 64 MiB
        const val MTIME_THROTTLE_MS = 60_000L
        private const val THUMB_EXT = ".jpg"
        private const val TMP_EXT = ".tmp"
        private val HEX_CHARS = "0123456789abcdef".toCharArray()

        fun buildKey(
            cameraId: String,
            filename: String,
            captureDate: String,
            fileSize: Long
        ): String {
            val canonical = buildString {
                append(cameraId.trim().uppercase(Locale.ROOT))
                append('|')
                append(filename.trim().uppercase(Locale.ROOT))
                append('|')
                append(captureDate.trim())
                append('|')
                append(fileSize)
            }
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(canonical.toByteArray(Charsets.UTF_8))
            val hex = CharArray(digest.size * 2)
            for (i in digest.indices) {
                val v = digest[i].toInt() and 0xFF
                hex[i * 2] = HEX_CHARS[v ushr 4]
                hex[i * 2 + 1] = HEX_CHARS[v and 0x0F]
            }
            return String(hex)
        }
    }
}
