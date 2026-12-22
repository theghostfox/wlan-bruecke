package de.wlanbruecke.app

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Braucht ein Gerät oder einen Emulator: gradle connectedDebugAndroidTest */
class PcFinderTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val finder = PcFinder(context, BridgeConfig(context), BridgeClient())

    @Test
    fun announcedPcIsFound() {
        val nsd = context.getSystemService(NsdManager::class.java)
        val registered = CountDownLatch(1)
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) = registered.countDown()
            override fun onRegistrationFailed(info: NsdServiceInfo, errorCode: Int) = Unit
            override fun onServiceUnregistered(info: NsdServiceInfo) = Unit
            override fun onUnregistrationFailed(info: NsdServiceInfo, errorCode: Int) = Unit
        }
        val info = NsdServiceInfo().apply {
            serviceName = PcFinder.serviceName("ABCDEFGHIJKLMNOP")
            serviceType = PcFinder.SERVICE_TYPE
            port = 8765
        }
        nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener)
        try {
            assertTrue(registered.await(20, TimeUnit.SECONDS))
            val address = runBlocking { finder.discover("WLAN-Bruecke-ABCDEFGHIJKL") }
            assertTrue("$address", address!!.matches(Regex("https://[0-9.]+:8765")))
            assertNull(runBlocking { finder.discover("WLAN-Bruecke-andererPC") })
        } finally {
            nsd.unregisterService(listener)
        }
    }
}
