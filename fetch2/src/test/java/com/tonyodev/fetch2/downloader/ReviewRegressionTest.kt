package com.tonyodev.fetch2.downloader

import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.tonyodev.fetch2.AbstractFetchListener
import com.tonyodev.fetch2.ContentDispatcher
import com.tonyodev.fetch2.Download
import com.tonyodev.fetch2.Error
import com.tonyodev.fetch2.Fetch
import com.tonyodev.fetch2.FetchConfiguration
import com.tonyodev.fetch2.FetchTestHarness
import com.tonyodev.fetch2.HttpUrlConnectionDownloader
import com.tonyodev.fetch2.RecordingNotificationManager
import com.tonyodev.fetch2.Request
import com.tonyodev.fetch2.Status
import com.tonyodev.fetch2.md5Base64
import com.tonyodev.fetch2.newDatabaseManager
import com.tonyodev.fetch2.newDownloadInfo
import com.tonyodev.fetch2.onBackground
import com.tonyodev.fetch2.randomBytes
import com.tonyodev.fetch2core.Downloader
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import java.io.File
import java.time.Duration
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** Regression tests for problems found in the code review of the 3.5.0 changes. */
@RunWith(AndroidJUnit4::class)
class ReviewRegressionTest {

    private val server = MockWebServer()
    private var harness: FetchTestHarness? = null
    private val extraInstances = mutableListOf<Fetch>()

    @After
    fun tearDown() {
        extraInstances.forEach { if (!it.isClosed) it.close() }
        harness?.close()
        server.shutdown()
    }

    private fun start(
        dispatcher: Dispatcher,
        mode: Downloader.FileDownloaderType = Downloader.FileDownloaderType.SEQUENTIAL,
        configure: FetchConfiguration.Builder.() -> Unit = {}
    ): FetchTestHarness {
        server.dispatcher = dispatcher
        server.start()
        return FetchTestHarness(configure = {
            setHttpDownloader(HttpUrlConnectionDownloader(mode))
            configure()
        }).also { harness = it }
    }

    private fun FetchTestHarness.enqueue(request: Request, fetch: Fetch = this.fetch): Request {
        val ok = AtomicReference<Request>()
        val err = AtomicReference<Error>()
        fetch.enqueue(request, { ok.set(it) }, { err.set(it) })
        awaitMain(message = "enqueue") { ok.get() != null || err.get() != null }
        return ok.get() ?: throw AssertionError("enqueue failed: ${err.get()}")
    }

    private fun FetchTestHarness.status(id: Int): Download? {
        val result = AtomicReference<Download?>()
        val done = AtomicBoolean(false)
        fetch.getDownload(id) { result.set(it); done.set(true) }
        awaitMain(message = "getDownload") { done.get() }
        return result.get()
    }

    /** Runs the main looper (and Robolectric's clock) for a while, so queue ticks that shouldn't start anything get the chance to. */
    private fun pumpFor(millis: Long) {
        val deadline = System.currentTimeMillis() + millis
        while (System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(50))
            Thread.sleep(10)
        }
    }

    /**
     * Regression: a server that answers the parallel downloader's 1-byte opening request with an unknown total
     * ("Content-Range: bytes 0-0/ *") made Fetch take Content-Length (1) as the file size and "complete" 1 byte.
     */
    @Test
    fun parallelDownloadWithUnknownTotalInProbeDownloadsTheWholeFile() {
        val content = randomBytes(64_000, seed = 21)
        val inner = ContentDispatcher(content, supportsRanges = true)
        val dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                    if (request.getHeader("Range") == "bytes=0-0") {
                        MockResponse().setResponseCode(206)
                                .setHeader("Content-Range", "bytes 0-0/*")
                                .setBody(Buffer().write(content, 0, 1))
                    } else {
                        inner.dispatch(request)
                    }
        }
        val h = start(dispatcher, Downloader.FileDownloaderType.PARALLEL)
        val request = h.enqueue(Request(server.url("/unknown-total").toString(), h.file("unknown.bin")))

        h.awaitMain(timeoutMillis = 15_000, message = "download to finish") { h.status(request.id)?.status in listOf(Status.COMPLETED, Status.FAILED) }

        val download = h.status(request.id)!!
        assertEquals("error=${download.error}", Status.COMPLETED, download.status)
        assertArrayEquals(content, File(request.file).readBytes())
    }

    /**
     * Regression: with hash checking on, a download whose bytes were all written before the app died was re-queued,
     * got a 416 for "bytes=<total>-", and was failed with INVALID_CONTENT_HASH instead of completing.
     */
    @Test
    fun fullyWrittenDownloadWithHashCheckCompletesAfterRestart() {
        val content = randomBytes(3_000, seed = 22)
        val namespace = "hash-restart-${System.nanoTime()}"
        val context = ApplicationProvider.getApplicationContext<Context>()
        val target = File(File(context.filesDir, namespace).apply { mkdirs() }, "almost.bin").apply { writeBytes(content) }
        server.dispatcher = ContentDispatcher(content, supportsRanges = true, contentMd5 = md5Base64(content))
        server.start()
        val seeded = newDownloadInfo(server.url("/almost").toString(), target.absolutePath, namespace).apply {
            status = Status.DOWNLOADING
            downloaded = content.size.toLong()
            total = content.size.toLong()
        }
        val db = newDatabaseManager(context, namespace)
        onBackground { db.insert(seeded); db.close() }

        val completed = AtomicInteger(0)
        val h = FetchTestHarness(namespace = namespace, configure = {
            setHttpDownloader(HttpUrlConnectionDownloader(Downloader.FileDownloaderType.SEQUENTIAL))
            enableHashCheck(true)
        }).also { harness = it }
        h.fetch.addListener(object : AbstractFetchListener() {
            override fun onCompleted(download: Download) {
                if (download.id == seeded.id) completed.incrementAndGet()
            }
        })

        h.awaitMain(message = "download to finish") { h.status(seeded.id)?.status in listOf(Status.COMPLETED, Status.FAILED) }
        val download = h.status(seeded.id)!!
        assertEquals("error=${download.error}", Status.COMPLETED, download.status)
        h.awaitMain(message = "onCompleted") { completed.get() == 1 }
        assertArrayEquals(content, target.readBytes())
    }

    /**
     * Regression: onQueued reached the notification manager for every enqueued download, so queueing many
     * downloads posted one notification each and Android dropped notifications past its per-app limit.
     */
    @Test
    fun downloadsThatHaveNotStartedGetNoNotification() {
        val manager = RecordingNotificationManager(ApplicationProvider.getApplicationContext())
        val h = start(ContentDispatcher(randomBytes(150_000, seed = 23), supportsRanges = true, throttleBytesPerSecond = 100_000)) {
            setDownloadConcurrentLimit(1)
            setNotificationManager(manager)
        }
        manager.fetch = h.fetch
        val requests = (1..3).map { h.enqueue(Request(server.url("/q$it").toString(), h.file("q$it.bin"))) }
        val first = requests.first()
        h.awaitMain(message = "first download running") { manager.lastStatus(first.id) == Status.DOWNLOADING }
        pumpFor(300)

        val waiting = requests.drop(1).filter { h.status(it.id)?.status == Status.QUEUED }
        assertTrue("expected downloads still waiting", waiting.isNotEmpty())
        waiting.forEach { assertEquals("posts for waiting download: ${manager.posts}", 0, manager.postCount(it.id)) }
    }

    /** Regression: with the queue shared per namespace, creating another instance un-froze a frozen queue. */
    @Test
    fun newInstanceDoesNotUnfreezeTheSharedQueue() {
        val content = randomBytes(150_000, seed = 24)
        val h = start(ContentDispatcher(content, supportsRanges = true, throttleBytesPerSecond = 100_000))
        val request = h.enqueue(Request(server.url("/frozen").toString(), h.file("frozen.bin")))
        h.awaitMain(message = "download running") { h.status(request.id)?.status == Status.DOWNLOADING }
        val frozen = AtomicBoolean(false)
        h.fetch.freeze({ frozen.set(true) }, null)
        h.awaitMain(message = "frozen") { frozen.get() && h.status(request.id)?.status == Status.QUEUED }

        extraInstances.add(Fetch.getInstance(h.fetch.fetchConfiguration))
        pumpFor(1_500)
        assertEquals(Status.QUEUED, h.status(request.id)?.status)

        h.fetch.unfreeze()
        h.awaitMain(timeoutMillis = 20_000, message = "download after unfreeze") { h.status(request.id)?.status == Status.COMPLETED }
        assertArrayEquals(content, File(request.file).readBytes())
    }

    /**
     * Regression: dropping the VALIDATED requirement let downloads start on captive-portal Wi-Fi before sign-in,
     * where the portal's login page could be saved as the "completed" file.
     */
    @Test
    fun downloadsWaitWhileTheNetworkIsACaptivePortal() {
        val h = start(ContentDispatcher(randomBytes(4_000, seed = 25), supportsRanges = true))
        FetchTestHarness.setActiveWifiNetwork(h.context, validated = false, captivePortal = true)
        val request = h.enqueue(Request(server.url("/portal").toString(), h.file("portal.bin")))

        pumpFor(1_500)

        assertEquals(Status.QUEUED, h.status(request.id)?.status)
        assertEquals("no request may reach the server", 0, server.requestCount)
    }
}
