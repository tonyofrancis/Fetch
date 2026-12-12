package com.tonyodev.fetch2

import com.tonyodev.fetch2core.*
import java.io.InputStream
import java.net.CookieHandler
import java.net.HttpURLConnection
import java.net.URL
import java.util.Collections
import kotlin.collections.HashMap

/**
 * The default Downloader used by Fetch for downloading requests.
 * This downloader uses a HttpUrlConnection to perform http requests
 * @see {@link com.tonyodev.fetch2core.Downloader}
 * */
private const val MAX_REDIRECTS = 20

open class HttpUrlConnectionDownloader @JvmOverloads constructor(
        /**
         * HttpUrlConnectionPreferences to set preference settings for the
         * HttpUrlConnectionDownloader HttpUrlConnection client.
         * @see com.tonyodev.fetch2.HttpUrlConnectionDownloader.HttpUrlConnectionPreferences
         * */
        httpUrlConnectionPreferences: HttpUrlConnectionPreferences? = null,
        /** The file downloader type used to download a request.
         * The SEQUENTIAL type downloads bytes in sequence.
         * The PARALLEL type downloads bytes in parallel.
         * */
        private val fileDownloaderType: Downloader.FileDownloaderType = Downloader.FileDownloaderType.SEQUENTIAL) : Downloader<HttpURLConnection, Void> {

    constructor(fileDownloaderType: Downloader.FileDownloaderType) : this(null, fileDownloaderType)

    private val connectionPrefs = httpUrlConnectionPreferences ?: HttpUrlConnectionPreferences()
    private val connections: MutableMap<Downloader.Response, HttpURLConnection> = Collections.synchronizedMap(HashMap<Downloader.Response, HttpURLConnection>())
    private val cookieManager = getDefaultCookieManager()

    override fun onPreClientExecute(client: HttpURLConnection, request: Downloader.ServerRequest): Void? {
        client.requestMethod = request.requestMethod
        client.readTimeout = connectionPrefs.readTimeout
        client.connectTimeout = connectionPrefs.connectTimeout
        client.useCaches = connectionPrefs.usesCache
        client.defaultUseCaches = connectionPrefs.usesDefaultCache
        client.instanceFollowRedirects = connectionPrefs.followsRedirect
        client.doInput = true
        request.headers.entries.forEach {
            client.addRequestProperty(it.key, it.value)
        }
        return null
    }

    private fun getCleanedHeaders(responseHeaders: MutableMap<String?, List<String>?>): MutableMap<String, List<String>> {
        val headers = mutableMapOf<String, List<String>>()
        for (responseHeader in responseHeaders) {
            val key = responseHeader.key
            if (key != null) {
                headers[key] = responseHeader.value ?: emptyList()
            }
        }
        return headers
    }

    override fun execute(request: Downloader.ServerRequest, interruptMonitor: InterruptMonitor): Downloader.Response? {
        // CookieHandler is process wide. Replacing it on every request wiped out the app's own cookie handler,
        // so only install Fetch's when the app hasn't set one.
        if (CookieHandler.getDefault() == null) {
            CookieHandler.setDefault(cookieManager)
        }
        var httpUrl = URL(request.url)
        var client = httpUrl.openConnection() as HttpURLConnection
        try {
            val originalUrl = httpUrl
            onPreClientExecute(client, request)
            prepareClient(client, request)
            client.connect()
            var responseHeaders = getCleanedHeaders(client.headerFields)
            var code = client.responseCode
            var redirectCount = 0
            // Every redirect is followed here, not by HttpURLConnection, which doesn't follow redirects that
            // change protocol (http <-> https). Doing them all in one place also means followsRedirect = false
            // is honoured (this loop used to follow redirects anyway) and credentials stay with their host.
            while (connectionPrefs.followsRedirect && redirectCount < MAX_REDIRECTS && isRedirect(code)) {
                val location = getHeaderValue(responseHeaders, "Location") ?: break
                redirectCount += 1
                disconnectClient(client)
                // Resolve against the current url: a relative Location made URL(...) throw.
                httpUrl = URL(httpUrl, location)
                client = httpUrl.openConnection() as HttpURLConnection
                // The Authorization header belongs to the origin the app addressed (scheme, host and port).
                // Sending it elsewhere leaks it (in clear text on an https to http redirect), and signed
                // storage urls reject a request that carries two kinds of credentials.
                val redirectRequest = if (isSameOrigin(httpUrl, originalUrl)) {
                    request
                } else {
                    getRequestWithoutAuthorization(request)
                }
                onPreClientExecute(client, redirectRequest)
                prepareClient(client, request)
                client.connect()
                responseHeaders = getCleanedHeaders(client.headerFields)
                code = client.responseCode
            }
            var success = false
            var contentLength = -1L
            var byteStream: InputStream? = null
            var errorResponseString: String? = null
            var hash = ""
            if (isResponseOk(code)) {
                success = true
                contentLength = getContentLengthFromHeader(responseHeaders, contentLength)
                byteStream = client.inputStream
                hash = getContentHash(responseHeaders)
            } else {
                errorResponseString = copyStreamToString(client.errorStream, false)
            }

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

            connections[response] = client
            return response
        } catch (e: Exception) {
            disconnectClient(client)
            throw e
        }
    }

    private fun prepareClient(client: HttpURLConnection, request: Downloader.ServerRequest) {
        client.instanceFollowRedirects = false
        if (client.getRequestProperty("Referer") == null) {
            val referer = getRefererFromUrl(request.url)
            client.addRequestProperty("Referer", referer)
        }
        if (client.getRequestProperty("Accept-Encoding") == null) {
            // Android's HttpURLConnection asks for gzip by default and then hides Content-Length. A compressed
            // response has no usable size, and byte ranges would count compressed bytes, which breaks resume
            // and parallel slices. Downloads need the bytes as stored.
            client.setRequestProperty("Accept-Encoding", "identity")
        }
    }

    private fun isSameOrigin(first: URL, second: URL): Boolean {
        val firstPort = if (first.port == -1) first.defaultPort else first.port
        val secondPort = if (second.port == -1) second.defaultPort else second.port
        return first.protocol.equals(second.protocol, ignoreCase = true)
                && first.host.equals(second.host, ignoreCase = true)
                && firstPort == secondPort
    }

    private fun getRequestWithoutAuthorization(request: Downloader.ServerRequest): Downloader.ServerRequest {
        return Downloader.ServerRequest(
                id = request.id,
                url = request.url,
                headers = request.headers.filterKeys { !it.equals("Authorization", ignoreCase = true) },
                file = request.file,
                fileUri = request.fileUri,
                tag = request.tag,
                identifier = request.identifier,
                requestMethod = request.requestMethod,
                extras = request.extras,
                redirected = request.redirected,
                redirectUrl = request.redirectUrl,
                segment = request.segment)
    }

    private fun isRedirect(code: Int): Boolean {
        return code == HttpURLConnection.HTTP_MOVED_TEMP || code == HttpURLConnection.HTTP_MOVED_PERM
                || code == HttpURLConnection.HTTP_SEE_OTHER || code == 307 || code == 308
    }

    private fun isResponseOk(responseCode: Int): Boolean {
        return responseCode in 200..299
    }

    override fun disconnect(response: Downloader.Response) {
        val client = connections.remove(response)
        if (client != null) {
            disconnectClient(client)
        }
    }

    override fun getContentHash(responseHeaders: MutableMap<String, List<String>>): String {
        return getHeaderValue(responseHeaders, "Content-MD5") ?: ""
    }

    override fun close() {
        synchronized(connections) {
            connections.entries.forEach {
                disconnectClient(it.value)
            }
            connections.clear()
        }
    }

    private fun disconnectClient(client: HttpURLConnection?) {
        try {
            client?.disconnect()
        } catch (_: Exception) {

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

    /**
     * Use this class to set preference settings for the
     * HttpUrlConnectionDownloader HttpUrlConnection client.
     * */
    open class HttpUrlConnectionPreferences {
        var readTimeout = 20_000
        var connectTimeout = 15_000
        var usesCache = false
        var usesDefaultCache = false
        var followsRedirect = true
    }


}
