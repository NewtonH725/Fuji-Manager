package com.fujimanager.storage

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ThumbDiskCacheTest {

    @Rule
    @JvmField
    val tempFolder = TemporaryFolder()

    @Test
    fun buildKeyIsStableAcrossWifiAndUsbForSameSdObject() {
        val k1 = ThumbDiskCache.buildKey("xt5", "DSCF0123.RAF", "20261201T120000", 42_000_000L)
        val k2 = ThumbDiskCache.buildKey("XT5", "dscf0123.raf", "20261201T120000", 42_000_000L)
        assertEquals(k1, k2)
        assertEquals(64, k1.length)
    }

    @Test
    fun hitMissAndOrphanTmpCleanupOnStartup() = runBlocking {
        val dir = tempFolder.newFolder("thumbs_basic")
        val orphanTmp = File(dir, "orphan_partial.tmp")
        orphanTmp.writeBytes(byteArrayOf(1, 2, 3))
        assertTrue(orphanTmp.exists())

        val cache = ThumbDiskCache(directory = dir, maxSizeBytes = 1024L)
        val key = ThumbDiskCache.buildKey("XT5", "DSCF0001.JPG", "20261201T100000", 1000L)

        assertNull(cache.get(key))
        assertFalse(orphanTmp.exists())

        val thumb = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x10, 0x20, 0xFF.toByte(), 0xD9.toByte())
        cache.put(key, thumb)

        assertTrue(cache.contains(key))
        assertArrayEquals(thumb, cache.get(key))
        assertEquals(thumb.size.toLong(), cache.currentSizeBytes())
    }

    @Test
    fun lruEvictionPromotesAccessedEntriesAndRespectsMaxSizeBytes() = runBlocking {
        val dir = tempFolder.newFolder("thumbs_evict")
        var fakeNow = 1_000_000L
        val cache = ThumbDiskCache(
            directory = dir,
            maxSizeBytes = 250L,
            clockMillis = { fakeNow }
        )

        val k1 = ThumbDiskCache.buildKey("XT5", "A.JPG", "20261201T100001", 100L)
        val k2 = ThumbDiskCache.buildKey("XT5", "B.JPG", "20261201T100002", 100L)
        val k3 = ThumbDiskCache.buildKey("XT5", "C.JPG", "20261201T100003", 100L)

        cache.put(k1, ByteArray(100) { 1 })
        fakeNow += 1_000L
        cache.put(k2, ByteArray(100) { 2 })

        // Accesso a k1 dopo 70s (> throttle 60s): promuove k1 a MRU e aggiorna mtime
        fakeNow += 70_000L
        assertNotNull(cache.get(k1))

        // Inserimento k3 (totale 300 > 250): deve essere eliminato k2 (LRU), non k1!
        fakeNow += 1_000L
        cache.put(k3, ByteArray(100) { 3 })

        assertEquals(200L, cache.currentSizeBytes())
        assertTrue(cache.contains(k1))
        assertFalse(cache.contains(k2))
        assertTrue(cache.contains(k3))
    }

    @Test
    fun persistsAndRebuildsLruOrderFromLastModifiedAfterReinstantiation() = runBlocking {
        val dir = tempFolder.newFolder("thumbs_reopen")
        var fakeNow = 5_000_000L

        val firstInstance = ThumbDiskCache(
            directory = dir,
            maxSizeBytes = 250L,
            clockMillis = { fakeNow }
        )

        val kOld = ThumbDiskCache.buildKey("XT5", "OLD.JPG", "20261201T090000", 100L)
        val kRecent = ThumbDiskCache.buildKey("XT5", "RECENT.JPG", "20261201T090001", 100L)

        firstInstance.put(kOld, ByteArray(100) { 0x11 })
        fakeNow += 10_000L
        firstInstance.put(kRecent, ByteArray(100) { 0x22 })

        // Promuove kOld oltre la soglia di throttling 60s così aggiorna il lastModified su disco
        fakeNow += 65_000L
        assertNotNull(firstInstance.get(kOld))

        // Ri-istanziazione sulla stessa directory: deve ricostruire ordine LRU da mtime
        fakeNow += 5_000L
        val secondInstance = ThumbDiskCache(
            directory = dir,
            maxSizeBytes = 250L,
            clockMillis = { fakeNow }
        )
        assertEquals(200L, secondInstance.currentSizeBytes())

        val kNew = ThumbDiskCache.buildKey("XT5", "NEW.JPG", "20261201T090002", 100L)
        secondInstance.put(kNew, ByteArray(100) { 0x33 })

        // kRecent ha mtime più vecchio di kOld (promosso) -> deve essere evitto kRecent
        assertTrue(secondInstance.contains(kOld))
        assertFalse(secondInstance.contains(kRecent))
        assertTrue(secondInstance.contains(kNew))
    }
}
