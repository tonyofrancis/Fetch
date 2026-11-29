package com.tonyodev.fetch2rx

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.tonyodev.fetch2.Download
import com.tonyodev.fetch2.FetchConfiguration
import com.tonyodev.fetch2.Request
import com.tonyodev.fetch2.Status
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowNetworkCapabilities
import java.io.File
import java.time.Duration
import java.util.concurrent.atomic.AtomicReference

@RunWith(AndroidJUnit4::class)
class RxFetchTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var rxFetch: RxFetch

    @Before
    fun setUp() {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = ShadowNetworkCapabilities.newInstance()
        shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        shadowOf(cm).setNetworkCapabilities(cm.activeNetwork, caps)
        rxFetch = RxFetch.getRxInstance(FetchConfiguration.Builder(context)
            .setNamespace("rx-${System.nanoTime()}")
            .enableAutoStart(false)
            .build())
    }

    @After
    fun tearDown() {
        rxFetch.close()
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun <T> await(convertible: Convertible<T>): T {
        val result = AtomicReference<T>()
        val error = AtomicReference<Throwable>()
        convertible.flowable.subscribe({ result.set(it) }, { error.set(it) })
        val deadline = System.currentTimeMillis() + 10_000
        while (result.get() == null && error.get() == null && System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(20))
            Thread.sleep(5)
        }
        error.get()?.let { throw it }
        return result.get() ?: run { fail("timed out"); throw IllegalStateException() }
    }

    /** These methods existed on Fetch but were missing from RxFetch. */
    @Test
    fun pauseAllResumeAllAndMultiStatusQueryWork() {
        val dir = File(context.filesDir, "rx").apply { mkdirs() }
        await(rxFetch.enqueue(listOf(
            Request("https://example.com/a", File(dir, "a").absolutePath),
            Request("https://example.com/b", File(dir, "b").absolutePath))))

        val paused: List<Download> = await(rxFetch.pauseAll())
        assertEquals(2, paused.size)
        assertEquals(2, await(rxFetch.getDownloadsWithStatus(listOf(Status.PAUSED, Status.FAILED))).size)

        val resumed: List<Download> = await(rxFetch.resumeAll())
        assertEquals(2, resumed.size)
        assertEquals(0, await(rxFetch.getDownloadsWithStatus(listOf(Status.PAUSED))).size)
    }
}
