package com.tonyodev.fetch2.downloader

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import android.content.Context
import com.tonyodev.fetch2.Download
import com.tonyodev.fetch2.Error
import com.tonyodev.fetch2.FetchConfiguration
import com.tonyodev.fetch2.FetchTestHarness
import com.tonyodev.fetch2.HttpUrlConnectionDownloader
import com.tonyodev.fetch2.Request
import com.tonyodev.fetch2.Status
import com.tonyodev.fetch2.newDatabaseManager
import com.tonyodev.fetch2.onBackground
import com.tonyodev.fetch2.randomBytes
import com.tonyodev.fetch2.util.stagedOutput
import com.tonyodev.fetch2core.DefaultStorageResolver
import com.tonyodev.fetch2core.Downloader
import com.tonyodev.fetch2core.OutputResourceWrapper
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.Collections
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Tests for resume validation with ETag / If-Range, progress across a renewed url, and the version 8 schema. */
@RunWith(AndroidJUnit4::class)
class ResumeCompatibilityTest {

    private val server = MockWebServer()
    private var harness: FetchTestHarness? = null

    @After
    fun tearDown() {
        harness?.close()
        server.shutdown()
    }

    /** Serves [content] with a strong ETag and honours Range and If-Range like a standards-following server. */
    private class EntityDispatcher(@Volatile var content: ByteArray, @Volatile var tag: String) : Dispatcher() {
        /** Answers a range request with 206 whatever If-Range says, like a server that does not implement it. */
        @Volatile var ignoreIfRange = false
        /** "path | Range | If-Range" for every request, in order. */
        val requests: MutableList<String> = Collections.synchronizedList(mutableListOf<String>())

        override fun dispatch(request: RecordedRequest): MockResponse {
            val content = this.content
            val range = request.getHeader("Range")
            val ifRange = request.getHeader("If-Range")
            requests.add("${request.path} | $range | $ifRange")
            val start = range?.removePrefix("bytes=")?.substringBefore("-")?.toLongOrNull() ?: 0L
            val response = if (start > 0 && start < content.size && (ignoreIfRange || ifRange == null || ifRange == tag)) {
                MockResponse().setResponseCode(206)
                    .setHeader("Content-Range", "bytes $start-${content.size - 1}/${content.size}")
                    .setBody(Buffer().write(content, start.toInt(), (content.size - start).toInt()))
            } else {
                MockResponse().setResponseCode(200).setBody(Buffer().write(content))
            }
            return response.setHeader("ETag", tag).setHeader("Accept-Ranges", "bytes")
                .throttleBody(20_000, 100, TimeUnit.MILLISECONDS)
        }
    }

    private fun start(dispatcher: Dispatcher, configure: FetchConfiguration.Builder.() -> Unit = {}): FetchTestHarness {
        server.dispatcher = dispatcher
        server.start()
        return FetchTestHarness(configure = {
            setHttpDownloader(HttpUrlConnectionDownloader(Downloader.FileDownloaderType.SEQUENTIAL))
            setProgressReportingInterval(100)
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

    private fun FetchTestHarness.awaitStatus(id: Int, vararg statuses: Status, timeoutMillis: Long = 25_000): Download {
        awaitMain(timeoutMillis, "download $id to reach ${statuses.toList()}") { get(id)?.status in statuses }
        return get(id)!!
    }

    private fun FetchTestHarness.pauseAfterSomeProgress(id: Int) {
        awaitMain(message = "some progress") { (get(id)?.downloaded ?: 0) > 20_000 }
        fetch.pause(id)
        awaitStatus(id, Status.PAUSED)
    }

    /**
     * Regression: a resume only compared file sizes, so a remote file replaced by another of the same size was
     * appended to the old start. The saved ETag is sent as If-Range, and the server's full response restarts it.
     */
    @Test
    fun resumeRestartsWhenTheRemoteFileChangedButKeptItsSize() {
        val original = randomBytes(400_000, seed = 51)
        val replacement = randomBytes(400_000, seed = 52)
        val dispatcher = EntityDispatcher(original, "\"v1\"")
        val h = start(dispatcher)
        val request = h.enqueue(Request(server.url("/same-size").toString(), h.file("same-size.bin")))
        h.pauseAfterSomeProgress(request.id)

        dispatcher.content = replacement
        dispatcher.tag = "\"v2\""
        h.fetch.resume(request.id)

        assertEquals(Status.COMPLETED, h.awaitStatus(request.id, Status.COMPLETED, Status.FAILED).status)
        assertArrayEquals(replacement, File(request.file).readBytes())
        assertTrue("requests=${dispatcher.requests}", dispatcher.requests.last().endsWith("| \"v1\""))
    }

    /**
     * Regression: a server that ignores If-Range answered the resume with a 206 carrying the new ETag. The
     * download failed with RESPONSE_NOT_SUCCESSFUL and every retry repeated the same request.
     */
    @Test
    fun resumeRestartsWhenTheServerIgnoresIfRange() {
        val replacement = randomBytes(400_000, seed = 56)
        val dispatcher = EntityDispatcher(randomBytes(400_000, seed = 55), "\"v1\"").apply { ignoreIfRange = true }
        val h = start(dispatcher)
        val request = h.enqueue(Request(server.url("/ignores-if-range").toString(), h.file("ignores.bin")))
        h.pauseAfterSomeProgress(request.id)

        dispatcher.content = replacement
        dispatcher.tag = "\"v2\""
        h.fetch.resume(request.id)

        assertEquals(Status.COMPLETED, h.awaitStatus(request.id, Status.COMPLETED, Status.FAILED).status)
        assertArrayEquals(replacement, File(request.file).readBytes())
    }

    /**
     * Regression: an OutputResourceWrapper written before 3.5.1 does not override supportsTruncation, so every
     * download through a custom StorageResolver was staged in the temp folder and copied to its file at the end.
     */
    @Test
    fun customOutputWrapperIsWrittenDirectlyAndResumes() {
        val content = randomBytes(400_000, seed = 57)
        val context = ApplicationProvider.getApplicationContext<Context>()
        val resolver = object : DefaultStorageResolver(context, File(context.cacheDir, "custom-${System.nanoTime()}").path) {
            override fun getRequestOutputResourceWrapper(request: Downloader.ServerRequest): OutputResourceWrapper {
                val out = java.io.RandomAccessFile(request.file, "rw")
                return object : OutputResourceWrapper() {
                    override fun write(byteArray: ByteArray, offSet: Int, length: Int) = out.write(byteArray, offSet, length)
                    override fun setWriteOffset(offset: Long) = out.seek(offset)
                    override fun flush() {}
                    override fun close() = out.close()
                }
            }
        }
        val h = start(EntityDispatcher(content, "\"v1\"")) { setStorageResolver(resolver) }
        val request = h.enqueue(Request(server.url("/custom-writer").toString(), h.file("custom.bin")))
        h.pauseAfterSomeProgress(request.id)

        val paused = h.get(request.id)!!
        assertTrue("bytes go to the file itself", File(request.file).length() >= paused.downloaded)
        assertTrue("nothing is staged", !stagedOutput(resolver, paused).exists())

        h.fetch.resume(request.id)
        assertEquals(Status.COMPLETED, h.awaitStatus(request.id, Status.COMPLETED, Status.FAILED).status)
        assertArrayEquals(content, File(request.file).readBytes())
    }

    /** A resume against the unchanged file continues from the saved offset and produces the same bytes. */
    @Test
    fun resumeContinuesWhenTheEntityIsUnchanged() {
        val content = randomBytes(400_000, seed = 53)
        val dispatcher = EntityDispatcher(content, "\"v1\"")
        val h = start(dispatcher)
        val request = h.enqueue(Request(server.url("/unchanged").toString(), h.file("unchanged.bin")))
        h.pauseAfterSomeProgress(request.id)

        h.fetch.resume(request.id)

        assertEquals(Status.COMPLETED, h.awaitStatus(request.id, Status.COMPLETED, Status.FAILED).status)
        assertArrayEquals(content, File(request.file).readBytes())
        val resumeRange = dispatcher.requests.last().split(" | ")[1]
        assertTrue("requests=${dispatcher.requests}", resumeRange != "bytes=0-")
    }

    /**
     * A url whose query was renewed (an expired signature) names the same resource, so updateRequest keeps the
     * progress and the resume is validated with If-Range. A url for another path starts again.
     */
    @Test
    fun renewedUrlKeepsProgressAndAnotherPathStartsAgain() {
        val content = randomBytes(400_000, seed = 54)
        val dispatcher = EntityDispatcher(content, "\"v1\"")
        val h = start(dispatcher)
        val file = h.file("renewed.bin")
        val request = h.enqueue(Request(server.url("/signed?sig=1").toString(), file))
        h.pauseAfterSomeProgress(request.id)
        val saved = h.get(request.id)!!.downloaded

        val renewed = update(h, request.id, Request(server.url("/signed?sig=2").toString(), file))
        assertEquals(saved, renewed.downloaded)

        val moved = update(h, renewed.id, Request(server.url("/other").toString(), file))
        assertEquals(0L, moved.downloaded)

        h.fetch.resume(moved.id)
        assertEquals(Status.COMPLETED, h.awaitStatus(moved.id, Status.COMPLETED, Status.FAILED).status)
        assertArrayEquals(content, File(file).readBytes())
    }

    private fun update(h: FetchTestHarness, id: Int, request: Request): Download {
        val ok = AtomicReference<Download>()
        val err = AtomicReference<Error>()
        h.fetch.updateRequest(id, request, false, { ok.set(it) }, { err.set(it) })
        h.awaitMain(message = "updateRequest") { ok.get() != null || err.get() != null }
        return ok.get() ?: throw AssertionError("updateRequest failed: ${err.get()}")
    }

    /** A version 7 database (3.5.0 and earlier) opens with its rows intact after the version 8 migration. */
    @Test
    fun versionSevenDatabaseMigratesWithItsRows() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val namespace = "migrate-${System.nanoTime()}"
        context.openOrCreateDatabase("$namespace.db", 0, null).use { db ->
            db.execSQL("""CREATE TABLE requests (
                _id INTEGER NOT NULL PRIMARY KEY, _namespace TEXT NOT NULL, _url TEXT NOT NULL,
                _file TEXT NOT NULL, _group INTEGER NOT NULL, _priority INTEGER NOT NULL,
                _headers TEXT NOT NULL, _written_bytes INTEGER NOT NULL, _total_bytes INTEGER NOT NULL,
                _status INTEGER NOT NULL, _error INTEGER NOT NULL, _network_type INTEGER NOT NULL,
                _created INTEGER NOT NULL, _tag TEXT, _enqueue_action INTEGER NOT NULL,
                _identifier INTEGER NOT NULL, _download_on_enqueue INTEGER NOT NULL, _extras TEXT NOT NULL,
                _auto_retry_max_attempts INTEGER NOT NULL, _auto_retry_attempts INTEGER NOT NULL)""")
            db.execSQL("CREATE UNIQUE INDEX index_requests__file ON requests (_file)")
            db.execSQL("CREATE INDEX index_requests__group__status ON requests (_group, _status)")
            db.execSQL("""INSERT INTO requests VALUES (7, ?, 'https://example.com/a', '/tmp/a.bin', 0, 0, '{}',
                1234, 5000, ?, 0, 0, 0, NULL, 0, 0, 1, '{}', 0, 0)""", arrayOf<Any>(namespace, Status.PAUSED.value))
            db.version = 7
        }

        val manager = newDatabaseManager(context, namespace)
        try {
            val row = onBackground { manager.get(7) }
            assertEquals(1234L, row?.downloaded)
            assertEquals(5000L, row?.total)
            assertEquals(Status.PAUSED, row?.status)
            assertNull(row?.entityTag)
        } finally {
            onBackground { manager.close() }
        }
    }
}
