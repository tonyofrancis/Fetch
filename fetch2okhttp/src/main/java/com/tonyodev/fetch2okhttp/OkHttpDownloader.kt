package com.tonyodev.fetch2okhttp

import android.util.Log
import com.tonyodev.fetch2core.*
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.InputStream
import java.net.HttpURLConnection
import java.util.Collections
import java.util.concurrent.TimeUnit

/**
 * This downloader uses a OkHttpClient to perform http requests.
 * You can also pass in your custom okHttpClient for this downloader to use.
 * @see {@link com.tonyodev.fetch2core.Downloader}
 * */
open class OkHttpDownloader @JvmOverloads constructor(
        /** OkHttpClient */
        okHttpClient: OkHttpClient? = null,
        /** The file downloader type used to download a request.
         * The SEQUENTIAL type downloads bytes in sequence.
         * The PARALLEL type downloads bytes in parallel.
         * */
        private val fileDownloaderType: Downloader.FileDownloaderType = Downloader.FileDownloaderType.SEQUENTIAL)
    : Downloader<OkHttpClient, Request> {

    constructor(fileDownloaderType: Downloader.FileDownloaderType) : this(null, fileDownloaderType)

    private val connections: MutableMap<Downloader.Response, Response> = Collections.synchronizedMap(HashMap<Downloader.Response, Response>())

    @Volatile
    var client: OkHttpClient = okHttpClient ?: OkHttpClient.Builder()
            .readTimeout(20_000L, TimeUnit.MILLISECONDS)
            .connectTimeout(15_000L, TimeUnit.MILLISECONDS)
            .cache(null)
            .followRedirects(true)
            .followSslRedirects(true)
            .retryOnConnectionFailure(false)
            .cookieJar(getDefaultCookieJar())
            .build()

    override fun onPreClientExecute(client: OkHttpClient, request: Downloader.ServerRequest): Request {
        val targetUrl = if (request.redirected && request.redirectUrl.isNotEmpty()) {
            request.redirectUrl
        } else {
            request.url
        }
        val okHttpRequestBuilder = Request.Builder()
                .url(targetUrl)
                .method(request.requestMethod, null)
        request.headers.entries.forEach {
            okHttpRequestBuilder.addHeader(it.key, it.value)
        }
        return okHttpRequestBuilder.build()
    }

    private fun getRedirectedServerRequest(oldRequest: Downloader.ServerRequest, redirectUrl: String): Downloader.ServerRequest {
        // The new request must go to the redirect target. Keeping the old url re-requested the same
        // address, got the same redirect, and failed.
        return Downloader.ServerRequest(
                id = oldRequest.id,
                url = redirectUrl,
                headers = oldRequest.headers,
                file = oldRequest.file,
                fileUri = oldRequest.fileUri,
                tag = oldRequest.tag,
                identifier = oldRequest.identifier,
                requestMethod = oldRequest.requestMethod,
                extras = oldRequest.extras,
                redirected = true,
                redirectUrl = redirectUrl,
                segment = oldRequest.segment)
    }

    override fun execute(request: Downloader.ServerRequest, interruptMonitor: InterruptMonitor): Downloader.Response? {
        var okHttpRequest = onPreClientExecute(client, request)
        if (okHttpRequest.header("Referer") == null) {
            val referer = getRefererFromUrl(request.url)
            okHttpRequest = okHttpRequest.newBuilder()
                    .addHeader("Referer", referer)
                    .build()
        }
        var okHttpResponse = client.newCall(okHttpRequest).execute()
        try {
            var responseHeaders = okHttpResponse.headers.toMultimap()
            var code = okHttpResponse.code
            // OkHttp follows redirects itself. This extra hop is only for one it declined, and never for a
            // client built with followRedirects(false), whose redirects used to be followed here anyway.
            if (client.followRedirects && (code == HttpURLConnection.HTTP_MOVED_TEMP
                            || code == HttpURLConnection.HTTP_MOVED_PERM
                            || code == HttpURLConnection.HTTP_SEE_OTHER) && getHeaderValue(responseHeaders, "Location") != null) {
                val location = getHeaderValue(responseHeaders, "Location") ?: ""
                // Location may be relative; resolve it against the url that produced the redirect.
                val redirectUrl = okHttpResponse.request.url.resolve(location)?.toString() ?: location
                okHttpRequest = onPreClientExecute(client, getRedirectedServerRequest(request, redirectUrl))
                if (okHttpRequest.header("Referer") == null) {
                    val referer = getRefererFromUrl(request.url)
                    okHttpRequest = okHttpRequest.newBuilder()
                            .addHeader("Referer", referer)
                            .build()
                }
                try {
                    okHttpResponse.close()
                } catch (e: Exception) {
                    Log.d("OkHttpDownloader", "Failed closing redirect response: ${e.message}")
                }
                okHttpResponse = client.newCall(okHttpRequest).execute()
                responseHeaders = okHttpResponse.headers.toMultimap()
                code = okHttpResponse.code
            }

            val success = okHttpResponse.isSuccessful
            val contentLength = getContentLengthFromHeader(responseHeaders, -1L)
            val byteStream: InputStream? = okHttpResponse.body?.byteStream()
            val errorResponseString: String? = if (!success) {
                copyStreamToString(byteStream, false)
            } else {
                null
            }

            val hash = getContentHash(responseHeaders.toMutableMap())

            val acceptsRanges = acceptRanges(code, responseHeaders)

            onServerResponse(request, Downloader.Response(
                    code = code,
                    isSuccessful = success,
                    contentLength = contentLength,
                    byteStream = null,
                    request = request,
                    hash = hash,
                    responseHeaders = responseHeaders,
                    acceptsRanges = acceptsRanges,
                    errorResponse = errorResponseString))

            val response = Downloader.Response(
                    code = code,
                    isSuccessful = success,
                    contentLength = contentLength,
                    byteStream = byteStream,
                    request = request,
                    hash = hash,
                    responseHeaders = responseHeaders,
                    acceptsRanges = acceptsRanges,
                    errorResponse = errorResponseString)

            connections[response] = okHttpResponse
            return response
        } catch (e: Exception) {
            // Without this a failure after the call (reading the error body, a listener) leaked the response.
            closeResponse(okHttpResponse)
            throw e
        }
    }

    override fun getContentHash(responseHeaders: MutableMap<String, List<String>>): String {
        return getHeaderValue(responseHeaders, "Content-MD5") ?: ""
    }

    override fun disconnect(response: Downloader.Response) {
        val okHttpResponse = connections.remove(response)
        if (okHttpResponse != null) {
            closeResponse(okHttpResponse)
        }
    }

    override fun close() {
        synchronized(connections) {
            connections.entries.forEach {
                closeResponse(it.value)
            }
            connections.clear()
        }
    }

    private fun closeResponse(response: Response?) {
        try {
            response?.close()
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    override fun getFileSlicingCount(request: Downloader.ServerRequest, contentLength: Long): Int? {
        return null
    }

    override fun getRequestFileDownloaderType(request: Downloader.ServerRequest, supportedFileDownloaderTypes: Set<Downloader.FileDownloaderType>): Downloader.FileDownloaderType {
        return fileDownloaderType
    }

    override fun verifyContentHash(request: Downloader.ServerRequest, hash: String): Boolean {
        return contentHashMatchesFile(request.file, hash)
    }

    override fun onServerResponse(request: Downloader.ServerRequest, response: Downloader.Response) {

    }

    override fun getHeadRequestMethodSupported(request: Downloader.ServerRequest): Boolean {
        return false
    }

    override fun getRequestBufferSize(request: Downloader.ServerRequest): Int {
        return DEFAULT_BUFFER_SIZE
    }

    override fun getRequestContentLength(request: Downloader.ServerRequest): Long {
        return getRequestContentLength(request, this)
    }

    override fun getRequestSupportedFileDownloaderTypes(request: Downloader.ServerRequest): Set<Downloader.FileDownloaderType> {
        if (fileDownloaderType == Downloader.FileDownloaderType.SEQUENTIAL) {
            return mutableSetOf(fileDownloaderType)
        }
        // No probe request. The old probe was a full GET whose result getRequestFileDownloaderType ignored,
        // so every parallel download fetched the body extra times. The parallel downloader works out range
        // support from its own opening request and falls back to one slice.
        return mutableSetOf(fileDownloaderType)
    }

}