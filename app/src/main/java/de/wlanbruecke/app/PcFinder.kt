package de.wlanbruecke.app

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.net.Inet4Address

/** Findet den gekoppelten PC im WLAN wieder, wenn der Router ihm eine neue IP gegeben hat. */
class PcFinder(
    context: Context,
    private val config: BridgeConfig,
    private val client: BridgeClient
) {
    private val nsd = context.getSystemService(NsdManager::class.java)

    /** Liefert die Kopplung mit neuer Adresse oder null, wenn es keine neue gibt. */
    suspend fun relocate(pc: PairingData): PairingData? = withContext(Dispatchers.IO) {
        if (pc.fingerprint.isEmpty()) return@withContext null
        val address = discover(serviceName(pc.fingerprint)) ?: return@withContext null
        val moved = pc.copy(baseUrl = address)
        // Den Namen kann jedes Gerät im WLAN vorgeben, das Zertifikat nicht.
        if (moved == pc || client.ping(moved).isFailure) return@withContext null
        config.updateAddress(from = pc, to = moved)
        moved
    }

    suspend fun discover(name: String): String? = mutex.withLock {
        val found = CompletableDeferred<String?>()
        val listener = DiscoveryListener(name, found)
        try {
            nsd.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
            withTimeoutOrNull(SEARCH_MS) { found.await() }
        } finally {
            // Wirft, falls die Suche gar nicht erst gestartet ist.
            runCatching { nsd.stopServiceDiscovery(listener) }
        }
    }

    private inner class DiscoveryListener(
        private val name: String,
        private val found: CompletableDeferred<String?>
    ) : NsdManager.DiscoveryListener {
        override fun onServiceFound(info: NsdServiceInfo) {
            // startsWith: Bei doppelten Namen hängt mDNS " (2)" an.
            if (!info.serviceName.startsWith(name)) return
            @Suppress("DEPRECATION") // Der Nachfolger existiert erst ab Android 14.
            runCatching { nsd.resolveService(info, ResolveListener(found)) }
        }

        override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
            found.complete(null)
        }

        override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
        override fun onDiscoveryStarted(serviceType: String) = Unit
        override fun onDiscoveryStopped(serviceType: String) = Unit
        override fun onServiceLost(info: NsdServiceInfo) = Unit
    }

    private class ResolveListener(
        private val found: CompletableDeferred<String?>
    ) : NsdManager.ResolveListener {
        override fun onServiceResolved(info: NsdServiceInfo) {
            @Suppress("DEPRECATION")
            val host = info.host as? Inet4Address ?: return
            found.complete("https://${host.hostAddress}:${info.port}")
        }

        override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) = Unit
    }

    companion object {
        const val SERVICE_TYPE = "_wlanbruecke._tcp"
        private const val SEARCH_MS = 5_000L

        // Android erlaubt nur begrenzt viele Suchen gleichzeitig.
        private val mutex = Mutex()

        /** Muss zu service_name() in windows/discovery.py passen. */
        fun serviceName(fingerprint: String) = "WLAN-Bruecke-${fingerprint.take(12)}"
    }
}
