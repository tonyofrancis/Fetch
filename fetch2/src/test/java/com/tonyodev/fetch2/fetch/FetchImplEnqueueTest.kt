package com.tonyodev.fetch2.fetch

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.tonyodev.fetch2.EnqueueAction
import com.tonyodev.fetch2.Error
import com.tonyodev.fetch2.FetchTestHarness
import com.tonyodev.fetch2.Request
import com.tonyodev.fetch2.database.DownloadInfo
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicReference

@RunWith(AndroidJUnit4::class)
class FetchImplEnqueueTest {

    private val harness = FetchTestHarness(configure = { enableAutoStart(false) })

    @After
    fun tearDown() = harness.close()

    @Test
    fun enqueueBatchReturnsInsertedDownloads() {
        val result = AtomicReference<List<Pair<DownloadInfo, Boolean>>>()
        val requests = listOf(
            Request("https://example.com/a", harness.file("a")),
            Request("https://example.com/b", harness.file("b"))
        )

        harness.fetch.enqueueBatch(requests, { result.set(it) }, null)

        harness.awaitMain(message = "batch result") { result.get() != null }
        assertEquals(2, result.get().size)
        assertEquals(listOf(true, true), result.get().map { it.second })
    }

    /** Regression: errors thrown while batch-enqueuing were logged and dropped, so callers waited forever. */
    @Test
    fun enqueueBatchReportsErrorsToTheCaller() {
        val path = harness.file("dup")
        val first = AtomicReference<List<Pair<DownloadInfo, Boolean>>>()
        harness.fetch.enqueueBatch(listOf(Request("https://example.com/one", path)), { first.set(it) }, null)
        harness.awaitMain(message = "first batch") { first.get() != null }

        val duplicate = Request("https://example.com/two", path).apply {
            enqueueAction = EnqueueAction.DO_NOT_ENQUEUE_IF_EXISTING
        }
        val success = AtomicReference<List<Pair<DownloadInfo, Boolean>>>()
        val error = AtomicReference<Error>()
        harness.fetch.enqueueBatch(listOf(duplicate), { success.set(it) }, { error.set(it) })

        harness.awaitMain(message = "batch error") { error.get() != null }
        assertEquals(Error.REQUEST_WITH_FILE_PATH_ALREADY_EXIST, error.get())
        assertNotNull(error.get().throwable)
        assertNull(success.get())
    }
}
