package com.tonyodev.fetch2

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.tonyodev.fetch2core.FetchFileServerUriBuilder
import com.tonyodev.fetch2core.FileResource
import com.tonyodev.fetch2fileserver.FetchFileServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Real FetchFileServer + real Fetch client talking over a loopback socket. */
@RunWith(AndroidJUnit4::class)
class FileServerEndToEndTest {

    private val harness = FetchTestHarness()
    private val server: FetchFileServer = FetchFileServer.Builder(harness.context)
        .setFileServerDatabaseName("e2e-${System.nanoTime()}.db")
        .setClearDatabaseOnShutdown(true)
        .build()
        .also { it.start() }

    @After
    fun tearDown() {
        if (!server.isShutDown) server.shutDown(true)
        harness.close()
    }

    private fun share(name: String, content: ByteArray, id: Long): FileResource {
        val source = File(harness.dir, "source-$name").apply { writeBytes(content) }
        val resource = FileResource().apply {
            this.id = id
            this.name = name
            file = source.absolutePath
            length = content.size.toLong()
        }
        server.addFileResource(resource)
        // addFileResource is async on the server's io thread; wait until it is visible.
        harness.awaitMain(message = "resource $id registered") {
            val found = AtomicReference<Boolean?>()
            server.containsFileResource(id) { found.set(it) }
            val deadline = System.currentTimeMillis() + 2_000
            while (found.get() == null && System.currentTimeMillis() < deadline) {
                org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                Thread.sleep(5)
            }
            found.get() == true
        }
        return resource
    }

    private fun downloadFromServer(resourceId: Long, target: String, harness: FetchTestHarness = this.harness): Download {
        val url = FetchFileServerUriBuilder()
            .setHostInetAddress("127.0.0.1", server.port)
            .setFileResourceIdentifier(resourceId)
            .toString()
        val ok = AtomicReference<Request>()
        harness.fetch.enqueue(Request(url, target), { ok.set(it) }, { throw AssertionError("enqueue failed: $it") })
        harness.awaitMain(message = "enqueue") { ok.get() != null }
        val result = AtomicReference<Download?>()
        harness.awaitMain(timeoutMillis = 20_000, message = "file server download") {
            val done = AtomicBoolean(false)
            harness.fetch.getDownload(ok.get().id) { result.set(it); done.set(true) }
            while (!done.get()) {
                org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                Thread.sleep(5)
            }
            result.get()?.status == Status.COMPLETED || result.get()?.status == Status.FAILED
        }
        return result.get()!!
    }

    @Test
    fun downloadsAFileFromTheFileServerByteForByte() {
        val content = randomBytes(750_000, seed = 99)
        share("movie.bin", content, id = 1001)

        val download = downloadFromServer(1001, harness.file("movie.bin"))

        assertEquals("error=${download.error}", Status.COMPLETED, download.status)
        assertArrayEquals(content, File(download.file).readBytes())
        assertEquals(content.size.toLong(), download.total)
    }

    /**
     * Regression: the parallel downloader's opening request became "bytes=0-0" to read the size cheaply. FetchFileServer
     * treats the range end as exclusive, answered with a length of 0, and every parallel download failed.
     */
    @Test
    fun parallelDownloadFromTheFileServer() {
        val content = randomBytes(300_000, seed = 7)
        share("parallel.bin", content, id = 3003)
        val parallel = FetchTestHarness(configure = {
            setFileServerDownloader(FetchFileServerDownloader(com.tonyodev.fetch2core.Downloader.FileDownloaderType.PARALLEL))
        })
        try {
            val download = downloadFromServer(3003, parallel.file("parallel.bin"), parallel)

            assertEquals("error=${download.error}", Status.COMPLETED, download.status)
            assertArrayEquals(content, File(download.file).readBytes())
        } finally {
            parallel.close()
        }
    }

    /**
     * Regression: resuming a sequential file server download counted the saved offset twice (total became
     * downloaded + file size), so it finished short of its "total" and failed as incomplete.
     */
    @Test
    fun resumesAPartialDownloadFromTheFileServer() {
        val content = randomBytes(400_000, seed = 21)
        share("resume.bin", content, id = 4004)
        val namespace = "resume-${System.nanoTime()}"
        val target = File(File(harness.context.filesDir, namespace).apply { mkdirs() }, "resume.bin")
        val saved = 150_000
        target.writeBytes(content.copyOfRange(0, saved))
        val url = FetchFileServerUriBuilder()
            .setHostInetAddress("127.0.0.1", server.port)
            .setFileResourceIdentifier(4004)
            .toString()
        val info = newDownloadInfo(url, target.absolutePath, namespace).apply {
            status = Status.QUEUED
            downloaded = saved.toLong()
            total = content.size.toLong()
        }
        val database = newDatabaseManager(harness.context, namespace)
        onBackground { database.insert(info); database.close() }

        val resumed = FetchTestHarness(namespace = namespace)
        try {
            val result = AtomicReference<Download?>()
            resumed.awaitMain(timeoutMillis = 20_000, message = "resumed file server download") {
                val done = AtomicBoolean(false)
                resumed.fetch.getDownload(info.id) { result.set(it); done.set(true) }
                while (!done.get()) {
                    org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                    Thread.sleep(5)
                }
                result.get()?.status == Status.COMPLETED || result.get()?.status == Status.FAILED
            }
            val download = result.get()!!

            assertEquals("error=${download.error}", Status.COMPLETED, download.status)
            assertEquals(content.size.toLong(), download.total)
            assertArrayEquals(content, target.readBytes())
        } finally {
            resumed.close()
        }
    }

    /** Regression: a resource added without a length was served, and saved by clients, as an empty file. */
    @Test
    fun resourceAddedWithoutALengthIsServedInFull() {
        val content = randomBytes(60_000, seed = 22)
        val source = File(harness.dir, "source-nolength.bin").apply { writeBytes(content) }
        server.addFileResource(FileResource().apply {
            id = 6006
            name = "nolength.bin"
            file = source.absolutePath
        })
        harness.awaitMain(message = "resource registered") {
            val found = AtomicReference<Boolean?>()
            server.containsFileResource(6006) { found.set(it) }
            val deadline = System.currentTimeMillis() + 2_000
            while (found.get() == null && System.currentTimeMillis() < deadline) {
                org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                Thread.sleep(5)
            }
            found.get() == true
        }

        val download = downloadFromServer(6006, harness.file("nolength.bin"))

        assertEquals("error=${download.error}", Status.COMPLETED, download.status)
        assertArrayEquals(content, File(download.file).readBytes())
    }

    /** Regression: names with quotes produced invalid catalog JSON, breaking the catalog for every client. */
    @Test
    fun catalogIsValidJsonForNamesWithQuotes() {
        share("my \"best\" clip\\.mp4", ByteArray(10), id = 2002)

        val catalog = AtomicReference<String>()
        server.getCatalog { catalog.set(it) }
        harness.awaitMain(message = "catalog") { catalog.get() != null }

        val entries = JSONObject(catalog.get()).getJSONArray("catalog")
        assertEquals(1, entries.length())
        assertEquals("my \"best\" clip\\.mp4", entries.getJSONObject(0).getString("name"))
    }

    /** Regression: this check ran on the io thread, so the exception crashed the app instead of reaching the caller. */
    @Test
    fun reservedCatalogNameIsRejectedOnTheCallersThread() {
        val error = runCatching {
            server.addFileResource(FileResource().apply { id = 5; name = "Catalog.json"; file = "/tmp/x" })
        }.exceptionOrNull()
        assert(error is IllegalArgumentException) { "expected IllegalArgumentException, got $error" }
    }
}
