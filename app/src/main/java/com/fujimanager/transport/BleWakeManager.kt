package com.fujimanager.transport

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import com.fujimanager.diagnostics.SessionLogBuffer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Contratto per il risveglio Wi-Fi della fotocamera via BLE GATT.
 */
interface BleWakeGateway {
    suspend fun wakeCameraWifi(
        cameraMacAddress: String,
        onWakeStarted: () -> Unit = {}
    ): CameraWifiCredentials

    fun close()
}

/**
 * Gestore BLE GATT per risvegliare l'AP Wi-Fi della Fujifilm X-T5 già bondata in Android.
 */
class BleWakeManager(
    context: Context,
    private val logBuffer: SessionLogBuffer? = null
) : BleWakeGateway {

    private val appContext = context.applicationContext
    private val opMutex = Mutex()
    private val gattRef = AtomicReference<BluetoothGatt?>(null)
    private val gattConnected = AtomicBoolean(false)

    @Volatile
    private var gattConnectStartNs: Long = 0L

    @Volatile
    private var connectDeferred: CompletableDeferred<BluetoothGatt>? = null

    @Volatile
    private var servicesDeferred: CompletableDeferred<BluetoothGatt>? = null

    @Volatile
    private var readDeferred: CompletableDeferred<Pair<UUID, ByteArray>>? = null

    @Volatile
    private var writeDeferred: CompletableDeferred<UUID>? = null

    @Volatile
    private var descriptorWriteDeferred: CompletableDeferred<UUID>? = null

    @Volatile
    private var apReadyDeferred: CompletableDeferred<Unit>? = null

    @Volatile
    private var latestSsid: String? = null

    @Volatile
    private var latestPassphrase: String? = null

    @Volatile
    private var apStartingSeen: Boolean = false

    @Volatile
    private var timeSyncRequested: Boolean = false

    @Volatile
    private var passwordCharacteristicReadable: Boolean = false

    private val gattCallback = object : BluetoothGattCallback() {
        @SuppressLint("MissingPermission")
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            val elapsedMs = SessionLogBuffer.elapsedMsSince(gattConnectStartNs)
            if (status != BluetoothGatt.GATT_SUCCESS) {
                gattConnected.set(false)
                logBuffer?.log("BLE", "onConnectionStateChange error status=$status newState=$newState (${elapsedMs}ms)")
                val err = IOException("Connessione BLE GATT fallita (status=$status, newState=$newState)")
                connectDeferred?.completeExceptionally(err)
                servicesDeferred?.completeExceptionally(err)
                readDeferred?.completeExceptionally(err)
                writeDeferred?.completeExceptionally(err)
                descriptorWriteDeferred?.completeExceptionally(err)
                apReadyDeferred?.completeExceptionally(err)
                return
            }

            if (newState == BluetoothProfile.STATE_CONNECTED) {
                gattConnected.set(true)
                Log.d(TAG, "GATT connected to ${gatt.device.address}")
                logBuffer?.log("BLE", "GATT connected to ${gatt.device.address} in ${elapsedMs}ms")
                connectDeferred?.complete(gatt)
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                gattConnected.set(false)
                logBuffer?.log("BLE", "GATT disconnected (status=$status, after ${elapsedMs}ms)")
                val err = IOException("Connessione BLE GATT interrotta dalla fotocamera")
                connectDeferred?.completeExceptionally(err)
                servicesDeferred?.completeExceptionally(err)
                readDeferred?.completeExceptionally(err)
                writeDeferred?.completeExceptionally(err)
                descriptorWriteDeferred?.completeExceptionally(err)
                apReadyDeferred?.completeExceptionally(err)
            }
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS) {
                logBuffer?.log("BLE", "discoverServices ok (${gatt.services.size} services)")
                servicesDeferred?.complete(gatt)
            } else {
                logBuffer?.log("BLE", "discoverServices failed (status=$status)")
                servicesDeferred?.completeExceptionally(
                    IOException("GATT service discovery failed (status=$status)")
                )
            }
        }

        @Deprecated("Deprecated in Java")
        override fun onCharacteristicRead(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int
        ) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) return
            @Suppress("DEPRECATION")
            val value = characteristic.value ?: ByteArray(0)
            handleCharacteristicRead(characteristic.uuid, value, status)
        }

        override fun onCharacteristicRead(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
            status: Int
        ) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
            handleCharacteristicRead(characteristic.uuid, value, status)
        }

        override fun onCharacteristicWrite(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int
        ) {
            if (status == BluetoothGatt.GATT_SUCCESS) {
                logBuffer?.log("BLE", "onCharacteristicWrite ok uuid=${characteristic.uuid}")
                writeDeferred?.complete(characteristic.uuid)
            } else {
                logBuffer?.log("BLE", "onCharacteristicWrite err uuid=${characteristic.uuid} status=$status")
                writeDeferred?.completeExceptionally(
                    IOException("Write failed for ${characteristic.uuid} (status=$status)")
                )
            }
        }

        override fun onDescriptorWrite(
            gatt: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
            status: Int
        ) {
            if (status == BluetoothGatt.GATT_SUCCESS) {
                logBuffer?.log("BLE", "onDescriptorWrite ok chr=${descriptor.characteristic.uuid}")
                descriptorWriteDeferred?.complete(descriptor.characteristic.uuid)
            } else {
                logBuffer?.log("BLE", "onDescriptorWrite err chr=${descriptor.characteristic.uuid} status=$status")
                descriptorWriteDeferred?.completeExceptionally(
                    IOException("CCCD write failed for ${descriptor.characteristic.uuid} (status=$status)")
                )
            }
        }

        @Deprecated("Deprecated in Java")
        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic
        ) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) return
            @Suppress("DEPRECATION")
            val value = characteristic.value ?: ByteArray(0)
            handleCharacteristicChanged(characteristic.uuid, value)
        }

        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
            handleCharacteristicChanged(characteristic.uuid, value)
        }
    }

    private fun handleCharacteristicRead(uuid: UUID, value: ByteArray, status: Int) {
        val preview = if (uuid == FujiBleProtocol.CHR_WIFI_PASSWORD_UUID) {
            SessionLogBuffer.maskedSecretPreview(value)
        } else {
            SessionLogBuffer.hexPreview(value)
        }
        logBuffer?.log("BLE", "onCharacteristicRead uuid=$uuid status=$status data=$preview")
        if (status == BluetoothGatt.GATT_SUCCESS) {
            readDeferred?.complete(uuid to value)
        } else {
            readDeferred?.completeExceptionally(
                IOException("Characteristic read failed for $uuid (status=$status)")
            )
        }
    }

    private fun handleCharacteristicChanged(uuid: UUID, value: ByteArray) {
        val preview = if (uuid == FujiBleProtocol.CHR_WIFI_PASSWORD_UUID) {
            SessionLogBuffer.maskedSecretPreview(value)
        } else {
            SessionLogBuffer.hexPreview(value)
        }
        logBuffer?.log("BLE", "onCharacteristicChanged uuid=$uuid data=$preview")
        when (uuid) {
            FujiBleProtocol.CHR_WIFI_SSID_UUID -> {
                val parsed = FujiBleProtocol.parseCredentialString(value)
                if (parsed.isNotEmpty()) {
                    latestSsid = parsed
                }
            }
            FujiBleProtocol.CHR_WIFI_PASSWORD_UUID -> {
                passwordCharacteristicReadable = true
                val parsed = FujiBleProtocol.parsePassphraseString(value)
                if (parsed.isNotEmpty()) {
                    latestPassphrase = parsed
                }
            }
            FujiBleProtocol.CHR_WIFI_AP_STATE_IND_UUID -> {
                Log.d(TAG, "AP state indication: ${value.joinToString(" ") { "%02x".format(it) }}")
                if (FujiBleProtocol.isApStartingIndication(value)) {
                    apStartingSeen = true
                    logBuffer?.log("BLE", "AP starting indication (0x02) received")
                }
                if (FujiBleProtocol.isApReadyIndication(value)) {
                    logBuffer?.log("BLE", "AP ready indication (0x01) received")
                    apReadyDeferred?.complete(Unit)
                }
            }
            FujiBleProtocol.CHR_WIFI_READY_STATUS_UUID -> {
                if (FujiBleProtocol.isApReadyIndication(value)) {
                    logBuffer?.log("BLE", "WIFI_READY_STATUS (0x01) notification received")
                    apReadyDeferred?.complete(Unit)
                }
            }
            FujiBleProtocol.CHR_NOT1_UUID -> {
                timeSyncRequested = true
                val configured = FujiBleProtocol.isBleConfiguredNotification(value)
                logBuffer?.log("BLE", "CHR_NOT1 notification received (configured=$configured)")
            }
        }
    }

    @SuppressLint("MissingPermission")
    override suspend fun wakeCameraWifi(
        cameraMacAddress: String,
        onWakeStarted: () -> Unit
    ): CameraWifiCredentials = opMutex.withLock {
        ensureBluetoothConnectPermission()
        close()

        latestSsid = null
        latestPassphrase = null
        apStartingSeen = false
        timeSyncRequested = false
        passwordCharacteristicReadable = false

        val btManager = appContext.getSystemService(BluetoothManager::class.java)
            ?: throw IOException("BluetoothManager non disponibile")
        val adapter = btManager.adapter
            ?: throw IOException("BluetoothAdapter non disponibile")
        val device = try {
            adapter.getRemoteDevice(cameraMacAddress)
        } catch (e: IllegalArgumentException) {
            throw IOException("Indirizzo MAC BLE non valido: $cameraMacAddress", e)
        }

        val connDef = CompletableDeferred<BluetoothGatt>()
        connectDeferred = connDef
        gattConnectStartNs = System.nanoTime()
        logBuffer?.log("BLE", "connectGatt(mac=$cameraMacAddress, TRANSPORT_LE, bondState=${device.bondState})")

        val gatt = device.connectGatt(
            appContext,
            false,
            gattCallback,
            BluetoothDevice.TRANSPORT_LE
        ) ?: throw IOException("connectGatt ha restituito null")
        gattRef.set(gatt)

        try {
            withTimeout(GATT_OP_TIMEOUT_MS) {
                connDef.await()
            }

            val svcStartNs = System.nanoTime()
            val svcDef = CompletableDeferred<BluetoothGatt>()
            servicesDeferred = svcDef
            if (!gatt.discoverServices()) {
                throw IOException("Impossibile avviare discoverServices()")
            }
            withTimeout(GATT_OP_TIMEOUT_MS) {
                svcDef.await()
            }
            val servicePrefixes = gatt.services.joinToString(",") { it.uuid.toString().substring(0, 8) }
            logBuffer?.log(
                "BLE",
                "Service discovery completed in ${SessionLogBuffer.elapsedMsSince(svcStartNs)}ms (${gatt.services.size}: $servicePrefixes)"
            )

            onWakeStarted()

            val hasSecurePairService = gatt.getService(FujiBleProtocol.SVC_SECURE_PAIR_UUID) != null ||
                findCharacteristic(
                    gatt,
                    FujiBleProtocol.SVC_SECURE_PAIR_UUID,
                    FujiBleProtocol.CHR_SECURE_STATUS_UUID
                ) != null

            val selectedVariant = if (hasSecurePairService) {
                BleProtocolVariant.XAPP_SECURE
            } else {
                BleProtocolVariant.LEGACY_CAMERA_REMOTE
            }
            logBuffer?.log("BLE", "Selected BLE wake branch: $selectedVariant")

            return if (selectedVariant == BleProtocolVariant.XAPP_SECURE) {
                executeXAppSecureWake(gatt)
            } else {
                executeLegacyCameraRemoteWake(gatt)
            }
        } catch (t: Throwable) {
            logBuffer?.log("BLE", "wakeCameraWifi failed: ${t.message}")
            close()
            throw t
        }
    }

    private suspend fun executeXAppSecureWake(gatt: BluetoothGatt): CameraWifiCredentials {
        performXAppSecureHandshake(gatt)

        // Legge credenziali iniziali esposte da NOTX_SVC_UUID prima di sottoscriversi
        readCredentialPair(gatt)

        // Sottoscrive in ordine le caratteristiche GATT XApp (bluetooth.c / FujifilmSecure.cpp)
        subscribeCharacteristics(gatt, FujiBleProtocol.XAPP_SUBSCRIPTIONS)

        // Configura intervallo geotag e sincronizzazione orario se richiesti dal firmware X-T5
        configurePostSubscriptionXAppState(gatt, isXAppMode = true)

        releaseShutterAndDelay(gatt)

        val apReady = CompletableDeferred<Unit>()
        apReadyDeferred = apReady
        apStartingSeen = false

        val triggerChr = findCharacteristic(
            gatt,
            FujiBleProtocol.SVC_SHUTTER_UUID,
            FujiBleProtocol.CHR_WIFI_TRIGGER_UUID
        ) ?: throw IOException("Caratteristica CHR_WIFI_TRIGGER non trovata sulla fotocamera")

        writeCharacteristic(gatt, triggerChr, FujiBleProtocol.WIFI_TRIGGER_XAPP_PAYLOAD)

        waitForApActivation(gatt, apReady)

        // Rilegge sempre SSID e passphrase dopo l'attivazione AP per cogliere valori aggiornati
        readCredentialPair(gatt)

        // Breve assestamento radio 802.11 prima di lanciare WifiNetworkSpecifier
        delay(POST_AP_READY_SETTLE_MS)

        val ssid = latestSsid?.takeIf { it.isNotBlank() }
            ?: throw IOException("SSID Wi-Fi non esposto via BLE dalla fotocamera")
        val passphrase = latestPassphrase?.takeIf { it.isNotEmpty() }
        val isHidden = passwordCharacteristicReadable || passphrase != null

        logBuffer?.log(
            "BLE",
            "Wi-Fi wake OK [XAPP_SECURE]: ssid='$ssid' hasPass=${passphrase != null} isHidden=$isHidden"
        )
        return CameraWifiCredentials(
            ssid = ssid,
            passphrase = passphrase,
            bssid = null,
            isHidden = isHidden,
            detectedVariant = BleProtocolVariant.XAPP_SECURE
        )
    }

    private suspend fun executeLegacyCameraRemoteWake(gatt: BluetoothGatt): CameraWifiCredentials {
        val idenChr = findCharacteristic(gatt, FujiBleProtocol.SVC_PAIR_UUID, FujiBleProtocol.CHR_IDEN_UUID)
        if (idenChr != null) {
            runCatching {
                writeCharacteristic(
                    gatt,
                    idenChr,
                    FujiBleProtocol.DEFAULT_CLIENT_NAME.toByteArray(Charsets.UTF_8)
                )
            }.onFailure { err ->
                logBuffer?.log("BLE", "Legacy CHR_IDEN write warning: ${err.message}")
            }
        } else {
            logBuffer?.log("BLE", "Legacy CHR_IDEN absent")
        }

        // Legge eventuale SSID iniziale (su Camera Remote la password WPA2 spesso è assente / AP aperto)
        readCredentialPair(gatt)

        // Sottoscrive solo alle caratteristiche effettivamente presenti sul corpo Camera Remote
        subscribeCharacteristics(gatt, FujiBleProtocol.LEGACY_SUBSCRIPTIONS)

        releaseShutterAndDelay(gatt)

        val apReady = CompletableDeferred<Unit>()
        apReadyDeferred = apReady
        apStartingSeen = false

        val triggerChr = findCharacteristic(
            gatt,
            FujiBleProtocol.SVC_SHUTTER_UUID,
            FujiBleProtocol.CHR_WIFI_TRIGGER_UUID
        ) ?: throw IOException("Caratteristica CHR_WIFI_TRIGGER non trovata sulla fotocamera Camera Remote")

        writeCharacteristic(gatt, triggerChr, FujiBleProtocol.WIFI_TRIGGER_LEGACY_PAYLOAD)

        val hasStatusMonitor = findCharacteristic(
            gatt,
            FujiBleProtocol.SVC_CONF_UUID,
            FujiBleProtocol.CHR_WIFI_AP_STATE_IND_UUID
        ) != null || findCharacteristic(
            gatt,
            FujiBleProtocol.SVC_NOTX_UUID,
            FujiBleProtocol.CHR_WIFI_READY_STATUS_UUID
        ) != null

        if (hasStatusMonitor) {
            waitForApActivation(gatt, apReady)
        } else {
            logBuffer?.log("BLE", "Legacy body lacks AP status chars; settling ${AP_STARTING_EXTRA_SETTLE_MS}ms")
            delay(AP_STARTING_EXTRA_SETTLE_MS)
        }

        readCredentialPair(gatt)
        delay(POST_AP_READY_SETTLE_MS)

        val ssid = latestSsid?.takeIf { it.isNotBlank() }
            ?: throw IOException("SSID Wi-Fi non esposto via BLE dalla fotocamera Camera Remote")
        val passphrase = latestPassphrase?.takeIf { it.isNotEmpty() }

        logBuffer?.log(
            "BLE",
            "Wi-Fi wake OK [LEGACY_CAMERA_REMOTE]: ssid='$ssid' hasPass=${passphrase != null} isHidden=false"
        )
        return CameraWifiCredentials(
            ssid = ssid,
            passphrase = passphrase,
            bssid = null,
            isHidden = false,
            detectedVariant = BleProtocolVariant.LEGACY_CAMERA_REMOTE
        )
    }

    private suspend fun releaseShutterAndDelay(gatt: BluetoothGatt) {
        findCharacteristic(gatt, FujiBleProtocol.SVC_SHUTTER_UUID, FujiBleProtocol.CHR_SHUTTER_UUID)
            ?.let { shutterChr ->
                runCatching {
                    writeCharacteristic(gatt, shutterChr, FujiBleProtocol.SHUTTER_CMD_PREFIX)
                    writeCharacteristic(gatt, shutterChr, FujiBleProtocol.SHUTTER_RELEASE_PAYLOAD)
                }.onFailure { err ->
                    logBuffer?.log("BLE", "Optional shutter release warning: ${err.message}")
                }
            }
        delay(PRE_WIFI_TRIGGER_DELAY_MS)
    }

    @SuppressLint("MissingPermission")
    override fun close() {
        gattConnected.set(false)
        connectDeferred?.cancel()
        servicesDeferred?.cancel()
        readDeferred?.cancel()
        writeDeferred?.cancel()
        descriptorWriteDeferred?.cancel()
        apReadyDeferred?.cancel()

        val gatt = gattRef.getAndSet(null) ?: return
        runCatching { gatt.disconnect() }
        runCatching { gatt.close() }
    }

    private suspend fun performXAppSecureHandshake(gatt: BluetoothGatt) {
        val secureStatus = findCharacteristic(
            gatt,
            FujiBleProtocol.SVC_SECURE_PAIR_UUID,
            FujiBleProtocol.CHR_SECURE_STATUS_UUID
        )
        if (secureStatus != null) {
            val status = try {
                readCharacteristic(gatt, secureStatus)
            } catch (t: Throwable) {
                throw IOException(
                    "Autenticazione BLE fallita (lettura stato): riassocia la fotocamera dal menu Bluetooth",
                    t
                )
            }
            if (status.size < 4) {
                throw IOException(
                    "Autenticazione BLE fallita (risposta non valida da ${status.size}B): riassocia la fotocamera dal menu Bluetooth"
                )
            }
            val ack = status.copyOf()
            ack[3] = FujiBleProtocol.SECURE_STATUS_ACK_BYTE
            try {
                writeCharacteristic(gatt, secureStatus, ack)
            } catch (t: Throwable) {
                throw IOException(
                    "Autenticazione BLE fallita (scrittura ACK): riassocia la fotocamera dal menu Bluetooth",
                    t
                )
            }
        }

        val idenChr = findCharacteristic(gatt, FujiBleProtocol.SVC_SECURE_PAIR_UUID, FujiBleProtocol.CHR_IDEN_UUID)
            ?: findCharacteristic(gatt, FujiBleProtocol.SVC_PAIR_UUID, FujiBleProtocol.CHR_IDEN_UUID)
        if (idenChr != null) {
            runCatching {
                writeCharacteristic(
                    gatt,
                    idenChr,
                    FujiBleProtocol.DEFAULT_CLIENT_NAME.toByteArray(Charsets.UTF_8)
                )
            }.onFailure { err ->
                logBuffer?.log("BLE", "CHR_IDEN write warning: ${err.message}")
            }
        } else {
            logBuffer?.log("BLE", "CHR_IDEN characteristic not found")
        }

        logBuffer?.log("BLE", "XApp secure handshake complete")
    }

    private suspend fun subscribeCharacteristics(
        gatt: BluetoothGatt,
        specs: List<GattSubscriptionSpec>
    ) {
        for (spec in specs) {
            val chr = gatt.getService(spec.serviceUuid)?.getCharacteristic(spec.characteristicUuid)
                ?: if (spec.required) findCharacteristic(gatt, spec.serviceUuid, spec.characteristicUuid) else null
            if (chr == null) {
                logBuffer?.log("BLE", "Subscription ${spec.name} absent")
                continue
            }
            try {
                enableCccd(gatt, chr)
            } catch (t: Throwable) {
                if (spec.required) {
                    throw t
                }
                logBuffer?.log("BLE", "Optional subscription ${spec.name} failed: ${errMessageOrType(t)}")
            }
        }
    }

    private fun errMessageOrType(t: Throwable): String = t.message ?: t::class.java.simpleName

    private suspend fun configurePostSubscriptionXAppState(gatt: BluetoothGatt, isXAppMode: Boolean) {
        if (isXAppMode) {
            val syncChr = findCharacteristic(
                gatt,
                FujiBleProtocol.SVC_NOTX_UUID,
                FujiBleProtocol.CHR_GEOTAG_SYNC_INTERVAL_UUID
            )
            if (syncChr != null) {
                runCatching {
                    writeCharacteristic(gatt, syncChr, FujiBleProtocol.GEOTAG_SYNC_INTERVAL_PAYLOAD)
                }.onFailure { err ->
                    logBuffer?.log("BLE", "GEOTAG_SYNC_INTERVAL write warning: ${err.message}")
                }
            }
        }

        val timeChr = findCharacteristic(
            gatt,
            FujiBleProtocol.SVC_UNKNOWN3_UUID,
            FujiBleProtocol.CHR_UNKNOWN_TIME_UUID
        )
        if (timeChr != null && (timeSyncRequested || isXAppMode)) {
            runCatching {
                writeCharacteristic(gatt, timeChr, FujiBleProtocol.buildCameraTimestampPayload())
            }.onFailure { err ->
                logBuffer?.log("BLE", "CHR_UNKNOWN_TIME sync warning: ${err.message}")
            }
        }
    }

    private suspend fun waitForApActivation(
        gatt: BluetoothGatt,
        apReady: CompletableDeferred<Unit>
    ) {
        val statusChr = findCharacteristic(
            gatt,
            FujiBleProtocol.SVC_NOTX_UUID,
            FujiBleProtocol.CHR_WIFI_READY_STATUS_UUID
        )
        val apIndChr = findCharacteristic(
            gatt,
            FujiBleProtocol.SVC_CONF_UUID,
            FujiBleProtocol.CHR_WIFI_AP_STATE_IND_UUID
        )

        var lastStatusByte: Byte? = null
        repeat(AP_POLL_MAX_SLICES) { sliceIndex ->
            val signaled = withTimeoutOrNull(AP_POLL_SLICE_MS) {
                apReady.await()
                true
            } ?: false
            if (signaled) {
                return
            }

            for (chr in listOfNotNull(statusChr, apIndChr)) {
                if ((chr.properties and BluetoothGattCharacteristic.PROPERTY_READ) == 0) continue
                val bytes = runCatching { readCharacteristic(gatt, chr) }.getOrNull() ?: continue
                if (bytes.isEmpty()) continue
                lastStatusByte = bytes[0]
                if (FujiBleProtocol.isApReadyIndication(bytes)) {
                    logBuffer?.log("BLE", "AP ready confirmed via read on ${chr.uuid}")
                    return
                }
                if (chr.uuid == FujiBleProtocol.CHR_WIFI_AP_STATE_IND_UUID &&
                    FujiBleProtocol.isApStartingIndication(bytes)
                ) {
                    apStartingSeen = true
                }
            }

            logBuffer?.log(
                "BLE",
                "Waiting AP activation slice=${sliceIndex + 1}/$AP_POLL_MAX_SLICES starting=$apStartingSeen lastStatus=${
                    lastStatusByte?.let { "0x%02X".format(it) } ?: "none"
                }"
            )
        }

        if (apStartingSeen) {
            logBuffer?.log("BLE", "AP starting (0x02) observed without 0x01; settling 1500ms")
            delay(AP_STARTING_EXTRA_SETTLE_MS)
            return
        }

        if (lastStatusByte != null) {
            throw IOException(
                "La X-T5 non ha avviato il Wi-Fi (stato=0x%02X). Torna alla schermata di scatto (Live View) sulla fotocamera e riprova."
                    .format(lastStatusByte)
            )
        }
        throw IOException(
            "La X-T5 non ha confermato l'avvio dell'Access Point Wi-Fi. Assicurati che la fotocamera sia accesa in Live View (non nei menu) e riprova."
        )
    }

    private suspend fun readCredentialPair(gatt: BluetoothGatt) {
        findCharacteristic(gatt, FujiBleProtocol.SVC_NOTX_UUID, FujiBleProtocol.CHR_WIFI_SSID_UUID)
            ?.let { ssidChr ->
                val raw = runCatching { readCharacteristic(gatt, ssidChr) }.getOrNull()
                if (raw != null) {
                    val parsed = FujiBleProtocol.parseCredentialString(raw)
                    if (parsed.isNotEmpty()) {
                        latestSsid = parsed
                    }
                }
            }

        findCharacteristic(gatt, FujiBleProtocol.SVC_NOTX_UUID, FujiBleProtocol.CHR_WIFI_PASSWORD_UUID)
            ?.let { pwdChr ->
                val raw = runCatching { readCharacteristic(gatt, pwdChr) }.getOrNull()
                if (raw != null) {
                    passwordCharacteristicReadable = true
                    val parsed = FujiBleProtocol.parsePassphraseString(raw)
                    if (parsed.isNotEmpty()) {
                        latestPassphrase = parsed
                    }
                }
            }
    }

    private fun findCharacteristic(
        gatt: BluetoothGatt,
        preferredServiceUuid: UUID,
        characteristicUuid: UUID
    ): BluetoothGattCharacteristic? {
        gatt.getService(preferredServiceUuid)?.getCharacteristic(characteristicUuid)?.let { return it }
        return gatt.services.firstNotNullOfOrNull { it.getCharacteristic(characteristicUuid) }
    }

    @SuppressLint("MissingPermission")
    private suspend fun enableCccd(
        gatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic
    ) {
        val props = characteristic.properties
        val supportsIndicate = (props and BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0
        val supportsNotify = (props and BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0
        if (!supportsIndicate && !supportsNotify) return

        gatt.setCharacteristicNotification(characteristic, true)
        val cccd = characteristic.getDescriptor(FujiBleProtocol.CCCD_UUID) ?: return
        val value = if (supportsIndicate) {
            BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
        } else {
            BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        }
        val modeLabel = if (supportsIndicate) "INDICATE" else "NOTIFY"

        withGattRetry("enableCccd($modeLabel, ${characteristic.uuid})") {
            val def = CompletableDeferred<UUID>()
            descriptorWriteDeferred = def
            logBuffer?.log("BLE", "writeDescriptor CCCD $modeLabel chr=${characteristic.uuid}")

            val started = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                gatt.writeDescriptor(cccd, value) == BluetoothStatusCodes.SUCCESS
            } else {
                @Suppress("DEPRECATION")
                cccd.value = value
                @Suppress("DEPRECATION")
                gatt.writeDescriptor(cccd)
            }
            if (!started) {
                throw IOException("Impossibile scrivere CCCD per ${characteristic.uuid}")
            }
            withTimeout(GATT_OP_TIMEOUT_MS) {
                def.await()
            }
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun readCharacteristic(
        gatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic
    ): ByteArray = withGattRetry("readCharacteristic(${characteristic.uuid})") {
        val def = CompletableDeferred<Pair<UUID, ByteArray>>()
        readDeferred = def
        if (!gatt.readCharacteristic(characteristic)) {
            throw IOException("readCharacteristic(${characteristic.uuid}) ha restituito false")
        }
        val (_, bytes) = withTimeout(GATT_OP_TIMEOUT_MS) {
            def.await()
        }
        bytes
    }

    @SuppressLint("MissingPermission")
    private suspend fun writeCharacteristic(
        gatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        payload: ByteArray
    ) {
        val writeType = if ((characteristic.properties and BluetoothGattCharacteristic.PROPERTY_WRITE) != 0) {
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        } else {
            BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        }
        val writePreview = if (characteristic.uuid == FujiBleProtocol.CHR_WIFI_PASSWORD_UUID) {
            SessionLogBuffer.maskedSecretPreview(payload)
        } else {
            SessionLogBuffer.hexPreview(payload)
        }

        withGattRetry("writeCharacteristic(${characteristic.uuid})") {
            val def = CompletableDeferred<UUID>()
            writeDeferred = def
            logBuffer?.log("BLE", "writeCharacteristic uuid=${characteristic.uuid} type=$writeType data=$writePreview")

            val started = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                gatt.writeCharacteristic(
                    characteristic,
                    payload,
                    writeType
                ) == BluetoothStatusCodes.SUCCESS
            } else {
                @Suppress("DEPRECATION")
                characteristic.value = payload
                @Suppress("DEPRECATION")
                characteristic.writeType = writeType
                @Suppress("DEPRECATION")
                gatt.writeCharacteristic(characteristic)
            }
            if (!started) {
                throw IOException("writeCharacteristic(${characteristic.uuid}) ha restituito false")
            }
            withTimeout(GATT_OP_TIMEOUT_MS) {
                def.await()
            }
        }
    }

    private suspend inline fun <T> withGattRetry(
        opName: String,
        crossinline block: suspend () -> T
    ): T {
        return try {
            block()
        } catch (first: Throwable) {
            if (first is CancellationException && first !is TimeoutCancellationException) {
                throw first
            }
            if (!gattConnected.get()) {
                throw first
            }
            logBuffer?.log("BLE", "$opName retry in ${GATT_RETRY_DELAY_MS}ms (${first.message})")
            delay(GATT_RETRY_DELAY_MS)
            if (!gattConnected.get()) {
                throw first
            }
            block()
        }
    }

    private fun ensureBluetoothConnectPermission() {
        val granted = ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.BLUETOOTH_CONNECT
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) {
            throw SecurityException("Permesso BLUETOOTH_CONNECT non concesso")
        }
    }

    companion object {
        private const val TAG = "BleWakeManager"
        private const val GATT_OP_TIMEOUT_MS = 10_000L
        private const val GATT_RETRY_DELAY_MS = 350L
        private const val PRE_WIFI_TRIGGER_DELAY_MS = 1_000L
        private const val AP_POLL_SLICE_MS = 5_000L
        private const val AP_POLL_MAX_SLICES = 3
        private const val AP_STARTING_EXTRA_SETTLE_MS = 1_500L
        private const val POST_AP_READY_SETTLE_MS = 450L
    }
}
