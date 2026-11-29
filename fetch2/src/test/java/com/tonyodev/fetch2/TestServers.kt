package com.tonyodev.fetch2

import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlin.random.Random

fun randomBytes(size: Int, seed: Int = 42): ByteArray = Random(seed).nextBytes(size)

fun md5Base64(bytes: ByteArray): String = Base64.getEncoder().encodeToString(MessageDigest.getInstance("MD5").digest(bytes))

/**
 * Serves [content]. When [supportsRanges] is true it answers "Range: bytes=a-b" with a correct 206;
 * otherwise it always sends the whole body with 200, like many simple servers and CDNs.
 * [throttleBytesPerSecond] slows the body so tests can act while a download is in flight.
 * [content] can be swapped mid-test to simulate the remote file changing.
 * [contentMd5] adds a Content-MD5 header to full responses. [chunked] sends 200 bodies without a length.
 */
class ContentDispatcher(
    @Volatile var content: ByteArray,
    private val supportsRanges: Boolean,
    private val throttleBytesPerSecond: Long = 0,
    @Volatile var contentMd5: String? = null,
    private val chunked: Boolean = false
) : Dispatcher() {

    override fun dispatch(request: RecordedRequest): MockResponse {
        val content = this.content
        val range = request.getHeader("Range")
        val response = if (supportsRanges && range != null && range.startsWith("bytes=")) {
            val (startText, endText) = range.removePrefix("bytes=").split("-", limit = 2)
            val start = startText.toLong()
            // HTTP ranges are inclusive. Clamp like real servers do.
            val endInclusive = if (endText.isBlank()) content.size - 1L else minOf(endText.toLong(), content.size - 1L)
            if (start >= content.size) {
                MockResponse().setResponseCode(416).setHeader("Content-Range", "bytes */${content.size}")
            } else {
                MockResponse().setResponseCode(206)
                    .setHeader("Accept-Ranges", "bytes")
                    .setHeader("Content-Range", "bytes $start-$endInclusive/${content.size}")
                    .setBody(Buffer().write(content, start.toInt(), (endInclusive - start + 1).toInt()))
                    .also { if (start == 0L && endInclusive == content.size - 1L) contentMd5?.let { md5 -> it.setHeader("Content-MD5", md5) } }
            }
        } else if (chunked) {
            MockResponse().setResponseCode(200).setChunkedBody(Buffer().write(content), 1024)
        } else {
            MockResponse().setResponseCode(200).setBody(Buffer().write(content))
                .also { contentMd5?.let { md5 -> it.setHeader("Content-MD5", md5) } }
        }
        if (request.method == "HEAD") response.setBody(Buffer())
        if (throttleBytesPerSecond > 0) response.throttleBody(throttleBytesPerSecond / 10, 100, TimeUnit.MILLISECONDS)
        return response
    }
}
