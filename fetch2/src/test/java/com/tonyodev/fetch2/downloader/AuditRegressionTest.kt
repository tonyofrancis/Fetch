package com.tonyodev.fetch2.downloader

import android.os.Looper
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.tonyodev.fetch2.ContentDispatcher
import com.tonyodev.fetch2.Download
import com.tonyodev.fetch2.EnqueueAction
import com.tonyodev.fetch2.Error
import com.tonyodev.fetch2.Fetch
import com.tonyodev.fetch2.FetchConfiguration
import com.tonyodev.fetch2.FetchTestHarness
import com.tonyodev.fetch2.HttpUrlConnectionDownloader
import com.tonyodev.fetch2.PrioritySort
import com.tonyodev.fetch2.Request
import com.tonyodev.fetch2.Status
import com.tonyodev.fetch2.database.DownloadInfo
import com.tonyodev.fetch2.newDownloadInfo
import com.tonyodev.fetch2.randomBytes
import com.tonyodev.fetch2core.Downloader
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import java.io.File
import java.time.Duration
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Regression tests for bugs found in the full-library audit that followed the 3.5.0 reviews. */
@RunWith(AndroidJUnit4::class)
class AuditRegressionTest {

    private val server = MockWebServer()
    private var harness: FetchTestHarness? = null

    @After
    fun tearDown() {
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

    private fun FetchTestHarness.enqueue(request: Request): Request {
        val ok = AtomicReference<Request>()
        val err = AtomicReference<Error>()
        fetch.enqueue(request, { ok.set(it) }, { err.set(it) })
        awaitMain(message = "enqueue") { ok.get() != null || err.get() != null }
        return ok.get() ?: throw AssertionError("enqueue failed: ${err.get()}")
    }

    private fun FetchTestHarness.get(id: Int): Download? {
        val result = AtomicReference<Download?>()
        val done = AtomicBoolean(false)
        fetch.getDownload(id) { result.set(it); done.set(true) }
        awaitMain(message = "getDownload") { done.get() }
        return result.get()
    }

    private fun FetchTestHarness.awaitStatus(id: Int, vararg statuses: Status, timeoutMillis: Long = 15_000): Download {
        val seen = mutableListOf<String>()
        try {
            awaitMain(timeoutMillis, "download $id to reach ${statuses.toList()}") {
                val d = get(id)
                val tag = "${d?.status}/${d?.error}/${d?.downloaded}/${d?.total}"
                if (seen.lastOrNull() != tag) seen.add(tag)
                d?.status in statuses
            }
        } catch (e: AssertionError) {
            throw AssertionError("${e.message}; status history: $seen")
        }
        return get(id)!!
    }

    private fun pumpFor(millis: Long) {
        val deadline = System.currentTimeMillis() + millis
        while (System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(50))
            Thread.sleep(10)
        }
    }

    /**
     * Regression: with PrioritySort.DESC an enqueue interrupts the running download so the newest goes first.
     * The interrupted download stayed DOWNLOADING with no worker and was never picked up again.
     */
    @Test
    fun descendingSortEnqueueDoesNotStrandTheRunningDownload() {
        val content = randomBytes(300_000, seed = 31)
        val h = start(ContentDispatcher(content, supportsRanges = true, throttleBytesPerSecond = 150_000)) {
            setPrioritySort(PrioritySort.DESC)
            setProgressReportingInterval(100)
        }
        val first = h.enqueue(Request(server.url("/first").toString(), h.file("first.bin")))
        h.awaitMain(message = "first to make progress") { (h.get(first.id)?.downloaded ?: 0) > 10_000 }

        val second = h.enqueue(Request(server.url("/second").toString(), h.file("second.bin")))

        assertEquals(Status.COMPLETED, h.awaitStatus(second.id, Status.COMPLETED, Status.FAILED, timeoutMillis = 25_000).status)
        assertEquals(Status.COMPLETED, h.awaitStatus(first.id, Status.COMPLETED, Status.FAILED, timeoutMillis = 25_000).status)
        assertArrayEquals(content, File(first.file).readBytes())
    }

    /** Regression: enqueue, resume and retry restarted a frozen queue, so freeze() did not hold until unfreeze(). */
    @Test
    fun enqueueDoesNotUnfreezeTheQueue() {
        val content = randomBytes(40_000, seed = 32)
        val h = start(ContentDispatcher(content, supportsRanges = true))
        h.fetch.freeze()

        val request = h.enqueue(Request(server.url("/frozen").toString(), h.file("frozen.bin")))
        pumpFor(1_500)

        assertEquals(Status.QUEUED, h.get(request.id)?.status)
        assertEquals(0, server.requestCount)

        h.fetch.unfreeze()
        assertEquals(Status.COMPLETED, h.awaitStatus(request.id, Status.COMPLETED, Status.FAILED).status)
    }

    /**
     * Regression: the freeze is shared by the namespace, so an instance that froze the queue and closed
     * without unfreezing left the other instances with a queue that nothing they did could start.
     */
    @Test
    fun closingTheInstanceThatFrozeTheQueueReleasesTheFreeze() {
        val content = randomBytes(40_000, seed = 44)
        val h = start(ContentDispatcher(content, supportsRanges = true))
        val freezer = Fetch.getInstance(FetchConfiguration.Builder(h.context).setNamespace(h.namespace).build())
        freezer.freeze()
        pumpFor(300)
        freezer.close()

        val request = h.enqueue(Request(server.url("/released").toString(), h.file("released.bin")))

        assertEquals(Status.COMPLETED, h.awaitStatus(request.id, Status.COMPLETED, Status.FAILED).status)
    }

    /** Regression: a redirect to another port of the same host still carried the Authorization header. */
    @Test
    fun authorizationIsNotSentToAnotherPortOnRedirect() {
        val content = randomBytes(5_000, seed = 45)
        val other = MockWebServer()
        other.dispatcher = ContentDispatcher(content, supportsRanges = true)
        other.start()
        try {
            val target = "http://127.0.0.1:${other.port}/file"
            val h = start(object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    MockResponse().setResponseCode(302).setHeader("Location", target)
            })
            val url = "http://127.0.0.1:${server.port}/start"

            val request = h.enqueue(Request(url, h.file("cross-port.bin")).apply { addHeader("Authorization", "Bearer secret") })

            assertEquals(Status.COMPLETED, h.awaitStatus(request.id, Status.COMPLETED, Status.FAILED).status)
            assertEquals("Bearer secret", server.takeRequest().getHeader("Authorization"))
            assertEquals(null, other.takeRequest().getHeader("Authorization"))
        } finally {
            other.shutdown()
        }
    }

    /**
     * Regression: enqueueBatch applied each request's side effects as it went. A REPLACE_EXISTING request ahead
     * of one that was rejected had already deleted the existing download and its file when the batch failed.
     */
    @Test
    fun failedBatchLeavesExistingDownloadsAlone() {
        val content = randomBytes(20_000, seed = 33)
        val h = start(ContentDispatcher(content, supportsRanges = true))
        val a = h.enqueue(Request(server.url("/a").toString(), h.file("a.bin")))
        val b = h.enqueue(Request(server.url("/b").toString(), h.file("b.bin")))
        h.awaitStatus(a.id, Status.COMPLETED)
        h.awaitStatus(b.id, Status.COMPLETED)

        val error = AtomicReference<Error>()
        val done = AtomicBoolean(false)
        h.fetch.enqueueBatch(listOf(
            Request(server.url("/a2").toString(), a.file).apply { enqueueAction = EnqueueAction.REPLACE_EXISTING },
            Request(server.url("/b2").toString(), b.file).apply { enqueueAction = EnqueueAction.DO_NOT_ENQUEUE_IF_EXISTING }
        ), { done.set(true) }, { error.set(it); done.set(true) })
        h.awaitMain(message = "batch result") { done.get() }

        assertNotNull("the batch must fail", error.get())
        assertEquals(Status.COMPLETED, h.get(a.id)?.status)
        assertArrayEquals(content, File(a.file).readBytes())
    }

    /**
     * Regression: when the remote file was replaced by one shorter than the bytes already saved, every resume
     * asked for a range past its end, got a 416 and failed, until the download was deleted.
     */
    @Test
    fun resumeRestartsWhenTheSavedOffsetIsPastTheEndOfTheRemoteFile() {
        val original = randomBytes(1_000_000, seed = 34)
        val replacement = randomBytes(8_000, seed = 35)
        val dispatcher = ContentDispatcher(original, supportsRanges = true, throttleBytesPerSecond = 100_000)
        val h = start(dispatcher) { setProgressReportingInterval(100) }
        val request = h.enqueue(Request(server.url("/shrunk").toString(), h.file("shrunk.bin")))
        h.awaitMain(message = "some progress") { (h.get(request.id)?.downloaded ?: 0) > 20_000 }
        h.fetch.pause(request.id)
        h.awaitStatus(request.id, Status.PAUSED)

        dispatcher.content = replacement
        h.fetch.resume(request.id)

        val download = h.awaitStatus(request.id, Status.COMPLETED, Status.FAILED, timeoutMillis = 25_000)
        assertEquals("error=${download.error}", Status.COMPLETED, download.status)
        assertArrayEquals(replacement, File(request.file).readBytes())
    }

    /**
     * Regression: a 206 whose Content-Range has no total ("bytes 5-9/ *") reports only the bytes still to come.
     * That was compared to the saved total, looked like a changed file, and restarted every resume from zero.
     */
    @Test
    fun resumeContinuesWhenContentRangeHasNoTotal() {
        val content = randomBytes(600_000, seed = 36)
        val inner = ContentDispatcher(content, supportsRanges = true, throttleBytesPerSecond = 100_000)
        val ranges = Collections.synchronizedList(mutableListOf<String?>())
        val dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val range = request.getHeader("Range")
                ranges.add(range)
                val response = inner.dispatch(request)
                val start = range?.removePrefix("bytes=")?.substringBefore("-")?.toLongOrNull() ?: 0L
                return response.setHeader("Content-Range", "bytes $start-${content.size - 1}/*")
            }
        }
        val h = start(dispatcher) { setProgressReportingInterval(100) }
        val request = h.enqueue(Request(server.url("/no-total").toString(), h.file("no-total.bin")))
        h.awaitMain(message = "some progress") { (h.get(request.id)?.downloaded ?: 0) > 20_000 }
        h.fetch.pause(request.id)
        h.awaitStatus(request.id, Status.PAUSED)

        h.fetch.resume(request.id)

        val download = h.awaitStatus(request.id, Status.COMPLETED, Status.FAILED, timeoutMillis = 25_000)
        assertEquals("error=${download.error}", Status.COMPLETED, download.status)
        assertArrayEquals(content, File(request.file).readBytes())
        assertEquals("ranges requested: $ranges", 1, ranges.count { it == "bytes=0-" })
    }

    /** Regression: followsRedirect = false was ignored, the downloader followed redirects itself. */
    @Test
    fun redirectsAreNotFollowedWhenTheAppDisablesThem() {
        val dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/a" -> MockResponse().setResponseCode(302).setHeader("Location", "/b")
                else -> MockResponse().setResponseCode(200).setBody("moved")
            }
        }
        val prefs = HttpUrlConnectionDownloader.HttpUrlConnectionPreferences().apply { followsRedirect = false }
        server.dispatcher = dispatcher
        server.start()
        val h = FetchTestHarness(configure = { setHttpDownloader(HttpUrlConnectionDownloader(prefs, Downloader.FileDownloaderType.SEQUENTIAL)) })
            .also { harness = it }

        val request = h.enqueue(Request(server.url("/a").toString(), h.file("not-followed.bin")))

        assertEquals(Status.FAILED, h.awaitStatus(request.id, Status.COMPLETED, Status.FAILED).status)
        assertEquals(1, server.requestCount)
    }

    /**
     * Regression: a redirect to another host was sent the Authorization header meant for the first host.
     * Also checks the request asks for uncompressed bytes, which ranges and sizes are counted in.
     */
    @Test
    fun authorizationIsNotSentToAnotherHostOnRedirect() {
        val content = randomBytes(5_000, seed = 37)
        val other = MockWebServer()
        other.dispatcher = ContentDispatcher(content, supportsRanges = true)
        other.start()
        try {
            // "localhost" and "127.0.0.1" reach the same machine but are different hosts to a client.
            val target = "http://localhost:${other.port}/file"
            val dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    MockResponse().setResponseCode(302).setHeader("Location", target)
            }
            val h = start(dispatcher)
            val url = "http://127.0.0.1:${server.port}/start"

            val request = h.enqueue(Request(url, h.file("cross-host.bin")).apply { addHeader("Authorization", "Bearer secret") })

            assertEquals(Status.COMPLETED, h.awaitStatus(request.id, Status.COMPLETED, Status.FAILED).status)
            assertArrayEquals(content, File(request.file).readBytes())
            assertEquals("Bearer secret", server.takeRequest().getHeader("Authorization"))
            val redirected = other.takeRequest()
            assertEquals(null, redirected.getHeader("Authorization"))
            assertEquals("identity", redirected.getHeader("Accept-Encoding"))
        } finally {
            other.shutdown()
        }
    }

    /**
     * Regression: INCREMENT_FILE_NAME was handed a name another download owns when that download's file was
     * not on disk, and the enqueue failed on the unique file column instead of taking the next free name.
     */
    @Test
    fun incrementFileNameSkipsNamesOwnedByDownloadsWithoutAFile() {
        val content = randomBytes(5_000, seed = 38)
        val h = start(ContentDispatcher(content, supportsRanges = true)) { createDownloadFileOnEnqueue(false) }
        h.fetch.freeze()
        val path = h.file("taken.bin")
        val first = h.enqueue(Request(server.url("/one").toString(), path))

        val second = h.enqueue(Request(server.url("/two").toString(), path).apply { enqueueAction = EnqueueAction.INCREMENT_FILE_NAME })

        assertTrue("second=${second.file}", second.file != first.file)
        // The queued owner keeps the empty placeholder: it may already have opened it, and deleting it
        // would leave that download writing to a file that is no longer on disk.
        assertEquals(0L, File(path).length())
        h.fetch.unfreeze()
        assertEquals(Status.COMPLETED, h.awaitStatus(first.id, Status.COMPLETED, Status.FAILED).status)
        assertEquals(Status.COMPLETED, h.awaitStatus(second.id, Status.COMPLETED, Status.FAILED).status)
    }

    /** Regression: a download replaced by an enqueue with another url vanished without any listener event. */
    @Test
    fun replacingADownloadReportsTheOldOneAsDeleted() {
        val content = randomBytes(5_000, seed = 39)
        val h = start(ContentDispatcher(content, supportsRanges = true))
        val path = h.file("replaced.bin")
        val old = h.enqueue(Request(server.url("/old").toString(), path))
        h.awaitStatus(old.id, Status.COMPLETED)
        val deleted = Collections.synchronizedList(mutableListOf<Int>())
        h.fetch.addListener(object : com.tonyodev.fetch2.AbstractFetchListener() {
            override fun onDeleted(download: Download) {
                deleted.add(download.id)
            }
        })

        val replacement = h.enqueue(Request(server.url("/new").toString(), path).apply { enqueueAction = EnqueueAction.REPLACE_EXISTING })

        h.awaitStatus(replacement.id, Status.COMPLETED)
        h.awaitMain(message = "onDeleted for the replaced download") { deleted.contains(old.id) }
    }

    /**
     * Regression: a download begun by the parallel downloader and continued by the sequential one resumed
     * at the sum of the slices, over a file whose bytes are not one run from the start, and was corrupt.
     */
    @Test
    fun sequentialDownloaderRestartsADownloadBegunInParallel() {
        val content = randomBytes(900_000, seed = 40)
        val dispatcher = ContentDispatcher(content, supportsRanges = true, throttleBytesPerSecond = 150_000)
        val namespace = "switch-${System.nanoTime()}"
        server.dispatcher = dispatcher
        server.start()
        val parallel = FetchTestHarness(namespace = namespace, configure = {
            setHttpDownloader(HttpUrlConnectionDownloader(Downloader.FileDownloaderType.PARALLEL))
            setProgressReportingInterval(100)
        })
        val request = parallel.enqueue(Request(server.url("/switch").toString(), parallel.file("switch.bin")))
        parallel.awaitMain(message = "some progress") { (parallel.get(request.id)?.downloaded ?: 0) > 50_000 }
        parallel.fetch.pause(request.id)
        parallel.awaitStatus(request.id, Status.PAUSED)
        val saved = File(request.file).readBytes()
        parallel.fetch.close()
        shadowOf(Looper.getMainLooper()).idle()
        File(request.file).apply { parentFile?.mkdirs() }.writeBytes(saved)

        val h = FetchTestHarness(namespace = namespace, configure = {
            setHttpDownloader(HttpUrlConnectionDownloader(Downloader.FileDownloaderType.SEQUENTIAL))
        }).also { harness = it }
        h.fetch.resume(request.id)

        val download = h.awaitStatus(request.id, Status.COMPLETED, Status.FAILED, timeoutMillis = 30_000)
        assertEquals("error=${download.error}", Status.COMPLETED, download.status)
        assertArrayEquals(content, File(request.file).readBytes())
    }

    /**
     * Regression: closing the last instance closed a database manager the app supplied, so the next instance
     * built from the same configuration got a closed database and every call failed.
     */
    @Test
    fun suppliedDatabaseManagerSurvivesClosingTheLastInstance() {
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        FetchTestHarness.setActiveWifiNetwork(context, validated = true)
        val namespace = "custom-db-${System.nanoTime()}"
        val manager = com.tonyodev.fetch2.newDatabaseManager(context, namespace)
        val configuration = FetchConfiguration.Builder(context)
            .setNamespace(namespace)
            .setDatabaseManager(manager)
            .enableAutoStart(false)
            .build()
        try {
            com.tonyodev.fetch2.Fetch.getInstance(configuration).close()
            pumpFor(500)
            assertEquals(false, manager.isClosed)

            val second = com.tonyodev.fetch2.Fetch.getInstance(configuration)
            val downloads = AtomicReference<List<Download>>()
            second.getDownloads { downloads.set(it) }
            val deadline = System.currentTimeMillis() + 5_000
            while (downloads.get() == null && System.currentTimeMillis() < deadline) {
                pumpFor(50)
            }
            assertNotNull("getDownloads must answer on the reused manager", downloads.get())
            second.close()
            pumpFor(300)
        } finally {
            com.tonyodev.fetch2.onBackground { if (!manager.isClosed) manager.close() }
        }
    }

    /** Regression: copy() dropped the eta and speed, so a copy made mid-download was not equal to its source. */
    @Test
    fun copyKeepsEtaAndSpeed() {
        val info: DownloadInfo = newDownloadInfo().apply {
            etaInMilliSeconds = 4_000
            downloadedBytesPerSecond = 2_048
        }

        val copy = info.copy()

        assertEquals(4_000L, copy.etaInMilliSeconds)
        assertEquals(2_048L, copy.downloadedBytesPerSecond)
        assertTrue(copy == info)
    }

    /**
     * Regression: when the downloader for a queued download could not be created, the failure was only logged.
     * The download stayed QUEUED and was tried again forever, and the app never got an error.
     */
    @Test
    fun downloadThatCannotStartFailsInsteadOfStayingQueued() {
        val h = start(ContentDispatcher(randomBytes(10_000, seed = 31), supportsRanges = true)) {
            setHttpDownloader(object : HttpUrlConnectionDownloader(Downloader.FileDownloaderType.SEQUENTIAL) {
                override fun getRequestFileDownloaderType(
                    request: Downloader.ServerRequest,
                    supportedFileDownloaderTypes: Set<Downloader.FileDownloaderType>
                ): Downloader.FileDownloaderType {
                    throw IllegalStateException("cannot pick a downloader")
                }
            })
        }
        val request = h.enqueue(Request(server.url("/s").toString(), h.file("s.bin")))

        val download = h.awaitStatus(request.id, Status.FAILED, Status.COMPLETED, timeoutMillis = 8_000)

        assertEquals(Status.FAILED, download.status)
    }

    /**
     * Regression (#652): a database error in the startup clean-up was thrown on Fetch's background thread.
     * That crashed the app, and nothing called on the instance afterwards was answered.
     */
    @Test
    fun databaseErrorDuringStartupDoesNotKillTheInstance() {
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        FetchTestHarness.setActiveWifiNetwork(context, validated = true)
        val namespace = "startup-db-error-${System.nanoTime()}"
        val real = com.tonyodev.fetch2.newDatabaseManager(context, namespace)
        val failing = object : com.tonyodev.fetch2.database.FetchDatabaseManager<DownloadInfo> by real {
            override fun sanitizeOnFirstEntry() {
                throw android.database.sqlite.SQLiteException("no such table: requests")
            }
        }
        val configuration = FetchConfiguration.Builder(context)
            .setNamespace(namespace)
            .setDatabaseManager(failing)
            .enableAutoStart(false)
            .build()
        try {
            val fetch = com.tonyodev.fetch2.Fetch.getInstance(configuration)
            val downloads = AtomicReference<List<Download>>()
            fetch.getDownloads { downloads.set(it) }
            val deadline = System.currentTimeMillis() + 5_000
            while (downloads.get() == null && System.currentTimeMillis() < deadline) {
                pumpFor(50)
            }
            assertNotNull("the instance must still answer after a failed startup clean-up", downloads.get())
            fetch.close()
            pumpFor(300)
        } finally {
            com.tonyodev.fetch2.onBackground { if (!real.isClosed) real.close() }
        }
    }

    /**
     * Regression (#553): enqueueing a completed download again over a new, empty file reported it complete
     * and left the file at 0 bytes. Apps writing to a document must create it before they enqueue, so the
     * empty file is always there.
     */
    @Test
    fun completedDownloadEnqueuedAgainOverAnEmptyFileIsDownloadedAgain() {
        val content = randomBytes(60_000, seed = 41)
        val h = start(ContentDispatcher(content, supportsRanges = true), Downloader.FileDownloaderType.PARALLEL)
        val target = File(h.file("again.mp3"))
        val url = server.url("/again").toString()
        val first = h.enqueue(Request(url, target.absolutePath))
        assertEquals(Status.COMPLETED, h.awaitStatus(first.id, Status.COMPLETED, Status.FAILED).status)

        assertTrue(target.delete())
        assertTrue(target.createNewFile())
        val second = h.enqueue(Request(url, target.absolutePath))

        h.awaitMain(8_000, "the empty file to be downloaded again") { target.length() == content.size.toLong() }
        assertEquals(Status.COMPLETED, h.awaitStatus(second.id, Status.COMPLETED, Status.FAILED).status)
        assertArrayEquals(content, target.readBytes())
    }

    /** A completed download whose file still holds its bytes is not fetched again when it is enqueued again. */
    @Test
    fun completedDownloadEnqueuedAgainOverItsFileIsNotDownloadedAgain() {
        val content = randomBytes(20_000, seed = 42)
        val h = start(ContentDispatcher(content, supportsRanges = true))
        val target = File(h.file("kept.bin"))
        val url = server.url("/kept").toString()
        val first = h.enqueue(Request(url, target.absolutePath))
        assertEquals(Status.COMPLETED, h.awaitStatus(first.id, Status.COMPLETED, Status.FAILED).status)
        val requestsBefore = server.requestCount

        val second = h.enqueue(Request(url, target.absolutePath))
        pumpFor(1_500)

        assertEquals(Status.COMPLETED, h.get(second.id)?.status)
        assertEquals(requestsBefore, server.requestCount)
        assertArrayEquals(content, target.readBytes())
    }
}
