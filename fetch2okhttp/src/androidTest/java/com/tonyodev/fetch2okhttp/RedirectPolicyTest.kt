package com.tonyodev.fetch2okhttp

import android.net.Uri
import com.tonyodev.fetch2core.*
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test

class RedirectPolicyTest {
    @Test fun downloaderReturnsTheRedirectLeftByTheConfiguredClient() {
        var calls = 0
        val client = OkHttpClient.Builder().followSslRedirects(false).addInterceptor { chain ->
            calls++
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(302).message("Moved").header("Location", "http://example.invalid/next")
                .body("".toResponseBody()).build()
        }.build()
        val downloader = OkHttpDownloader(client)
        val request = Downloader.ServerRequest(1, "https://example.invalid/file", emptyMap(), "",
            Uri.EMPTY, null, 0, "GET", Extras.emptyExtras, false, "", 1)
        val response = downloader.execute(request, getSimpleInterruptMonitor())!!
        try {
            assertEquals(302, response.code)
            assertEquals(1, calls)
        } finally {
            downloader.disconnect(response)
        }
    }
}
