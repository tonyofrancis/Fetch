package com.tonyodev.fetch2.downloader

import android.os.ParcelFileDescriptor
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.tonyodev.fetch2.AbstractFetchListener
import com.tonyodev.fetch2.ContentDispatcher
import com.tonyodev.fetch2.Download
import com.tonyodev.fetch2.EnqueueAction
import com.tonyodev.fetch2.Error
import com.tonyodev.fetch2.FetchConfiguration
import com.tonyodev.fetch2.FetchTestHarness
import com.tonyodev.fetch2.HttpUrlConnectionDownloader
import com.tonyodev.fetch2.Request
import com.tonyodev.fetch2.Status
import com.tonyodev.fetch2.md5Base64
import com.tonyodev.fetch2.newDatabaseManager
import com.tonyodev.fetch2.newDownloadInfo
import com.tonyodev.fetch2.onBackground
import com.tonyodev.fetch2.randomBytes
import com.tonyodev.fetch2core.Downloader
import com.tonyodev.fetch2core.Extras
import com.tonyodev.fetch2core.getOutputResourceWrapper
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.net.CookieHandler
import java.net.CookieManager
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** Regression tests for bugs reported in GitHub issues and found in the second review. */
@RunWith(AndroidJUnit4::class)
class IssueRegressionTest {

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
        namespace: String = "issues-${System.nanoTime()}",
        configure: FetchConfiguration.Builder.() -> Unit = {}
    ): FetchTestHarness {
        server.dispatcher = dispatcher
        server.start()
        return FetchTestHarness(namespace = namespace, configure = {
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
        // Status history goes into the failure message, which makes timeouts diagnosable.
        val seen = mutableListOf<String>()
        try {
            awaitMain(timeoutMillis, "download $id to reach ${statuses.toList()}") {
                val d = get(id)
                val tag = "${d?.status}/${d?.error}/${d?.downloaded}/${d?.total}/retry=${d?.autoRetryAttempts}"
                if (seen.lastOrNull() != tag) seen.add(tag)
                d?.status in statuses
            }
        } catch (e: AssertionError) {
            throw AssertionError("${e.message}; status history: $seen")
        }
        return get(id)!!
    }

    /** Guard for #594: only the FileDescriptor used to be kept, so on devices the GC could finalize the
     *  ParcelFileDescriptor mid-download, closing the fd (EBADF). The JVM doesn't finalize it the same way, so
     *  this test can't reproduce the race; it checks the wrapper stays usable after GC and writes correctly. */
    @Test
    fun outputWrapperKeepsTheParcelFileDescriptorAlive() {
        val file = File.createTempFile("pfd", ".bin")
        // Built in a separate frame so nothing but the wrapper can reference the ParcelFileDescriptor.
        val wrapper = openWrapperWithoutKeepingTheDescriptor(file)
        repeat(5) {
            System.gc()
            System.runFinalization()
            Thread.sleep(20)
        }
        wrapper.write(byteArrayOf(1, 2, 3))
        wrapper.flush()
        wrapper.close()
        assertArrayEquals(byteArrayOf(1, 2, 3), file.readBytes())
        file.delete()
    }

    private fun openWrapperWithoutKeepingTheDescriptor(file: File) =
        getOutputResourceWrapper(ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_WRITE))

    /** Regression: re-downloading a shorter file over a longer one left the old file's tail behind. */
    @Test
    fun redownloadOverALongerFileLeavesNoStaleBytes() {
        val newContent = randomBytes(4_000, seed = 1)
        val h = start(ContentDispatcher(newContent, supportsRanges = false, chunked = true))
        val target = File(h.file("reused.bin")).apply { writeBytes(randomBytes(10_000, seed = 2)) }

        val request = h.enqueue(Request(server.url("/short").toString(), target.absolutePath))
        val download = h.awaitStatus(request.id, Status.COMPLETED, Status.FAILED)

        assertEquals("error=${download.error}", Status.COMPLETED, download.status)
        assertArrayEquals(newContent, target.readBytes())
    }

    /** Regression (#651): parallel mode fetched the whole body in two extra requests before the slices. */
    @Test
    fun parallelDownloadDoesNotFetchTheBodyExtraTimes() {
        val content = randomBytes(300_000, seed = 3)
        val h = start(ContentDispatcher(content, supportsRanges = true), Downloader.FileDownloaderType.PARALLEL)
        val request = h.enqueue(Request(server.url("/p").toString(), h.file("p.bin")))
        assertEquals(Status.COMPLETED, h.awaitStatus(request.id, Status.COMPLETED, Status.FAILED).status)

        val ranges = List(server.requestCount) { server.takeRequest().getHeader("Range") }
        assertEquals("opening request should ask for one byte", "bytes=0-0", ranges.first())
        assertEquals("one opening request + 2 slices, got $ranges", 3, ranges.size)
        assertArrayEquals(content, File(request.file).readBytes())
    }

    /** Regression (#595): only one redirect hop was followed. */
    @Test
    fun followsRedirectChains() {
        val content = randomBytes(2_000, seed = 4)
        val files = ContentDispatcher(content, supportsRanges = true)
        val dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/a" -> MockResponse().setResponseCode(302).setHeader("Location", "/b")
                "/b" -> MockResponse().setResponseCode(307).setHeader("Location", "c")
                else -> files.dispatch(request)
            }
        }
        val prefs = HttpUrlConnectionDownloader.HttpUrlConnectionPreferences().apply { followsRedirect = false }
        server.dispatcher = dispatcher
        server.start()
        val h = FetchTestHarness(configure = { setHttpDownloader(HttpUrlConnectionDownloader(prefs, Downloader.FileDownloaderType.SEQUENTIAL)) })
            .also { harness = it }

        val request = h.enqueue(Request(server.url("/a").toString(), h.file("r.bin")))
        val download = h.awaitStatus(request.id, Status.COMPLETED, Status.FAILED)

        assertEquals("error=${download.error}", Status.COMPLETED, download.status)
        assertArrayEquals(content, File(request.file).readBytes())
    }

    /** Regression (#536): resuming after the remote file changed stitched the old start onto the new file. */
    @Test
    fun resumeRestartsWhenTheRemoteFileChanged() {
        val original = randomBytes(1_000_000, seed = 5)
        val replacement = randomBytes(150_000, seed = 6)
        val dispatcher = ContentDispatcher(original, supportsRanges = true, throttleBytesPerSecond = 100_000)
        val h = start(dispatcher) { setProgressReportingInterval(100) }
        val request = h.enqueue(Request(server.url("/changing").toString(), h.file("changing.bin")))
        h.awaitMain(message = "some progress") { (h.get(request.id)?.downloaded ?: 0) > 20_000 }
        h.fetch.pause(request.id)
        h.awaitStatus(request.id, Status.PAUSED)

        dispatcher.content = replacement
        h.fetch.resume(request.id)

        val download = h.awaitStatus(request.id, Status.COMPLETED, Status.FAILED, timeoutMillis = 25_000)
        assertEquals(Status.COMPLETED, download.status)
        assertArrayEquals(replacement, File(request.file).readBytes())
    }

    /** Regression: a hash mismatch became COMPLETED on the next attempt (416 response, no hash to check). */
    @Test
    fun hashMismatchNeverReportsCompleted() {
        val content = randomBytes(5_000, seed = 7)
        val h = start(ContentDispatcher(content, supportsRanges = true, contentMd5 = md5Base64(byteArrayOf(9, 9, 9)))) {
            enableHashCheck(true)
            setAutoRetryMaxAttempts(2)
        }
        val request = h.enqueue(Request(server.url("/bad-hash").toString(), h.file("bad.bin")))

        val download = h.awaitStatus(request.id, Status.COMPLETED, Status.FAILED)

        assertEquals(Status.FAILED, download.status)
        assertEquals(Error.INVALID_CONTENT_HASH, download.error)
    }

    /** Regression: a standard (base64, RFC 1864) Content-MD5 was compared to hex and always failed. */
    @Test
    fun base64ContentMd5IsAccepted() {
        val content = randomBytes(5_000, seed = 8)
        val h = start(ContentDispatcher(content, supportsRanges = true, contentMd5 = md5Base64(content))) { enableHashCheck(true) }
        val request = h.enqueue(Request(server.url("/good-hash").toString(), h.file("good.bin")))

        val download = h.awaitStatus(request.id, Status.COMPLETED, Status.FAILED)

        assertEquals("error=${download.error}", Status.COMPLETED, download.status)
    }

    /** Regression: replaceExtras on a running download interrupted it and left it DOWNLOADING forever. */
    @Test
    fun replaceExtrasOnARunningDownloadLetsItFinish() {
        val content = randomBytes(200_000, seed = 9)
        val h = start(ContentDispatcher(content, supportsRanges = true, throttleBytesPerSecond = 100_000))
        val request = h.enqueue(Request(server.url("/extras").toString(), h.file("extras.bin")))
        h.awaitStatus(request.id, Status.DOWNLOADING)

        val updated = AtomicReference<Download>()
        h.fetch.replaceExtras(request.id, Extras(mapOf("title" to "new")), { updated.set(it) }, { throw AssertionError("replaceExtras: $it") })
        h.awaitMain(message = "replaceExtras") { updated.get() != null }

        val download = h.awaitStatus(request.id, Status.COMPLETED, Status.FAILED, timeoutMillis = 25_000)
        assertEquals(Status.COMPLETED, download.status)
        assertEquals("new", download.extras.getString("title", ""))
        assertArrayEquals(content, File(request.file).readBytes())
    }

    /** Regression: updateRequest deleted the old download first and reported success even when the new one failed. */
    @Test
    fun failedUpdateRequestKeepsTheOldDownloadAndReportsTheError() {
        val h = start(ContentDispatcher(ByteArray(10), supportsRanges = true)) { enableAutoStart(false) }
        val original = h.enqueue(Request("https://example.com/original", h.file("original.bin")))
        File(original.file).writeText("keep")
        h.enqueue(Request("https://example.com/other", h.file("taken.bin")))

        val error = AtomicReference<Error>()
        val success = AtomicReference<Download>()
        val replacement = Request("https://example.com/new", h.file("taken.bin")).apply {
            enqueueAction = EnqueueAction.DO_NOT_ENQUEUE_IF_EXISTING
        }
        h.fetch.updateRequest(original.id, replacement, true, { success.set(it) }, { error.set(it) })
        h.awaitMain(message = "updateRequest result") { error.get() != null || success.get() != null }

        assertEquals(Error.REQUEST_WITH_FILE_PATH_ALREADY_EXIST, error.get())
        assertNotNull("old download must still exist", h.get(original.id))
        assertEquals("keep", File(original.file).readText())
    }

    /** Regression (#659): cleanup calls on a closed instance threw "This fetch instance has been closed". */
    @Test
    fun removeCallsOnAClosedInstanceAreNoOps() {
        val h = start(ContentDispatcher(ByteArray(10), supportsRanges = true)) { enableAutoStart(false) }
        val listener = object : AbstractFetchListener() {}
        h.fetch.addListener(listener)
        h.fetch.close()

        h.fetch.removeListener(listener)
        h.fetch.removeFetchObserversForDownload(1)
    }

    /** Regression: startup marked half-finished rows COMPLETED silently; they now finish with onCompleted. */
    @Test
    fun downloadInterruptedAtTheVeryEndCompletesWithACallbackAfterRestart() {
        val content = randomBytes(3_000, seed = 10)
        val dispatcher = ContentDispatcher(content, supportsRanges = true)
        val namespace = "restart-${System.nanoTime()}"
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val target = File(File(context.filesDir, namespace).apply { mkdirs() }, "almost.bin").apply { writeBytes(content) }
        server.dispatcher = dispatcher
        server.start()
        // Simulate a process that died after writing every byte but before marking the download complete.
        val seeded = newDownloadInfo(server.url("/almost").toString(), target.absolutePath, namespace).apply {
            status = Status.DOWNLOADING
            downloaded = content.size.toLong()
            total = content.size.toLong()
        }
        val db = newDatabaseManager(context, namespace)
        onBackground { db.insert(seeded); db.close() }

        val completed = AtomicInteger(0)
        val h = FetchTestHarness(namespace = namespace, configure = { setHttpDownloader(HttpUrlConnectionDownloader(Downloader.FileDownloaderType.SEQUENTIAL)) })
            .also { harness = it }
        h.fetch.addListener(object : AbstractFetchListener() {
            override fun onCompleted(download: Download) {
                if (download.id == seeded.id) completed.incrementAndGet()
            }
        })

        h.awaitMain(message = "onCompleted after restart") { completed.get() == 1 }
        assertArrayEquals(content, target.readBytes())
    }

    /** Regression: every request replaced the app's process-wide CookieHandler. */
    @Test
    fun appCookieHandlerIsNotReplaced() {
        val appHandler = CookieManager()
        val previous = CookieHandler.getDefault()
        CookieHandler.setDefault(appHandler)
        try {
            val h = start(ContentDispatcher(ByteArray(100), supportsRanges = true))
            val request = h.enqueue(Request(server.url("/c").toString(), h.file("c.bin")))
            h.awaitStatus(request.id, Status.COMPLETED, Status.FAILED)
            assertSame(appHandler, CookieHandler.getDefault())
        } finally {
            CookieHandler.setDefault(previous)
        }
    }

    /** Regression: getContentLengthForRequest returned the size of a 404 error page. */
    @Test
    fun contentLengthOfAMissingFileIsUnknown() {
        val notFound = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = MockResponse().setResponseCode(404).setBody("<html>not found</html>")
        }
        val h = start(notFound) { enableAutoStart(false) }
        val length = AtomicReference<Long>()
        h.fetch.getContentLengthForRequest(Request(server.url("/missing").toString(), h.file("m.bin")), true, { length.set(it) }, { length.set(-2L) })
        h.awaitMain(message = "content length") { length.get() != null }
        assertNotEquals("<html>not found</html>".length.toLong(), length.get())
        assertTrue(length.get() < 0)
    }
}
