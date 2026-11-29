package com.tonyodev.fetch2.downloader

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.tonyodev.fetch2.ContentDispatcher
import com.tonyodev.fetch2.Download
import com.tonyodev.fetch2.Error
import com.tonyodev.fetch2.FetchConfiguration
import com.tonyodev.fetch2.FetchTestHarness
import com.tonyodev.fetch2.HttpUrlConnectionDownloader
import com.tonyodev.fetch2.Request
import com.tonyodev.fetch2.Status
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
import java.io.File
import java.util.concurrent.atomic.AtomicReference

/** End-to-end download tests: real Fetch, real HttpUrlConnectionDownloader, local MockWebServer. */
@RunWith(AndroidJUnit4::class)
class DownloadEngineTest {

    private val server = MockWebServer()
    private var harness: FetchTestHarness? = null

    @After
    fun tearDown() {
        harness?.close()
        server.shutdown()
    }

    private fun start(
        dispatcher: Dispatcher,
        mode: Downloader.FileDownloaderType,
        configure: FetchConfiguration.Builder.() -> Unit = {}
    ): FetchTestHarness {
        server.dispatcher = dispatcher
        server.start()
        return FetchTestHarness(configure = {
            setHttpDownloader(HttpUrlConnectionDownloader(mode))
            configure()
        }).also { harness = it }
    }

    private fun FetchTestHarness.enqueue(name: String): Request {
        val ok = AtomicReference<Request>()
        val err = AtomicReference<Error>()
        fetch.enqueue(Request(server.url("/$name").toString(), file(name)), { ok.set(it) }, { err.set(it) })
        awaitMain(message = "enqueue") { ok.get() != null || err.get() != null }
        return ok.get() ?: throw AssertionError("enqueue failed: ${err.get()}")
    }

    private fun FetchTestHarness.get(id: Int): Download? {
        val result = AtomicReference<Download?>()
        val done = AtomicReference(false)
        fetch.getDownload(id) { result.set(it); done.set(true) }
        awaitMain(message = "getDownload") { done.get() }
        return result.get()
    }

    private fun FetchTestHarness.awaitTerminal(id: Int, timeoutMillis: Long = 15_000): Download {
        awaitMain(timeoutMillis, "download $id to finish") {
            val s = get(id)?.status
            s == Status.COMPLETED || s == Status.FAILED
        }
        return get(id)!!
    }

    @Test
    fun parallelDownloadFromRangeServerIsByteExact() {
        val content = randomBytes(300_000)
        val h = start(ContentDispatcher(content, supportsRanges = true), Downloader.FileDownloaderType.PARALLEL)
        val request = h.enqueue("ranged.bin")

        val download = h.awaitTerminal(request.id)

        assertEquals("error=${download.error}", Status.COMPLETED, download.status)
        assertArrayEquals(content, File(request.file).readBytes())
        assertTrue("expected several range requests, got ${server.requestCount}", server.requestCount > 2)
    }

    /** Regression: non-range servers were treated as range-capable, so slices wrote byte 0.. at their offsets. */
    @Test
    fun parallelDownloadFromNonRangeServerIsNotCorrupted() {
        val content = randomBytes(300_000, seed = 7)
        val h = start(ContentDispatcher(content, supportsRanges = false), Downloader.FileDownloaderType.PARALLEL)
        val request = h.enqueue("plain.bin")

        val download = h.awaitTerminal(request.id)

        assertEquals("error=${download.error}", Status.COMPLETED, download.status)
        assertArrayEquals(content, File(request.file).readBytes())
    }

    @Test
    fun sequentialDownloadIsByteExact() {
        val content = randomBytes(120_000, seed = 3)
        val h = start(ContentDispatcher(content, supportsRanges = true), Downloader.FileDownloaderType.SEQUENTIAL)
        val request = h.enqueue("seq.bin")

        val download = h.awaitTerminal(request.id)

        assertEquals(Status.COMPLETED, download.status)
        assertArrayEquals(content, File(request.file).readBytes())
    }

    /** Regression: a stream that ended cleanly before the declared total left the download DOWNLOADING forever. */
    @Test
    fun streamEndingBeforeTotalFailsInsteadOfHanging() {
        val short = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse().setResponseCode(206)
                    .setHeader("Content-Range", "bytes 0-99/1000")
                    .setBody(Buffer().write(ByteArray(100)))
        }
        val h = start(short, Downloader.FileDownloaderType.SEQUENTIAL)
        val request = h.enqueue("short.bin")

        val download = h.awaitTerminal(request.id)

        assertEquals(Status.FAILED, download.status)
        assertEquals(Error.UNKNOWN_IO_ERROR, download.error)
    }

    /** Regression: changing the concurrent limit mid-download left the running download stuck in DOWNLOADING. */
    @Test
    fun changingConcurrentLimitMidDownloadRequeuesAndFinishes() {
        val content = randomBytes(200_000, seed = 11)
        val h = start(
            ContentDispatcher(content, supportsRanges = true, throttleBytesPerSecond = 100_000),
            Downloader.FileDownloaderType.SEQUENTIAL
        )
        val request = h.enqueue("slow.bin")
        h.awaitMain(message = "download to start") { h.get(request.id)?.status == Status.DOWNLOADING }

        h.fetch.setDownloadConcurrentLimit(2)

        val download = h.awaitTerminal(request.id, timeoutMillis = 20_000)
        assertEquals("error=${download.error}", Status.COMPLETED, download.status)
        assertArrayEquals(content, File(request.file).readBytes())
    }
}
