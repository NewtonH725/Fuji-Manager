package com.fujimanager.storage

import android.content.Context
import android.content.SharedPreferences
import com.fujimanager.transport.BleProtocolVariant
import com.fujimanager.transport.CameraPreferredMode
import com.fujimanager.transport.CameraProfile

/**
 * Persistenza multi-camera su `SharedPreferences` (zero dipendenze esterne o `org.json`
 * per funzionare anche nei test JVM puri) con migrazione trasparente dalle chiavi legacy X-T5.
 */
class CameraProfileStore(
    private val prefs: SharedPreferences
) {
    constructor(context: Context) : this(
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    )

    @Synchronized
    fun loadProfiles(): List<CameraProfile> {
        migrateLegacyIfNeededLocked()
        return readProfilesLocked()
    }

    @Synchronized
    fun getActiveProfileId(): String? {
        migrateLegacyIfNeededLocked()
        return prefs.getString(KEY_ACTIVE_PROFILE_ID, null)
    }

    @Synchronized
    fun getActiveProfile(): CameraProfile? {
        val profiles = loadProfiles()
        val activeId = prefs.getString(KEY_ACTIVE_PROFILE_ID, null)
        return profiles.firstOrNull { it.cameraId == activeId } ?: profiles.firstOrNull()
    }

    @Synchronized
    fun upsertProfile(profile: CameraProfile, setActive: Boolean = true): List<CameraProfile> {
        val current = loadProfiles().toMutableList()
        val existingIdx = current.indexOfFirst { it.cameraId == profile.cameraId }
        val merged = if (existingIdx >= 0) {
            val prev = current[existingIdx]
            profile.copy(
                lastWifiSsid = profile.lastWifiSsid ?: prev.lastWifiSsid,
                lastWifiPassphrase = profile.lastWifiPassphrase ?: prev.lastWifiPassphrase,
                lastWifiHidden = if (profile.preferredMode == CameraPreferredMode.WIFI_DIRECT) {
                    profile.lastWifiHidden
                } else {
                    prev.lastWifiHidden
                },
                detectedBleVariant = if (profile.detectedBleVariant != BleProtocolVariant.AUTO) {
                    profile.detectedBleVariant
                } else {
                    prev.detectedBleVariant
                }
            )
        } else {
            profile
        }
        if (existingIdx >= 0) {
            current[existingIdx] = merged
        } else {
            current.add(merged)
        }

        val editor = prefs.edit().putString(KEY_PROFILES_V1, encodeProfiles(current))
        if (setActive) {
            editor.putString(KEY_ACTIVE_PROFILE_ID, merged.cameraId)
            syncLegacyKeys(editor, merged)
        }
        editor.apply()
        return current
    }

    @Synchronized
    fun setActiveProfile(cameraId: String): CameraProfile? {
        val profiles = loadProfiles()
        val match = profiles.firstOrNull { it.cameraId == cameraId } ?: return null
        val editor = prefs.edit().putString(KEY_ACTIVE_PROFILE_ID, match.cameraId)
        syncLegacyKeys(editor, match)
        editor.apply()
        return match
    }

    @Synchronized
    fun updateDetectedMetadata(
        cameraId: String,
        detectedVariant: BleProtocolVariant? = null,
        lastWifiSsid: String? = null,
        lastWifiPassphrase: String? = null,
        lastWifiHidden: Boolean? = null
    ) {
        val profiles = loadProfiles().toMutableList()
        val idx = profiles.indexOfFirst { it.cameraId == cameraId }
        if (idx < 0) return
        val prev = profiles[idx]
        profiles[idx] = prev.copy(
            detectedBleVariant = detectedVariant ?: prev.detectedBleVariant,
            lastWifiSsid = lastWifiSsid ?: prev.lastWifiSsid,
            lastWifiPassphrase = lastWifiPassphrase ?: prev.lastWifiPassphrase,
            lastWifiHidden = lastWifiHidden ?: prev.lastWifiHidden
        )
        prefs.edit().putString(KEY_PROFILES_V1, encodeProfiles(profiles)).apply()
    }

    private fun migrateLegacyIfNeededLocked() {
        val raw = prefs.getString(KEY_PROFILES_V1, null)
        if (!raw.isNullOrBlank()) return

        val legacyMac = prefs.getString(LEGACY_KEY_CAMERA_MAC, null)?.takeIf { it.isNotBlank() } ?: return
        val legacyName = prefs.getString(LEGACY_KEY_CAMERA_NAME, null)?.takeIf { it.isNotBlank() }
            ?: "Fujifilm X-T5"

        val migrated = CameraProfile(
            cameraId = CameraProfile.idForMac(legacyMac),
            displayName = legacyName,
            macAddress = legacyMac,
            preferredMode = CameraPreferredMode.WIFI_BLE,
            detectedBleVariant = BleProtocolVariant.AUTO
        )
        prefs.edit()
            .putString(KEY_PROFILES_V1, encodeProfiles(listOf(migrated)))
            .putString(KEY_ACTIVE_PROFILE_ID, migrated.cameraId)
            .apply()
    }

    private fun readProfilesLocked(): List<CameraProfile> {
        val raw = prefs.getString(KEY_PROFILES_V1, null).orEmpty()
        if (raw.isBlank()) return emptyList()
        return decodeProfiles(raw)
    }

    private fun syncLegacyKeys(editor: SharedPreferences.Editor, profile: CameraProfile) {
        if (!profile.macAddress.isNullOrBlank()) {
            editor.putString(LEGACY_KEY_CAMERA_MAC, profile.macAddress)
            editor.putString(LEGACY_KEY_CAMERA_NAME, profile.displayName)
        }
    }

    companion object {
        const val PREFS_NAME = "fujimanager_prefs"
        const val LEGACY_KEY_CAMERA_MAC = "bonded_camera_mac"
        const val LEGACY_KEY_CAMERA_NAME = "bonded_camera_name"
        private const val KEY_PROFILES_V1 = "camera_profiles_v1"
        private const val KEY_ACTIVE_PROFILE_ID = "active_camera_profile_id"

        internal fun encodeProfiles(profiles: List<CameraProfile>): String {
            return profiles.joinToString("\n") { p ->
                listOf(
                    escapeField(p.cameraId),
                    escapeField(p.displayName),
                    escapeField(p.macAddress.orEmpty()),
                    escapeField(p.lastWifiSsid.orEmpty()),
                    escapeField(p.lastWifiPassphrase.orEmpty()),
                    if (p.lastWifiHidden) "1" else "0",
                    p.preferredMode.name,
                    p.detectedBleVariant.name
                ).joinToString("|")
            }
        }

        internal fun decodeProfiles(raw: String): List<CameraProfile> {
            return raw.split('\n')
                .asSequence()
                .filter { it.isNotBlank() }
                .mapNotNull { line ->
                    val cols = line.split('|')
                    if (cols.size < 8) return@mapNotNull null
                    val id = unescapeField(cols[0]).ifBlank { return@mapNotNull null }
                    val name = unescapeField(cols[1]).ifBlank { "Fotocamera Fujifilm" }
                    val mac = unescapeField(cols[2]).ifBlank { null }
                    val ssid = unescapeField(cols[3]).ifBlank { null }
                    val pass = unescapeField(cols[4]).ifBlank { null }
                    val hidden = cols[5] == "1"
                    val mode = runCatching { CameraPreferredMode.valueOf(cols[6]) }
                        .getOrDefault(CameraPreferredMode.WIFI_BLE)
                    val variant = runCatching { BleProtocolVariant.valueOf(cols[7]) }
                        .getOrDefault(BleProtocolVariant.AUTO)
                    CameraProfile(
                        cameraId = id,
                        displayName = name,
                        macAddress = mac,
                        lastWifiSsid = ssid,
                        lastWifiPassphrase = pass,
                        lastWifiHidden = hidden,
                        preferredMode = mode,
                        detectedBleVariant = variant
                    )
                }
                .toList()
        }

        private fun escapeField(value: String): String {
            val sb = StringBuilder(value.length)
            for (ch in value) {
                when (ch) {
                    '%' -> sb.append("%25")
                    '|' -> sb.append("%7C")
                    '\n' -> sb.append("%0A")
                    '\r' -> sb.append("%0D")
                    else -> sb.append(ch)
                }
            }
            return sb.toString()
        }

        private fun unescapeField(value: String): String {
            val sb = StringBuilder(value.length)
            var i = 0
            while (i < value.length) {
                if (value[i] == '%' && i + 2 < value.length) {
                    val code = value.substring(i + 1, i + 3)
                    when (code) {
                        "25" -> { sb.append('%'); i += 3; continue }
                        "7C" -> { sb.append('|'); i += 3; continue }
                        "0A" -> { sb.append('\n'); i += 3; continue }
                        "0D" -> { sb.append('\r'); i += 3; continue }
                    }
                }
                sb.append(value[i])
                i++
            }
            return sb.toString()
        }
    }
}
