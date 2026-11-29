package com.tonyodev.fetch2.fetch

import android.content.Context
import android.net.ConnectivityManager
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.tonyodev.fetch2.AbstractFetchGroupListener
import com.tonyodev.fetch2.ContentDispatcher
import com.tonyodev.fetch2.Download
import com.tonyodev.fetch2.Error
import com.tonyodev.fetch2.Fetch
import com.tonyodev.fetch2.FetchConfiguration
import com.tonyodev.fetch2.FetchGroup
import com.tonyodev.fetch2.FetchGroupObserver
import com.tonyodev.fetch2.FetchTestHarness
import com.tonyodev.fetch2.Request
import com.tonyodev.fetch2.Status
import com.tonyodev.fetch2.database.DownloadInfo
import com.tonyodev.fetch2.model.FetchGroupInfo
import com.tonyodev.fetch2.randomBytes
import com.tonyodev.fetch2core.Reason
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

@RunWith(AndroidJUnit4::class)
class LifecycleAndThreadingTest {

    private val server = MockWebServer()
    private val harnesses = mutableListOf<FetchTestHarness>()

    @After
    fun tearDown() {
        harnesses.forEach { it.close() }
        server.shutdown()
    }

    private fun harness(validated: Boolean = true, configure: FetchConfiguration.Builder.() -> Unit = {}) =
        FetchTestHarness(validated, configure = configure).also { harnesses.add(it) }

    private fun FetchTestHarness.status(id: Int): Status? {
        val result = AtomicReference<Download?>()
        val done = AtomicBoolean(false)
        fetch.getDownload(id) { result.set(it); done.set(true) }
        awaitMain(message = "getDownload") { done.get() }
        return result.get()?.status
    }

    private fun networkCallbackCount(context: Context): Int {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        return shadowOf(cm).networkCallbacks.size
    }

    /** Regression (3.4.0): NET_CAPABILITY_VALIDATED was required, so LAN-only or captive Wi-Fi never started downloads. */
    @Test
    fun downloadsStartOnNetworksThatAreNotValidated() {
        server.dispatcher = ContentDispatcher(randomBytes(4096), supportsRanges = true)
        server.start()
        val h = harness(validated = false)
        val ok = AtomicReference<Request>()
        h.fetch.enqueue(Request(server.url("/lan").toString(), h.file("lan.bin")), { ok.set(it) }, null)
        h.awaitMain(message = "enqueue") { ok.get() != null }

        h.awaitMain(message = "download on unvalidated network") { h.status(ok.get().id) == Status.COMPLETED }
    }

    /** Regression: each extra instance on a namespace registered a network callback that was never unregistered. */
    @Test
    fun instancesSharingANamespaceShareOneNetworkCallback() {
        val h = harness(configure = { enableAutoStart(false) })
        val before = networkCallbackCount(h.context)
        val config = h.fetch.fetchConfiguration

        val extra = List(5) { Fetch.getInstance(config) }
        assertEquals(before, networkCallbackCount(h.context))

        extra.forEach { it.close() }
        h.fetch.close()
        h.awaitMain(message = "namespace teardown") { networkCallbackCount(h.context) == before - 1 }
    }

    /** Regression: every namespace lifecycle leaked a live "FetchNotificationsIO" thread. */
    @Test
    fun closingTheLastInstanceStopsTheNotificationThread() {
        fun liveNotificationThreads() = Thread.getAllStackTraces().keys.count { it.name == "FetchNotificationsIO" && it.isAlive }
        val before = liveNotificationThreads()

        repeat(3) {
            val h = FetchTestHarness(configure = { enableAutoStart(false) })
            h.close()
        }

        val deadline = System.currentTimeMillis() + 5_000
        while (liveNotificationThreads() > before && System.currentTimeMillis() < deadline) Thread.sleep(20)
        assertEquals(before, liveNotificationThreads())
    }

    /** Regression: closing Fetch quit the looper of a background handler the app supplied. */
    @Test
    fun closeDoesNotQuitAnAppSuppliedBackgroundThread() {
        val appThread = HandlerThread("app-owned").apply { start() }
        val h = harness(configure = { enableAutoStart(false); setBackgroundHandler(Handler(appThread.looper)) })

        h.fetch.close()

        val ran = AtomicBoolean(false)
        Handler(appThread.looper).post { ran.set(true) }
        h.awaitMain(message = "app thread still running") { ran.get() }
        assertTrue(appThread.isAlive)
        appThread.quitSafely()
    }

    /** Regression: group listener callbacks other than onAdded ran on background threads. */
    @Test
    fun groupListenerCallbacksRunOnTheMainThread() {
        server.dispatcher = ContentDispatcher(randomBytes(8192), supportsRanges = true)
        server.start()
        val h = harness()
        val completedLooper = AtomicReference<Looper?>()
        val completed = AtomicBoolean(false)
        h.fetch.addListener(object : AbstractFetchGroupListener() {
            override fun onCompleted(groupId: Int, download: Download, fetchGroup: FetchGroup) {
                completedLooper.set(Looper.myLooper())
                completed.set(true)
            }
        })
        h.fetch.enqueue(Request(server.url("/g").toString(), h.file("g.bin")).apply { groupId = 7 }, null, null)

        h.awaitMain(message = "group onCompleted") { completed.get() }
        assertSame(Looper.getMainLooper(), completedLooper.get())
    }

    /** Regression: the list enqueue without an error callback never called back when the whole call failed. */
    @Test
    fun enqueueListReportsFailuresThroughItsOnlyCallback() {
        val h = harness(configure = { enableAutoStart(false) })
        val same = h.file("same.bin")
        val requests = listOf(Request("https://example.com/1", same), Request("https://example.com/2", same))
        val result = AtomicReference<List<Pair<Request, Error>>>()

        h.fetch.enqueue(requests) { result.set(it) }

        h.awaitMain(message = "list enqueue callback") { result.get() != null }
        assertEquals(2, result.get().size)
        assertTrue(result.get().all { it.second == Error.ENQUEUED_REQUESTS_ARE_NOT_DISTINCT })
    }

    /** Regression: awaitFinishOrTimeout(0) never returned, even with nothing to download. */
    @Test
    fun awaitFinishReturnsWhenNothingIsPending() {
        val h = harness(configure = { enableAutoStart(false) })
        val returned = AtomicBoolean(false)
        val worker = Thread {
            h.fetch.awaitFinishOrTimeout(0)
            h.fetch.awaitFinish()
            returned.set(true)
        }
        worker.start()
        worker.join(5_000)
        assertTrue("awaitFinish did not return", returned.get())
    }

    /** Regression: an observer that removed itself while being notified crashed the main thread. */
    @Test
    fun groupObserverCanRemoveItselfWhileBeingNotified() {
        val group = FetchGroupInfo(1, "observer-test")
        val calls = AtomicReference(0)
        // Two observers: with only one, the old iterator never hit the concurrent modification.
        val observers = List(2) {
            object : FetchGroupObserver {
                override fun onChanged(data: List<Download>, reason: Reason) {
                    if (reason == Reason.OBSERVER_ATTACHED) return
                    calls.set(calls.get() + 1)
                    group.removeFetchGroupObservers(this)
                }

                override fun onChanged(data: List<Download>, triggerDownload: Download, reason: Reason) {}
            }
        }
        observers.forEach { group.addFetchGroupObservers(it) }
        shadowOf(Looper.getMainLooper()).idle()

        group.update(emptyList(), null, Reason.DOWNLOAD_COMPLETED)
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(2, calls.get())
    }

    /** Regression: DownloadInfo.request dropped the tag, so returned requests didn't equal the originals. */
    @Test
    fun downloadRequestKeepsItsTag() {
        val info = DownloadInfo().apply {
            url = "https://example.com/t"
            file = "/tmp/t"
            tag = "my-tag"
        }
        assertEquals("my-tag", info.request.tag)
        assertFalse(info.request.tag.isNullOrEmpty())
    }
}
