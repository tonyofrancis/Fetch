package com.tonyodev.fetch2okhttp

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.tonyodev.fetch2core.Downloader
import com.tonyodev.fetch2core.Extras
import com.tonyodev.fetch2core.InterruptMonitor
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class OkHttpDownloaderTest {

    private val server = MockWebServer()

    @After
    fun tearDown() = server.shutdown()

    private fun request(url: String) = Downloader.ServerRequest(
        id = 1, url = url, headers = mapOf("Range" to "bytes=0-"), file = "/tmp/x", fileUri = android.net.Uri.EMPTY,
        tag = null, identifier = 0, requestMethod = "GET", extras = Extras.emptyExtras,
        redirected = false, redirectUrl = "", segment = 1)

    private val neverInterrupted = object : InterruptMonitor {
        override val isInterrupted: Boolean = false
    }

    @Test
    fun redirectFollowsTheLocationHeader() {
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "/moved/file.bin"))
        server.enqueue(MockResponse().setResponseCode(200).setBody("hello"))
        server.start()
        val downloader = OkHttpDownloader(Downloader.FileDownloaderType.SEQUENTIAL)

        val response = downloader.execute(request(server.url("/original").toString()), neverInterrupted)!!

        assertTrue(response.isSuccessful)
        assertEquals("hello", response.byteStream!!.bufferedReader().readText())
        assertEquals("/original", server.takeRequest().path)
        assertEquals("/moved/file.bin", server.takeRequest().path)
        downloader.disconnect(response)
    }

    /** Regression: a client built with followRedirects(false) had its redirects followed by the downloader. */
    @Test
    fun redirectIsNotFollowedWhenTheClientDisablesRedirects() {
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "/moved/file.bin"))
        server.start()
        val client = OkHttpClient.Builder().followRedirects(false).build()
        val downloader = OkHttpDownloader(client, Downloader.FileDownloaderType.SEQUENTIAL)

        val response = downloader.execute(request(server.url("/original").toString()), neverInterrupted)!!

        assertEquals(302, response.code)
        assertEquals(false, response.isSuccessful)
        assertEquals(1, server.requestCount)
        downloader.disconnect(response)
    }

    @Test
    fun rangeIsOnlyTrustedWhenTheServerSupportsIt() {
        server.enqueue(MockResponse().setResponseCode(200).setBody("abc"))
        server.start()
        val downloader = OkHttpDownloader(Downloader.FileDownloaderType.SEQUENTIAL)

        val response = downloader.execute(request(server.url("/plain").toString()), neverInterrupted)!!

        assertEquals(false, response.acceptsRanges)
        downloader.disconnect(response)
    }
}
