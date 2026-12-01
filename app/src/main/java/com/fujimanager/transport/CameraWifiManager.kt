package com.fujimanager.transport

import android.content.Context
import android.net.ConnectivityManager
import android.net.MacAddress
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiNetworkSpecifier
import android.util.Log
import androidx.compose.runtime.Immutable
import com.fujimanager.diagnostics.SessionLogBuffer
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Riferimento alla rete Wi-Fi effimera della fotocamera collegata tramite
 * `WifiNetworkSpecifier`.
 */
@Immutable
data class BoundWifiSession(
    val networkHandle: Long,
    val ssid: String
)

/**
 * Contratto per il join alla rete Wi-Fi locale della fotocamera.
 */
interface WifiApGateway {
    suspend fun joinCameraAp(
        ssid: String,
        passphrase: String?,
        bssid: String? = null,
        onNetworkLost: () -> Unit
    ): BoundWifiSession

    fun release()
}

/**
 * Gestore connessione Wi-Fi senza internet (`NET_CAPABILITY_INTERNET` rimossa)
 * con protezione atomica contro falsi `onNetworkLost` durante `release()`.
 */
class CameraWifiManager(
    context: Context,
    private val logBuffer: SessionLogBuffer? = null
) : WifiApGateway {

    private val appContext = context.applicationContext
    private val connectivityManager =
        appContext.getSystemService(ConnectivityManager::class.java)
            ?: error("ConnectivityManager non disponibile")

    private class CallbackSlot(
        val callback: ConnectivityManager.NetworkCallback,
        val releasedManually: AtomicBoolean = AtomicBoolean(false),
        val availableHandled: AtomicBoolean = AtomicBoolean(false)
    )

    private val activeSlot = AtomicReference<CallbackSlot?>(null)

    override suspend fun joinCameraAp(
        ssid: String,
        passphrase: String?,
        bssid: String?,
        onNetworkLost: () -> Unit
    ): BoundWifiSession {
        release()

        val specifierBuilder = WifiNetworkSpecifier.Builder()
            .setSsid(ssid)

        if (!passphrase.isNullOrEmpty()) {
            specifierBuilder.setWpa2Passphrase(passphrase)
        }
        if (!bssid.isNullOrBlank()) {
            runCatching { MacAddress.fromString(bssid) }.getOrNull()?.let { mac ->
                specifierBuilder.setBssid(mac)
            }
        }

        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .setNetworkSpecifier(specifierBuilder.build())
            .build()

        return suspendCancellableCoroutine { cont ->
            val requestStartNs = System.nanoTime()
            logBuffer?.log(
                "WIFI",
                "requestNetwork WifiNetworkSpecifier ssid='$ssid' hasPass=${!passphrase.isNullOrEmpty()} bssid=${bssid ?: "none"}"
            )
            lateinit var slot: CallbackSlot
            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    if (slot.releasedManually.get()) return
                    if (!slot.availableHandled.compareAndSet(false, true)) return
                    val handle = network.networkHandle
                    val elapsedMs = SessionLogBuffer.elapsedMsSince(requestStartNs)
                    Log.d(TAG, "Joined camera Wi-Fi AP '$ssid' (netHandle=$handle)")
                    logBuffer?.log("WIFI", "onAvailable ssid='$ssid' netHandle=$handle in ${elapsedMs}ms")
                    if (cont.isActive) {
                        cont.resume(BoundWifiSession(networkHandle = handle, ssid = ssid))
                    }
                }

                override fun onUnavailable() {
                    if (slot.releasedManually.get()) return
                    activeSlot.compareAndSet(slot, null)
                    val elapsedMs = SessionLogBuffer.elapsedMsSince(requestStartNs)
                    logBuffer?.log("WIFI", "onUnavailable ssid='$ssid' after ${elapsedMs}ms")
                    if (cont.isActive) {
                        cont.resumeWithException(
                            IOException("Rete Wi-Fi '$ssid' non disponibile o richiesta rifiutata")
                        )
                    }
                }

                override fun onLost(network: Network) {
                    if (slot.releasedManually.get()) {
                        Log.d(TAG, "Ignoring expected onLost during manual release")
                        return
                    }
                    activeSlot.compareAndSet(slot, null)
                    logBuffer?.log("WIFI", "onLost unexpected ssid='$ssid' (netHandle=${network.networkHandle})")
                    if (cont.isActive) {
                        cont.resumeWithException(IOException("Connessione Wi-Fi '$ssid' persa prima dell'uso"))
                    } else if (slot.availableHandled.get()) {
                        onNetworkLost()
                    }
                }
            }

            slot = CallbackSlot(callback = callback)
            activeSlot.set(slot)

            cont.invokeOnCancellation {
                if (activeSlot.compareAndSet(slot, null)) {
                    slot.releasedManually.set(true)
                    runCatching { connectivityManager.unregisterNetworkCallback(callback) }
                }
            }

            try {
                connectivityManager.requestNetwork(request, callback, JOIN_TIMEOUT_MS)
            } catch (t: Throwable) {
                activeSlot.compareAndSet(slot, null)
                slot.releasedManually.set(true)
                if (cont.isActive) {
                    cont.resumeWithException(t)
                }
            }
        }
    }

    override fun release() {
        val slot = activeSlot.getAndSet(null) ?: return
        slot.releasedManually.set(true)
        logBuffer?.log("WIFI", "release() manual unregisterNetworkCallback")
        runCatching {
            connectivityManager.unregisterNetworkCallback(slot.callback)
        }.onFailure { err ->
            Log.w(TAG, "unregisterNetworkCallback ignored: ${err.message}")
        }
    }

    companion object {
        private const val TAG = "CameraWifiManager"
        private const val JOIN_TIMEOUT_MS = 25_000
    }
}
