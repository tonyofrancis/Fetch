package com.tonyodev.fetch2

import android.content.ContentValues
import android.os.Handler
import android.os.HandlerThread
import android.provider.MediaStore
import androidx.test.InstrumentationRegistry
import androidx.test.filters.SdkSuppress
import com.tonyodev.fetch2.database.DownloadDatabase
import com.tonyodev.fetch2.database.FetchDatabaseManagerImpl
import com.tonyodev.fetch2.fetch.LiveSettings
import com.tonyodev.fetch2.database.DownloadInfo
import com.tonyodev.fetch2core.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

class DownloadRegressionTest {
    private val context = InstrumentationRegistry.getTargetContext()
    private val namespace = "regression-" + UUID.randomUUID()
    private val target = File(context.cacheDir, namespace)
    private lateinit var fetch: Fetch
    private val bytes = "NEW".toByteArray()

    private fun start(
        downloader: HttpUrlConnectionDownloader = body(),
        configure: FetchConfiguration.Builder.() -> Unit = {}
    ) {
        val builder = FetchConfiguration.Builder(context).setNamespace(namespace)
            .enableRetryOnNetworkGain(false).setProgressReportingInterval(20)
            .setHttpDownloader(downloader)
        builder.configure()
        fetch = Fetch.getInstance(builder.build())
    }

    private fun request(url: String = "https://example.invalid/a") = Request(url, target.path)

    private fun body(
        type: Downloader.FileDownloaderType = Downloader.FileDownloaderType.SEQUENTIAL,
        data: ByteArray = bytes,
        hash: String = ""
    ) = object : HttpUrlConnectionDownloader(type) {
        override fun execute(request: Downloader.ServerRequest, interruptMonitor: InterruptMonitor) =
            Downloader.Response(200, true, data.size.toLong(), data.inputStream(), request,
                hash, emptyMap(), false, null)
    }

    private fun batch(vararg requests: Request): List<Pair<DownloadInfo, Boolean>> {
        val result = ArrayBlockingQueue<List<Pair<DownloadInfo, Boolean>>>(1)
        fetch.enqueueBatch(requests.toList()) { result.add(it) }
        return requireNotNull(result.poll(10, TimeUnit.SECONDS)) { "Batch callback timed out" }
    }

    private fun downloads(): List<Download> {
        val result = ArrayBlockingQueue<List<Download>>(1)
        fetch.getDownloads { result.add(it) }
        return requireNotNull(result.poll(10, TimeUnit.SECONDS))
    }

    private fun finish(): Download {
        fetch.awaitFinishOrTimeout(10000)
        return downloads().single()
    }

    @After fun close() {
        if (::fetch.isInitialized) fetch.close()
        target.delete()
    }

    @Test fun reenqueueRestoresMissingCompletedFile() {
        start()
        fetch.enqueue(request())
        assertEquals(Status.COMPLETED, finish().status)
        assertTrue(target.delete())
        fetch.enqueue(request())
        assertEquals(Status.COMPLETED, finish().status)
        assertArrayEquals(bytes, target.readBytes())
    }

    @Test fun shorterResponseRemovesOldTrailingBytes() {
        target.writeText("OLD-FILE")
        start()
        fetch.enqueue(request())
        assertEquals(Status.COMPLETED, finish().status)
        assertArrayEquals(bytes, target.readBytes())
    }

    @Test fun emptyParallelResponseTruncatesExistingFileWithoutPreallocation() {
        target.writeText("OLD-FILE")
        start(body(Downloader.FileDownloaderType.PARALLEL, byteArrayOf())) {
            preAllocateFileOnCreation(false)
        }
        fetch.enqueue(request())
        assertEquals(Status.COMPLETED, finish().status)
        assertEquals(0L, target.length())
    }

    @Test fun rejectedBatchPreservesExistingFileAndReturnsFailureForEveryRequest() {
        start { setDownloadConcurrentLimit(0) }
        val original = request()
        assertTrue(batch(original).single().second)
        target.writeText("keep")
        val replacement = request("https://example.invalid/new").apply {
            enqueueAction = EnqueueAction.REPLACE_EXISTING
        }
        val conflict = request().apply { enqueueAction = EnqueueAction.DO_NOT_ENQUEUE_IF_EXISTING }
        val results = batch(replacement, conflict)
        assertEquals(listOf(replacement.id, conflict.id), results.map { it.first.id })
        assertTrue(results.all { !it.second && it.first.error != Error.NONE })
        assertEquals(original.id, downloads().single().id)
        assertEquals("keep", target.readText())
    }

    @Test fun failedDatabaseCommitRollsBackReplacement() {
        start { setDownloadConcurrentLimit(0) }
        val original = request()
        assertTrue(batch(original).single().second)
        target.writeText("keep")
        val db = context.openOrCreateDatabase("$namespace.db", 0, null)
        db.use {
            it.execSQL("CREATE TRIGGER reject_replacement BEFORE INSERT ON requests " +
                "BEGIN SELECT RAISE(ABORT, 'test rejection'); END")
        }
        val replacement = request("https://example.invalid/new").apply {
            enqueueAction = EnqueueAction.REPLACE_EXISTING
        }
        assertFalse(batch(replacement).single().second)
        assertEquals(original.id, downloads().single().id)
        assertEquals("keep", target.readText())
    }

    private fun openDatabase() = FetchDatabaseManagerImpl(context, namespace, FetchLogger(),
        DownloadDatabase.getMigrations(), LiveSettings(namespace), false,
        DefaultStorageResolver(context, context.cacheDir.path))

    @Test fun closingAndReopeningRoomAfterWritesDoesNotLockTheNextWriter() {
        try {
            repeat(30) { index ->
                openDatabase().use { db ->
                    db.insert(DownloadInfo().apply {
                        id = index
                        file = target.path + index
                    })
                }
            }
        } finally {
            context.deleteDatabase("$namespace.db")
        }
    }

    @Test fun processRestartDoesNotPromoteUnverifiedBytesToCompleted() {
        val db = openDatabase()
        try {
            val row = DownloadInfo().apply {
                id = 1
                file = target.path
                downloaded = 3
                total = 3
                status = Status.DOWNLOADING
            }
            db.insert(row)
            db.sanitizeOnFirstEntry()
            assertEquals(Status.QUEUED, db.get(row.id)?.status)
        } finally {
            db.close()
            context.deleteDatabase("$namespace.db")
        }
    }

    @Test fun incrementUsesThePathReturnedByCustomStorage() {
        val chosen = File(context.cacheDir, "$namespace-resolved")
        try {
            start {
                setDownloadConcurrentLimit(0)
                setStorageResolver(object : DefaultStorageResolver(context, context.cacheDir.path) {
                    override fun createFile(file: String, increment: Boolean): String {
                        return super.createFile(if (increment) chosen.path else file, false)
                    }
                })
            }
            val row = batch(request().apply { enqueueAction = EnqueueAction.INCREMENT_FILE_NAME }).single().first
            assertEquals(chosen.path, row.file)
            assertEquals(getUniqueId(row.url, chosen.path), row.id)
            assertTrue(chosen.exists())
        } finally {
            chosen.delete()
        }
    }

    @Test fun refreshedUrlIsStoredUnderTheReturnedId() {
        start { setDownloadConcurrentLimit(0) }
        batch(request())
        val refreshed = request("https://example.invalid/refreshed")
        fetch.enqueue(refreshed)
        val row = downloads().single()
        assertEquals(refreshed.id, row.id)
        assertEquals(refreshed.url, row.url)
        assertEquals(Status.QUEUED, row.status)
    }

    @Test @SdkSuppress(minSdkVersion = 29)
    fun contentUriHashChecksActualBytes() {
        val resolver = context.contentResolver
        val uri = requireNotNull(resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "$namespace.bin")
            put(MediaStore.MediaColumns.MIME_TYPE, "application/octet-stream")
        }))
        try {
            start(body(hash = getMd5String("OTHER".toByteArray()))) { enableHashCheck(true) }
            fetch.enqueue(Request("https://example.invalid/document", uri))
            val failed = finish()
            assertEquals(Status.FAILED, failed.status)
            assertEquals(Error.INVALID_CONTENT_HASH, failed.error)
            assertEquals(getMd5String(bytes), getMd5String(resolver.openInputStream(uri)!!.use { it.readBytes() }))
        } finally {
            resolver.delete(uri, null, null)
        }
    }

    @Test fun checksumRetryRequestsTheWholeFile() {
        val attempts = AtomicInteger()
        val ranges = java.util.concurrent.CopyOnWriteArrayList<String>()
        start(object : HttpUrlConnectionDownloader() {
            override fun execute(request: Downloader.ServerRequest, interruptMonitor: InterruptMonitor): Downloader.Response {
                val range = request.headers.getValue("Range")
                ranges.add(range)
                val data = if (attempts.incrementAndGet() == 1) "BAD".toByteArray() else bytes
                val accepted = range == "bytes=0-"
                return Downloader.Response(if (accepted) 200 else 416, accepted, data.size.toLong(),
                    data.inputStream(), request, if (accepted) getMd5String(bytes) else "", emptyMap(), true, null)
            }
        }) { enableHashCheck(true) }
        fetch.enqueue(request().apply { autoRetryMaxAttempts = 1 })
        assertEquals(Status.COMPLETED, finish().status)
        assertEquals(listOf("bytes=0-", "bytes=0-"), ranges)
        assertArrayEquals(bytes, target.readBytes())
    }

    private fun startInterruptedTransfer(): Request {
        val reading = CountDownLatch(1)
        val attempts = AtomicInteger()
        start(object : HttpUrlConnectionDownloader() {
            override fun execute(request: Downloader.ServerRequest, interruptMonitor: InterruptMonitor): Downloader.Response {
                val stream = if (attempts.incrementAndGet() == 1) object : ByteArrayInputStream(bytes) {
                    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                        reading.countDown()
                        while (!interruptMonitor.isInterrupted) Thread.sleep(5)
                        return -1
                    }
                } else bytes.inputStream()
                return Downloader.Response(200, true, bytes.size.toLong(), stream, request, "", emptyMap(), false, null)
            }
        })
        val request = request()
        fetch.enqueue(request)
        assertTrue(reading.await(10, TimeUnit.SECONDS))
        return request
    }

    @Test fun unfreezeRestartsAnInterruptedWorker() {
        startInterruptedTransfer()
        fetch.freeze()
        assertEquals(Status.QUEUED, downloads().single().status)
        fetch.unfreeze()
        assertEquals(Status.COMPLETED, finish().status)
    }

    @Test fun resettingRetryCountDuringTransferDoesNotStrandTheWorker() {
        val request = startInterruptedTransfer()
        fetch.resetAutoRetryAttempts(request.id, false)
        assertEquals(Status.COMPLETED, finish().status)
    }

    @Test fun changingExtrasDuringTransferPreservesTheUpdateAndCompletes() {
        val request = startInterruptedTransfer()
        fetch.replaceExtras(request.id, Extras(mapOf("kind" to "test")))
        val result = finish()
        assertEquals(Status.COMPLETED, result.status)
        assertEquals("test", result.extras.getString("kind", ""))
    }

    @Test fun awaitFinishIncludesEnqueueStillOnTheHandler() {
        val worker = HandlerThread("test-queue").apply { start() }
        val release = CountDownLatch(1)
        val finished = CountDownLatch(1)
        try {
            val handler = Handler(worker.looper)
            start { setBackgroundHandler(handler) }
            handler.post { release.await(5, TimeUnit.SECONDS) }
            fetch.enqueue(request())
            val waiter = thread {
                fetch.awaitFinishOrTimeout(10000)
                finished.countDown()
            }
            assertFalse(finished.await(200, TimeUnit.MILLISECONDS))
            release.countDown()
            assertTrue(finished.await(12, TimeUnit.SECONDS))
            waiter.join()
            assertEquals(Status.COMPLETED, downloads().single().status)
        } finally {
            release.countDown()
            if (::fetch.isInitialized) fetch.close()
            worker.quitSafely()
        }
    }

    private val payload = ByteArray(96 * 1024 + 37).also { java.util.Random(341).nextBytes(it) }

    private inner class RangeServer(
        val type: Downloader.FileDownloaderType = Downloader.FileDownloaderType.SEQUENTIAL,
        val remainingLength: Boolean = false
    ) : HttpUrlConnectionDownloader(type) {
        @Volatile var hold = true
        @Volatile var data = payload
        @Volatile var tag: String? = "\"v1\""
        val ranges = java.util.concurrent.CopyOnWriteArrayList<Pair<Int, Int>>()
        val validators = java.util.concurrent.CopyOnWriteArrayList<String>()
        var checksum = ""
        override fun getRequestBufferSize(request: Downloader.ServerRequest) = if (hold) 4096 else 32768
        override fun getRequestSupportedFileDownloaderTypes(request: Downloader.ServerRequest) = setOf(type)
        override fun execute(request: Downloader.ServerRequest, interruptMonitor: InterruptMonitor): Downloader.Response {
            val current = data
            val range = request.headers.getValue("Range").removePrefix("bytes=").split('-')
            val requested = range[0].toInt()
            val validator = request.headers["If-Range"]
            val partial = validator == null || validator == tag
            val start = if (partial) requested else 0
            val end = if (partial) range[1].toIntOrNull() ?: current.lastIndex else current.lastIndex
            ranges.add(request.segment to requested)
            validators.add(validator.orEmpty())
            val stall = hold
            val stream = object : ByteArrayInputStream(current, start, end - start + 1) {
                override fun available() = if (stall) 0 else super.available()
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    if (stall && pos > start) {
                        while (!interruptMonitor.isInterrupted) Thread.sleep(2)
                        return -1
                    }
                    return super.read(buffer, offset, if (stall) minOf(length, 4096) else length)
                }
            }
            val headers = tag?.let { mapOf("ETag" to listOf(it)) } ?: emptyMap()
            val length = if (remainingLength && partial) end - start + 1 else current.size
            return Downloader.Response(if (partial) 206 else 200, true, length.toLong(), stream, request,
                checksum, headers, true, null)
        }
    }

    private fun pauseAfterWrites(server: RangeServer, req: Request): Download {
        fetch.enqueue(req)
        val deadline = android.os.SystemClock.elapsedRealtime() + 10000
        while (downloads().single().downloaded == 0L && android.os.SystemClock.elapsedRealtime() < deadline) {
            Thread.sleep(10)
        }
        fetch.pause(req.id)
        val paused = downloads().single()
        assertEquals(Status.PAUSED, paused.status)
        assertTrue("Expected saved bytes, got ${paused.downloaded}", paused.downloaded in 1 until server.data.size.toLong())
        server.hold = false
        server.ranges.clear()
        server.validators.clear()
        return paused
    }

    private fun resumeAndCompare(server: RangeServer, id: Int, file: File = target) {
        fetch.resume(id)
        val result = finish()
        assertEquals(result.error.toString(), Status.COMPLETED, result.status)
        assertArrayEquals(server.data, file.readBytes())
    }

    @Test fun customFullLengthResponseResumesFromWrittenBytes() {
        val server = RangeServer()
        start(server) { setProgressReportingInterval(0) }
        val paused = pauseAfterWrites(server, request())
        resumeAndCompare(server, paused.id)
        assertEquals(listOf(1 to paused.downloaded.toInt()), server.ranges)
    }

    @Test fun customRemainingLengthResponseResumesFromWrittenBytes() {
        val server = RangeServer(remainingLength = true)
        start(server) { setProgressReportingInterval(0) }
        val paused = pauseAfterWrites(server, request())
        resumeAndCompare(server, paused.id)
        assertEquals(listOf(1 to paused.downloaded.toInt()), server.ranges)
    }

    @Test fun parallelPauseResumesDisjointSlicesByteForByte() {
        val server = RangeServer(Downloader.FileDownloaderType.PARALLEL)
        start(server)
        val paused = pauseAfterWrites(server, request())
        resumeAndCompare(server, paused.id)
        assertTrue(server.ranges.contains(2 to 4096))
    }

    @Test fun renewedUrlResumesUsingTheSavedValidator() {
        val server = RangeServer()
        start(server) { setProgressReportingInterval(0) }
        val paused = pauseAfterWrites(server, request())
        val renewed = request("https://example.invalid/a?token=fresh")
        fetch.enqueue(renewed)
        assertEquals(Status.COMPLETED, finish().status)
        assertEquals(listOf(1 to paused.downloaded.toInt()), server.ranges)
        assertEquals(listOf("\"v1\""), server.validators)
        assertArrayEquals(payload, target.readBytes())
    }

    @Test fun updateToChangedRepresentationReplacesSavedBytes() {
        val server = RangeServer()
        start(server) { setProgressReportingInterval(0) }
        val paused = pauseAfterWrites(server, request())
        server.data = payload.reversedArray()
        server.tag = "\"v2\""
        val changed = request("https://example.invalid/a?token=changed")
        fetch.updateRequest(paused.id, changed)
        resumeAndCompare(server, changed.id)
        assertEquals(listOf("\"v1\""), server.validators)
    }

    @Test fun changedUrlWithNoValidatorRestartsCleanly() {
        val server = RangeServer().apply { tag = null }
        start(server) { setProgressReportingInterval(0) }
        val paused = pauseAfterWrites(server, request())
        server.data = payload.reversedArray()
        val changed = request("https://example.invalid/a?token=fresh")
        fetch.updateRequest(paused.id, changed)
        resumeAndCompare(server, changed.id)
        assertEquals(listOf(1 to 0), server.ranges)
    }

    @Test fun deferredCustomDestinationPersistsAcrossPauseAndResume() {
        val server = RangeServer()
        val chosen = File(context.cacheDir, "$namespace-resolved")
        try {
            start(server) {
                setProgressReportingInterval(0)
                createDownloadFileOnEnqueue(false)
                setStorageResolver(object : DefaultStorageResolver(context, context.cacheDir.path) {
                    override fun createFile(file: String, increment: Boolean) = super.createFile(chosen.path, false)
                })
            }
            val paused = pauseAfterWrites(server, request())
            assertEquals(chosen.path, paused.file)
            assertFalse(target.exists())
            resumeAndCompare(server, paused.id, chosen)
            assertEquals(listOf(1 to paused.downloaded.toInt()), server.ranges)
        } finally { chosen.delete() }
    }

    @Test fun oldCustomWriterResumesAndReplacesOpaqueDestinationExactly() {
        val server = RangeServer().apply { checksum = getMd5String(payload) }
        val key = "private-$namespace"
        target.writeBytes(ByteArray(payload.size + 128))
        start(server) {
            enableHashCheck(true)
            setProgressReportingInterval(0)
            setStorageResolver(object : DefaultStorageResolver(context, context.cacheDir.path) {
                override fun fileExists(file: String) = file == key && target.exists()
                override fun deleteFile(file: String) = file == key && target.delete()
                override fun createFile(file: String, increment: Boolean): String {
                    require(file == key)
                    target.createNewFile()
                    return key
                }
                override fun getRequestOutputResourceWrapper(request: Downloader.ServerRequest): OutputResourceWrapper {
                    require(request.file == key)
                    val out = java.io.RandomAccessFile(target, "rw")
                    return object : OutputResourceWrapper() {
                        override fun write(byteArray: ByteArray, offSet: Int, length: Int) = out.write(byteArray, offSet, length)
                        override fun setWriteOffset(offset: Long) = out.seek(offset)
                        override fun flush() {}
                        override fun close() = out.close()
                    }
                }
            })
        }
        val paused = pauseAfterWrites(server, Request(request().url, key))
        resumeAndCompare(server, paused.id)
        assertEquals(listOf(1 to paused.downloaded.toInt()), server.ranges)
    }

    @Test fun truncatingDocumentProviderCanResumeAfterWritingBytes() {
        val server = RangeServer()
        val uri = android.net.Uri.parse("content://com.tonyodev.fetch2.test.write-mode/$namespace")
        target.writeBytes(ByteArray(payload.size + 128))
        start(server) { setProgressReportingInterval(0) }
        val paused = pauseAfterWrites(server, Request(request().url, uri))
        resumeAndCompare(server, paused.id)
        assertEquals(listOf(1 to paused.downloaded.toInt()), server.ranges)
    }

    @Test fun documentCanGainReadWriteAccessBetweenPauseAndResume() {
        val server = RangeServer()
        val uri = android.net.Uri.parse("content://com.tonyodev.fetch2.test.write-mode/$namespace")
        val permission = File(context.cacheDir, "$namespace.allow-rw")
        target.writeBytes(ByteArray(payload.size))
        try {
            start(server) { setProgressReportingInterval(0) }
            val paused = pauseAfterWrites(server, Request(request().url, uri))
            permission.createNewFile()
            resumeAndCompare(server, paused.id)
            assertEquals(listOf(1 to paused.downloaded.toInt()), server.ranges)
        } finally { permission.delete() }
    }

    @Test fun refreshedParallelUrlResumesThePriorSlices() {
        val server = RangeServer(Downloader.FileDownloaderType.PARALLEL)
        start(server)
        pauseAfterWrites(server, request())
        fetch.enqueue(request("https://example.invalid/a?token=renewed"))
        assertEquals(Status.COMPLETED, finish().status)
        assertTrue(server.ranges.contains(2 to 4096))
        assertArrayEquals(payload, target.readBytes())
    }

    @Test fun version341ParallelCheckpointResumesAcrossDifferentSliceBoundaries() {
        val server = RangeServer(Downloader.FileDownloaderType.PARALLEL).apply {
            data = ByteArray(16_777_225).also { java.util.Random(98).nextBytes(it) }
            hold = false
            tag = null
        }
        val req = request()
        val count = 6
        val oldWidth = kotlin.math.ceil(server.data.size.toFloat() / count).toLong()
        val newWidth = (server.data.size.toLong() + count - 1) / count
        assertNotEquals(oldWidth, newWidth)
        val saved = 8192
        java.io.RandomAccessFile(target, "rw").use { file ->
            file.setLength(server.data.size.toLong())
            for (part in 0 until count) {
                val start = oldWidth * part
                file.seek(start)
                file.write(server.data, start.toInt(), saved)
                writeLongToFile(com.tonyodev.fetch2.util.getDownloadedInfoFilePath(req.id, part + 1, context.cacheDir.path), saved.toLong())
            }
        }
        writeLongToFile(com.tonyodev.fetch2.util.getMetaFilePath(req.id, context.cacheDir.path), count.toLong())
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
            db.execSQL("""INSERT INTO requests VALUES (?, ?, ?, ?, 0, 0, '{}', ?, ?, ?, 0, 0, 0,
                NULL, 0, 0, 1, '{}', 0, 0)""", arrayOf<Any>(req.id, namespace, req.url, req.file,
                    count * saved, server.data.size, Status.PAUSED.value))
            db.version = 7
        }
        start(server) { setStorageResolver(DefaultStorageResolver(context, context.cacheDir.path)) }
        resumeAndCompare(server, req.id)
        assertTrue(server.ranges.contains(2 to saved))
        assertTrue(server.ranges.any { it.first == 7 && it.second >= oldWidth * 5 + saved - 10 })
    }
}
