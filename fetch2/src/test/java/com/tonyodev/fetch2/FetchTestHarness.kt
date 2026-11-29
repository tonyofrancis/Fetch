package com.tonyodev.fetch2

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Looper
import org.robolectric.shadows.ShadowNetworkCapabilities
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.fail
import org.robolectric.Shadows.shadowOf
import java.io.File
import java.time.Duration

/**
 * Runs a real [Fetch] instance under Robolectric. Fetch's background thread is a real HandlerThread;
 * results come back on the main looper, which the test drives with [awaitMain].
 */
class FetchTestHarness(
    validated: Boolean = true,
    val namespace: String = "harness-${System.nanoTime()}",
    configure: FetchConfiguration.Builder.() -> Unit = {}
) {

    val context: Context = ApplicationProvider.getApplicationContext()

    init {
        setActiveWifiNetwork(context, validated)
    }

    val dir: File = File(context.filesDir, namespace).apply { mkdirs() }
    val fetch: Fetch = Fetch.getInstance(
        FetchConfiguration.Builder(context)
            .setNamespace(namespace)
            .apply(configure)
            .build()
    )

    fun file(name: String): String = File(dir, name).absolutePath

    /** Pumps the main looper until [condition] holds or the timeout passes. */
    fun awaitMain(timeoutMillis: Long = 10_000, message: String = "condition", condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMillis
        while (System.currentTimeMillis() < deadline) {
            // Advancing the main looper also advances Robolectric's SystemClock, which background
            // HandlerThreads use for postDelayed work (e.g. the priority queue's 500 ms tick).
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(50))
            if (condition()) return
            Thread.sleep(10)
        }
        fail("Timed out waiting for $message")
    }

    companion object {
        /** Robolectric's default network has no capabilities, so Fetch would treat the device as offline. */
        fun setActiveWifiNetwork(context: Context, validated: Boolean, captivePortal: Boolean = false) {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val caps = ShadowNetworkCapabilities.newInstance()
            shadowOf(caps).addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            if (validated) shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            if (captivePortal) shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL)
            shadowOf(cm).setNetworkCapabilities(cm.activeNetwork, caps)
        }
    }

    fun close() {
        if (!fetch.isClosed) fetch.close()
        shadowOf(Looper.getMainLooper()).idle()
        dir.deleteRecursively()
    }
}
