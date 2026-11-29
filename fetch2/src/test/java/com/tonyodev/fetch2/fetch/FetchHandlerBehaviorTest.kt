package com.tonyodev.fetch2.fetch

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.tonyodev.fetch2.CompletedDownload
import com.tonyodev.fetch2.Download
import com.tonyodev.fetch2.EnqueueAction
import com.tonyodev.fetch2.Error
import com.tonyodev.fetch2.FetchTestHarness
import com.tonyodev.fetch2.Request
import com.tonyodev.fetch2.Status
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.atomic.AtomicReference

@RunWith(AndroidJUnit4::class)
class FetchHandlerBehaviorTest {

    private var harness: FetchTestHarness? = null
    private val server = MockWebServer()

    private fun harness(configure: com.tonyodev.fetch2.FetchConfiguration.Builder.() -> Unit): FetchTestHarness {
        return FetchTestHarness(configure = configure).also { harness = it }
    }

    @After
    fun tearDown() {
        harness?.close()
        server.shutdown()
    }

    private fun FetchTestHarness.enqueueAndWait(request: Request): Pair<Request?, Error?> {
        val ok = AtomicReference<Request>()
        val err = AtomicReference<Error>()
        fetch.enqueue(request, { ok.set(it) }, { err.set(it) })
        awaitMain(message = "enqueue result") { ok.get() != null || err.get() != null }
        return Pair(ok.get(), err.get())
    }

    private fun FetchTestHarness.downloadOrNull(id: Int): Download? {
        val result = AtomicReference<Download?>()
        val done = AtomicReference(false)
        fetch.getDownload(id) { result.set(it); done.set(true) }
        awaitMain(message = "getDownload($id)") { done.get() }
        return result.get()
    }

    /** Regression: the incremented name was computed and then thrown away, so the original file was overwritten. */
    @Test
    fun incrementFileNameEnqueuesUnderANewName() {
        val h = harness { enableAutoStart(false) }
        val original = File(h.file("song.mp3")).apply { writeText("keep me") }

        val (request, error) = h.enqueueAndWait(Request("https://example.com/song", original.absolutePath).apply {
            enqueueAction = EnqueueAction.INCREMENT_FILE_NAME
        })

        assertNull(error)
        assertEquals(File(h.dir, "song (1).mp3").absolutePath, request!!.file)
        assertEquals("keep me", original.readText())
        assertNotNull(h.downloadOrNull(request.id))
    }

    /** Regression: re-enqueuing a file with a new url reported success but left no row for the new id. */
    @Test
    fun reEnqueueSameFileWithNewUrlReplacesTheOldEntry() {
        val h = harness { enableAutoStart(false) }
        val path = h.file("video.mp4")
        val (first, _) = h.enqueueAndWait(Request("https://example.com/v?sig=old", path))
        val (second, error) = h.enqueueAndWait(Request("https://example.com/v?sig=new", path))

        assertNull(error)
        assertNotEquals(first!!.id, second!!.id)
        val stored = h.downloadOrNull(second.id)
        assertNotNull("new id must exist in the database", stored)
        assertEquals("https://example.com/v?sig=new", stored!!.url)
        assertNull("old entry should be replaced", h.downloadOrNull(first.id))
    }

    /** Regression: registering a completed download for a tracked path deleted that file from disk. */
    @Test
    fun addCompletedDownloadKeepsTheFileWhenPathIsAlreadyTracked() {
        val h = harness { enableAutoStart(false) }
        val file = File(h.file("done.bin"))
        h.enqueueAndWait(Request("https://example.com/done", file.absolutePath))
        file.writeText("finished bytes")

        val result = AtomicReference<Download>()
        val err = AtomicReference<Error>()
        h.fetch.addCompletedDownload(CompletedDownload().apply {
            url = "https://example.com/done"
            this.file = file.absolutePath
            fileByteSize = file.length()
        }, false, { result.set(it) }, { err.set(it) })
        h.awaitMain(message = "addCompletedDownload") { result.get() != null || err.get() != null }

        assertNull(err.get())
        assertTrue("file must still exist", file.exists())
        assertEquals("finished bytes", file.readText())
        assertEquals(Status.COMPLETED, h.downloadOrNull(result.get().id)!!.status)
    }

    @Test
    fun downloadCompletesWithDefaultSettings() {
        server.enqueue(MockResponse().setBody(Buffer().write(ByteArray(2048) { it.toByte() })))
        server.start()
        val h = harness { }
        val (request, error) = h.enqueueAndWait(Request(server.url("/plain").toString(), h.file("plain.bin")))
        assertNull(error)

        h.awaitMain(message = "plain download to complete") {
            val d = h.downloadOrNull(request!!.id)
            d?.status == Status.COMPLETED || d?.status == Status.FAILED
        }
        val d = h.downloadOrNull(request!!.id)!!
        assertEquals("error=${d.error}", Status.COMPLETED, d.status)
        assertEquals(2048L, File(request.file).length())
    }

    /** Regression: changing the concurrent limit while idle was ignored, so a limit of 0 could never be raised. */
    @Test
    fun raisingConcurrentLimitWhileIdleStartsQueuedDownloads() {
        val body = Buffer().write(ByteArray(4096) { it.toByte() })
        server.enqueue(MockResponse().setBody(body))
        server.start()
        val h = harness { setDownloadConcurrentLimit(0) }
        val (request, _) = h.enqueueAndWait(Request(server.url("/file").toString(), h.file("limited.bin")))

        Thread.sleep(300)
        assertEquals(Status.QUEUED, h.downloadOrNull(request!!.id)!!.status)

        h.fetch.setDownloadConcurrentLimit(1)

        h.awaitMain(message = "download to complete") { h.downloadOrNull(request.id)?.status == Status.COMPLETED }
        assertEquals(4096L, File(request.file).length())
    }
}
