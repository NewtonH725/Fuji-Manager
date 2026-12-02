package com.fujimanager.storage

import android.content.SharedPreferences
import com.fujimanager.transport.BleProtocolVariant
import com.fujimanager.transport.CameraPreferredMode
import com.fujimanager.transport.CameraProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraProfileStoreTest {

    @Test
    fun migratesLegacySingleXt5KeysAndPreservesXt5ThumbCacheId() {
        val prefs = InMemorySharedPreferences().apply {
            edit()
                .putString(CameraProfileStore.LEGACY_KEY_CAMERA_MAC, "AA:BB:CC:DD:EE:01")
                .putString(CameraProfileStore.LEGACY_KEY_CAMERA_NAME, "FUJIFILM X-T5")
                .commit()
        }

        val store = CameraProfileStore(prefs)
        val profiles = store.loadProfiles()

        assertEquals(1, profiles.size)
        val migrated = profiles.first()
        assertEquals("AA:BB:CC:DD:EE:01", migrated.macAddress)
        assertEquals("FUJIFILM X-T5", migrated.displayName)
        assertEquals(CameraPreferredMode.WIFI_BLE, migrated.preferredMode)
        assertEquals(CameraProfile.DEFAULT_XT5_CACHE_ID, migrated.stableCacheCameraId)
        assertEquals(migrated.cameraId, store.getActiveProfile()?.cameraId)
    }

    @Test
    fun persistsMultipleCameraProfilesAndSwitchesActiveProfile() {
        val prefs = InMemorySharedPreferences()
        val store = CameraProfileStore(prefs)

        val xt5 = CameraProfile(
            cameraId = CameraProfile.idForMac("AA:BB:CC:DD:EE:01"),
            displayName = "FUJIFILM X-T5",
            macAddress = "AA:BB:CC:DD:EE:01",
            preferredMode = CameraPreferredMode.WIFI_BLE,
            detectedBleVariant = BleProtocolVariant.XAPP_SECURE
        )
        val xt3 = CameraProfile(
            cameraId = CameraProfile.idForWifiDirect("FUJIFILM-X-T3-9901"),
            displayName = "FUJIFILM X-T3",
            lastWifiSsid = "FUJIFILM-X-T3-9901",
            lastWifiPassphrase = null,
            preferredMode = CameraPreferredMode.WIFI_DIRECT
        )

        store.upsertProfile(xt5, setActive = true)
        store.upsertProfile(xt3, setActive = true)

        val reloaded = CameraProfileStore(prefs).loadProfiles()
        assertEquals(2, reloaded.size)
        assertEquals(xt3.cameraId, store.getActiveProfile()?.cameraId)
        assertTrue(xt3.stableCacheCameraId != CameraProfile.DEFAULT_XT5_CACHE_ID)

        val switched = store.setActiveProfile(xt5.cameraId)
        assertNotNull(switched)
        assertEquals(xt5.macAddress, prefs.getString(CameraProfileStore.LEGACY_KEY_CAMERA_MAC, null))

        store.updateDetectedMetadata(
            cameraId = xt3.cameraId,
            detectedVariant = BleProtocolVariant.LEGACY_CAMERA_REMOTE,
            lastWifiSsid = "FUJIFILM-X-T3-9901"
        )
        val updatedXt3 = store.loadProfiles().first { it.cameraId == xt3.cameraId }
        assertEquals(BleProtocolVariant.LEGACY_CAMERA_REMOTE, updatedXt3.detectedBleVariant)
    }

    private class InMemorySharedPreferences : SharedPreferences {
        private val map = linkedMapOf<String, Any?>()

        override fun getAll(): MutableMap<String, *> = map.toMutableMap()

        override fun getString(key: String?, defValue: String?): String? =
            (map[key] as? String) ?: defValue

        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? {
            @Suppress("UNCHECKED_CAST")
            return (map[key] as? MutableSet<String>) ?: defValues
        }

        override fun getInt(key: String?, defValue: Int): Int = (map[key] as? Int) ?: defValue

        override fun getLong(key: String?, defValue: Long): Long = (map[key] as? Long) ?: defValue

        override fun getFloat(key: String?, defValue: Float): Float = (map[key] as? Float) ?: defValue

        override fun getBoolean(key: String?, defValue: Boolean): Boolean = (map[key] as? Boolean) ?: defValue

        override fun contains(key: String?): Boolean = map.containsKey(key)

        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = linkedMapOf<String, Any?>()
            private var clearAll = false

            override fun putString(key: String?, value: String?) = apply {
                if (key != null) pending[key] = value
            }

            override fun putStringSet(key: String?, values: MutableSet<String>?) = apply {
                if (key != null) pending[key] = values?.toMutableSet()
            }

            override fun putInt(key: String?, value: Int) = apply {
                if (key != null) pending[key] = value
            }

            override fun putLong(key: String?, value: Long) = apply {
                if (key != null) pending[key] = value
            }

            override fun putFloat(key: String?, value: Float) = apply {
                if (key != null) pending[key] = value
            }

            override fun putBoolean(key: String?, value: Boolean) = apply {
                if (key != null) pending[key] = value
            }

            override fun remove(key: String?) = apply {
                if (key != null) pending[key] = null
            }

            override fun clear() = apply {
                clearAll = true
            }

            override fun commit(): Boolean {
                apply()
                return true
            }

            override fun apply() {
                if (clearAll) map.clear()
                for ((k, v) in pending) {
                    if (v == null) map.remove(k) else map[k] = v
                }
            }
        }

        override fun registerOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?
        ) = Unit

        override fun unregisterOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?
        ) = Unit
    }
}
