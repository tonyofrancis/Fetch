package com.tonyodev.fetch2.fetch

import android.app.Application
import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.tonyodev.fetch2.AbstractFetchListener
import com.tonyodev.fetch2.CompletedDownload
import com.tonyodev.fetch2.FetchListener
import com.tonyodev.fetch2.ContentDispatcher
import com.tonyodev.fetch2.DefaultFetchNotificationManager
import com.tonyodev.fetch2.Download
import com.tonyodev.fetch2.Fetch
import com.tonyodev.fetch2.FetchTestHarness
import com.tonyodev.fetch2.Request
import com.tonyodev.fetch2.Status
import com.tonyodev.fetch2.randomBytes
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** Behaviour that depends on several Fetch instances sharing one namespace, and on listener registration. */
@RunWith(AndroidJUnit4::class)
class NamespaceSharingTest {

    private val server = MockWebServer()
    private var harness: FetchTestHarness? = null
    private val extraInstances = mutableListOf<Fetch>()

    @After
    fun tearDown() {
        extraInstances.forEach { if (!it.isClosed) it.close() }
        harness?.close()
        server.shutdown()
    }

    private fun start(content: ByteArray, throttle: Long, configure: com.tonyodev.fetch2.FetchConfiguration.Builder.() -> Unit = {}): FetchTestHarness {
        server.dispatcher = ContentDispatcher(content, supportsRanges = true, throttleBytesPerSecond = throttle)
        server.start()
        return FetchTestHarness(configure = configure).also { harness = it }
    }

    private fun FetchTestHarness.enqueue(fetch: Fetch, name: String): Request {
        val ok = AtomicReference<Request>()
        fetch.enqueue(Request(server.url("/$name").toString(), file(name)), { ok.set(it) }, { throw AssertionError("enqueue: $it") })
        awaitMain(message = "enqueue $name") { ok.get() != null }
        return ok.get()
    }

    private fun FetchTestHarness.statuses(fetch: Fetch = this.fetch): List<Status> {
        val result = AtomicReference<List<Download>>()
        fetch.getDownloads { result.set(it) }
        awaitMain(message = "getDownloads") { result.get() != null }
        return result.get().map { it.status }
    }

    /** Regression (#672, #560): every instance had its own queue, so N instances ran N x the concurrent limit. */
    @Test
    fun concurrentLimitAppliesAcrossInstancesOnTheSameNamespace() {
        val h = start(randomBytes(60_000), throttle = 60_000) { setDownloadConcurrentLimit(1) }
        val second = Fetch.getInstance(h.fetch.fetchConfiguration).also { extraInstances.add(it) }
        h.enqueue(h.fetch, "one.bin")
        h.enqueue(second, "two.bin")
        h.enqueue(second, "three.bin")

        var maxConcurrent = 0
        h.awaitMain(timeoutMillis = 30_000, message = "all downloads to finish") {
            val s = h.statuses()
            maxConcurrent = maxOf(maxConcurrent, s.count { it == Status.DOWNLOADING })
            s.all { it == Status.COMPLETED }
        }
        assertEquals("downloads running at once", 1, maxConcurrent)
    }

    /** Regression: closing one of two instances interrupted the download and left it DOWNLOADING forever. */
    @Test
    fun closingOneInstanceDoesNotStrandDownloadsOfTheOther() {
        val content = randomBytes(150_000, seed = 5)
        val h = start(content, throttle = 100_000)
        val second = Fetch.getInstance(h.fetch.fetchConfiguration).also { extraInstances.add(it) }
        val request = h.enqueue(second, "shared.bin")
        h.awaitMain(message = "download to start") { h.statuses(second).firstOrNull() == Status.DOWNLOADING }

        h.fetch.close()

        h.awaitMain(timeoutMillis = 20_000, message = "download to complete") { h.statuses(second).firstOrNull() == Status.COMPLETED }
        assertArrayEquals(content, File(request.file).readBytes())
    }

    /** Regression (#661): adding the same listener twice delivered every callback twice. */
    @Test
    fun addingTheSameListenerTwiceDeliversCallbacksOnce() {
        val h = start(randomBytes(4096), throttle = 0)
        val completed = AtomicInteger(0)
        val listener = object : AbstractFetchListener() {
            override fun onCompleted(download: Download) {
                completed.incrementAndGet()
            }
        }
        h.fetch.addListener(listener)
        h.fetch.addListener(listener)

        h.enqueue(h.fetch, "once.bin")
        h.awaitMain(message = "completion") { completed.get() > 0 }
        h.awaitMain(timeoutMillis = 500, message = "settle") { false.also { } || true }
        Thread.sleep(300)
        shadowOf(android.os.Looper.getMainLooper()).idle()

        assertEquals(1, completed.get())
    }

    /** Regression (#653): callbacks already queued kept arriving after removeListener returned. */
    @Test
    fun noCallbacksAfterRemoveListenerReturns() {
        val h = start(randomBytes(200_000, seed = 8), throttle = 80_000) { setProgressReportingInterval(10) }
        val removed = AtomicBoolean(false)
        val callsAfterRemoval = AtomicInteger(0)
        val listener = object : AbstractFetchListener() {
            override fun onProgress(download: Download, etaInMilliSeconds: Long, downloadedBytesPerSecond: Long) {
                if (removed.get()) callsAfterRemoval.incrementAndGet()
                else {
                    h.fetch.removeListener(this)
                    removed.set(true)
                }
            }

            override fun onCompleted(download: Download) {
                if (removed.get()) callsAfterRemoval.incrementAndGet()
            }
        }
        h.fetch.addListener(listener)
        h.enqueue(h.fetch, "progress.bin")

        h.awaitMain(timeoutMillis = 20_000, message = "download to complete") { h.statuses().firstOrNull() == Status.COMPLETED }
        assertTrue(removed.get())
        assertEquals(0, callsAfterRemoval.get())
    }

    private fun FetchTestHarness.addCompleted(name: String) {
        val file = File(dir, name).apply { writeBytes(ByteArray(16)) }
        val added = AtomicBoolean(false)
        fetch.addCompletedDownload(CompletedDownload().apply {
            url = "https://example.com/$name"
            this.file = file.absolutePath
            fileByteSize = 16
        }, false, { added.set(true) }, { throw AssertionError("add: $it") })
        awaitMain(message = "completed download added") { added.get() }
    }

    private fun pumpMain(millis: Long) {
        val deadline = System.currentTimeMillis() + millis
        while (System.currentTimeMillis() < deadline) {
            shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(50))
            Thread.sleep(10)
        }
    }

    /**
     * Regression: addListener(listener, notify = true) replays existing downloads through callbacks posted to the
     * main thread. Those replays skipped the registration check, so they still arrived after removeListener returned.
     */
    @Test
    fun notifyReplayStopsOnceTheListenerIsRemoved() {
        val h = start(ByteArray(1), throttle = 0)
        h.addCompleted("done.bin")
        val calls = AtomicInteger(0)
        val listener = object : AbstractFetchListener() {
            override fun onCompleted(download: Download) {
                calls.incrementAndGet()
            }
        }
        h.fetch.addListener(listener, true)
        // Let the namespace thread register the listener and post the replay, without running the main looper.
        Thread.sleep(500)

        h.fetch.removeListener(listener)
        pumpMain(500)

        assertEquals(0, calls.get())
    }

    /** Regression: a removeListener that arrived before the queued addListener ran was undone by that add. */
    @Test
    fun removeBeforeTheQueuedAddRunsKeepsTheListenerRemoved() {
        val h = start(randomBytes(4096), throttle = 0)
        val calls = AtomicInteger(0)
        val listener = object : AbstractFetchListener() {
            override fun onCompleted(download: Download) {
                calls.incrementAndGet()
            }
        }
        val observer = object : AbstractFetchListener() {}
        h.fetch.addListener(observer)
        h.fetch.addListener(listener)
        h.fetch.removeListener(listener)

        h.enqueue(h.fetch, "after-remove.bin")
        h.awaitMain(message = "download to complete") { h.statuses().firstOrNull() == Status.COMPLETED }
        pumpMain(300)

        assertEquals(0, calls.get())
        val registered = AtomicReference<Set<FetchListener>>()
        h.awaitMain(message = "listener set") {
            registered.set(h.fetch.getListenerSet())
            true
        }
        assertTrue("removed listener must not be registered", registered.get().none { it === listener })
    }

    /** Regression: closing one instance removed the notification manager every instance shared. */
    @Test
    fun notificationReceiverStaysRegisteredUntilTheLastInstanceCloses() {
        val context: Context = org.robolectric.RuntimeEnvironment.getApplication()
        val manager = object : DefaultFetchNotificationManager(context) {
            override fun getFetchInstanceForNamespace(namespace: String): Fetch = harness!!.fetch
        }
        fun registered() = shadowOf(context as Application).registeredReceivers.count { it.broadcastReceiver === manager.broadcastReceiver }
        val h = start(ByteArray(1), throttle = 0) { setNotificationManager(manager) }
        val second = Fetch.getInstance(h.fetch.fetchConfiguration).also { extraInstances.add(it) }
        h.awaitMain(message = "instances ready") { true }

        second.close()
        h.awaitMain(message = "second closed") { second.isClosed }
        Thread.sleep(200)
        assertEquals("receiver must stay while an instance uses it", 1, registered())

        h.fetch.close()
        h.awaitMain(message = "receiver released") { registered() == 0 }
    }
}
