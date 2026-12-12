package com.tonyodev.fetch2fileserver.provider

import android.os.Handler
import com.tonyodev.fetch2core.*
import com.tonyodev.fetch2core.server.FileRequest
import com.tonyodev.fetch2core.server.FileResponse
import com.tonyodev.fetch2core.server.FileResponse.CREATOR.CLOSE_CONNECTION
import com.tonyodev.fetch2core.server.FileResponse.CREATOR.OPEN_CONNECTION
import com.tonyodev.fetch2core.server.FileResourceTransporter
import com.tonyodev.fetch2core.server.FetchFileResourceTransporter
import com.tonyodev.fetch2fileserver.FileResolver
import java.net.HttpURLConnection
import java.net.Socket
import java.util.*


class FetchFileResourceProvider(private val client: Socket,
                                private val fileResourceProviderDelegate: FileResourceProviderDelegate,
                                private val logger: FetchLogger,
                                private val ioHandler: Handler,
                                private val progressReportingInMillis: Long,
                                private val persistentTimeoutInMillis: Long,
                                private val fileResolver: FileResolver) : FileResourceProvider {

    override val id = UUID.randomUUID().toString()
    private val lock = Any()
    private val transporter: FileResourceTransporter = FetchFileResourceTransporter(client)
    @Volatile
    private var interrupted: Boolean = false
    private var inputResourceWrapper: InputResourceWrapper? = null
    private var clientRequest: FileRequest? = null
    private var persistConnection = true
    private val persistentRunnable = Runnable {
        interrupt()
    }
    private val sessionId = UUID.randomUUID().toString()
    @Volatile
    private var fileResource: FileResource? = null
    /** True once any response frame went out for the current request. Nothing else may follow it. */
    @Volatile
    private var responseSent = false
    /** True while file or catalog bytes are being streamed. */
    @Volatile
    private var transferring = false
    @Volatile
    private var finishRequested = false

    override fun execute() {
        Thread {
            try {
                // A blocked read only ends when the socket times out or is closed. The old timeout runnable
                // just set a flag, so idle or vanished clients held the thread (and the server) forever.
                client.soTimeout = persistentTimeoutInMillis.coerceIn(1L, Int.MAX_VALUE.toLong()).toInt()
                while (persistConnection && !interrupted && !finishRequested) {
                    responseSent = false
                    ioHandler.postDelayed(persistentRunnable, persistentTimeoutInMillis)
                    clientRequest = getFileResourceClientRequest()
                    ioHandler.removeCallbacks(persistentRunnable)
                    val request = clientRequest
                    if (request != null && !interrupted) {
                        persistConnection = request.persistConnection && !finishRequested
                        if (!interrupted && fileResourceProviderDelegate.acceptAuthorization(sessionId, request.authorization, request)) {
                            logger.d("FetchFileServerProvider - ClientRequestAccepted - ${request.toJsonString}")
                            logger.d("FetchFileServerProvider - Client Connected - $client")
                            fileResourceProviderDelegate.onClientConnected(sessionId, request)
                            if (request.extras.isNotEmpty()) {
                                fileResourceProviderDelegate.onClientDidProvideExtras(sessionId, request.extras, request)
                            }
                            when (request.type) {
                                FileRequest.TYPE_PING -> {
                                    if (!interrupted) {
                                        sendPingResponse()
                                    }
                                }
                                FileRequest.TYPE_CATALOG -> {
                                    if (!interrupted) {
                                        transferring = true
                                        val catalog = fileResourceProviderDelegate.getCatalog(request.page, request.size)
                                        val data = catalog.toByteArray(Charsets.UTF_8)
                                        if (!interrupted) {
                                            // Clamp the requested range to the data, so a bad range can't index past it.
                                            val safeStart = request.rangeStart.coerceIn(0L, data.size.toLong())
                                            val safeEnd = (if (request.rangeEnd == -1L) data.size.toLong() else request.rangeEnd)
                                                    .coerceIn(safeStart, data.size.toLong())
                                            val contentLength = safeEnd - safeStart
                                            sendCatalogResponse(contentLength, getMd5String(data))
                                            transporter.sendRawBytes(data, safeStart.toInt(), contentLength.toInt())
                                        }
                                        transferring = false
                                    }
                                }
                                FileRequest.TYPE_FILE -> {
                                    val fileResource = fileResourceProviderDelegate.getFileResource(request.fileResourceId)
                                    if (!interrupted) {
                                        if (fileResource != null) {
                                            this.fileResource = fileResource
                                            // Ranges are clamped to the resource so a bad request can't produce a negative
                                            // length or read past the end. rangeEnd stays exclusive.
                                            val totalLength: Long
                                            inputResourceWrapper = fileResourceProviderDelegate.getFileInputResourceWrapper(sessionId, request, fileResource, request.rangeStart)
                                            if (inputResourceWrapper == null) {
                                                if (fileResource.id == FileRequest.CATALOG_ID) {
                                                    val catalog = fileResource.extras.getString("data", "{}").toByteArray(Charsets.UTF_8)
                                                    totalLength = catalog.size.toLong()
                                                    val safeStart = request.rangeStart.coerceIn(0L, totalLength)
                                                    val safeEnd = (if (request.rangeEnd == -1L) totalLength else request.rangeEnd)
                                                            .coerceIn(safeStart, totalLength)
                                                    fileResource.length = safeEnd
                                                    fileResource.md5 = getMd5String(catalog)
                                                    val clampedRequest = request.copy(rangeStart = safeStart, rangeEnd = safeEnd)
                                                    inputResourceWrapper = fileResolver.getCatalogInputWrapper(catalog, clampedRequest, fileResource)
                                                } else {
                                                    totalLength = fileResource.length
                                                    val safeStart = request.rangeStart.coerceIn(0L, maxOf(0L, totalLength))
                                                    inputResourceWrapper = fileResolver.getInputWrapper(fileResource)
                                                    inputResourceWrapper?.setReadOffset(safeStart)
                                                }
                                            } else {
                                                totalLength = fileResource.length
                                            }
                                            if (!interrupted) {
                                                transferring = true
                                                var reportingStopTime: Long
                                                val byteArray = ByteArray(FileResourceTransporter.BUFFER_SIZE)
                                                val safeStart = request.rangeStart.coerceIn(0L, maxOf(0L, totalLength))
                                                val safeEnd = (if (request.rangeEnd == -1L) totalLength else request.rangeEnd)
                                                        .coerceIn(safeStart, maxOf(safeStart, totalLength))
                                                val contentLength = safeEnd - safeStart
                                                var remainderBytes = contentLength
                                                sendFileResourceResponse(contentLength, fileResource.md5)
                                                var reportingStartTime = System.nanoTime()
                                                var read = inputResourceWrapper?.read(byteArray)
                                                        ?: -1
                                                var streamBytes: Int
                                                fileResourceProviderDelegate.onStarted(sessionId, request, fileResource)
                                                while (remainderBytes > 0L && read != -1 && !interrupted) {
                                                    streamBytes = if (read <= remainderBytes) {
                                                        read
                                                    } else {
                                                        read = -1
                                                        remainderBytes.toInt()
                                                    }
                                                    transporter.sendRawBytes(byteArray, 0, streamBytes)
                                                    // Counted for the final, truncated chunk too, or a range ending mid-buffer
                                                    // never reached 0 and never reported onComplete.
                                                    remainderBytes -= streamBytes
                                                    if (read != -1) {
                                                        reportingStopTime = System.nanoTime()
                                                        val hasReportingTimeElapsed = hasIntervalTimeElapsed(reportingStartTime,
                                                                reportingStopTime, progressReportingInMillis)
                                                        if (hasReportingTimeElapsed && !interrupted) {
                                                            val progress = calculateProgress(contentLength - remainderBytes, contentLength)
                                                            fileResourceProviderDelegate.onProgress(sessionId, request, fileResource, progress)
                                                            reportingStartTime = System.nanoTime()
                                                        }
                                                        read = inputResourceWrapper?.read(byteArray) ?: -1
                                                    }
                                                }
                                                if (remainderBytes == 0L && !interrupted) {
                                                    fileResourceProviderDelegate.onProgress(sessionId, request, fileResource, 100)
                                                    fileResourceProviderDelegate.onComplete(sessionId, request, fileResource)
                                                }
                                                transferring = false
                                            }
                                            cleanFileStreams()
                                        } else {
                                            sendInvalidResponse(HttpURLConnection.HTTP_NO_CONTENT)
                                        }
                                    }
                                }
                                FileRequest.TYPE_INVALID -> {

                                }
                                else -> {
                                    if (!interrupted) {
                                        fileResourceProviderDelegate.onCustomRequest(sessionId, request, transporter, interruptMonitor)
                                    }
                                }
                            }
                            logger.d("FetchFileServerProvider - Client Disconnected - $client")
                            fileResourceProviderDelegate.onClientDisconnected(sessionId, request)
                        } else if (!interrupted) {
                            logger.d("FetchFileServerProvider - ClientRequestRejected - ${request.toJsonString}")
                            sendInvalidResponse(HttpURLConnection.HTTP_FORBIDDEN)
                        }
                    } else if (!interrupted) {
                        sendInvalidResponse(HttpURLConnection.HTTP_BAD_REQUEST)
                    }
                    clientRequest = null
                    this.fileResource = null
                }
            } catch (e: Exception) {
                logger.e("FetchFileServerProvider - ${e.message}")
                try {
                    sendInvalidResponse(HttpURLConnection.HTTP_INTERNAL_ERROR)
                } catch (e: Exception) {
                    logger.e("FetchFileServerProvider - ${e.message}")
                }
                val fileResource = this.fileResource
                val request = this.clientRequest
                if (fileResource != null && request != null) {
                    fileResourceProviderDelegate.onError(sessionId, request, fileResource, e)
                }
            } finally {
                // No closing frame here. If a file or catalog was being streamed, a JSON error frame would be
                // read by the client as file bytes and corrupt the download. Closing the socket is the signal.
                transferring = false
                ioHandler.removeCallbacks(persistentRunnable)
                transporter.close()
                cleanFileStreams()
                this.fileResource = null
                this.persistConnection = false
                this.clientRequest = null
                fileResourceProviderDelegate.onFinished(id)
            }
        }.start()
    }

    private fun cleanFileStreams() {
        try {
            inputResourceWrapper?.close()
        } catch (e: Exception) {
            logger.e("FetchFileServerProvider - ${e.message}")
        }
        inputResourceWrapper = null
    }

    private val interruptMonitor = object : InterruptMonitor {
        override val isInterrupted: Boolean
            get() {
                return interrupted
            }
    }

    private fun getFileResourceClientRequest(): FileRequest? {
        while (!interrupted) {
            val request = transporter.receiveFileRequest()
            if (request != null) {
                return request
            }
        }
        return null
    }

    private fun sendResponse(response: FileResponse) {
        responseSent = true
        transporter.sendFileResponse(response)
    }

    private fun sendPingResponse() {
        val response = FileResponse(status = HttpURLConnection.HTTP_OK,
                type = FileRequest.TYPE_PING,
                connection = OPEN_CONNECTION,
                date = Date().time,
                contentLength = 0,
                sessionId = sessionId)
        sendResponse(response)
    }

    /** Sends an error frame only if nothing has been sent for this request, then ends the connection. */
    private fun sendInvalidResponse(status: Int) {
        if (!responseSent && !transporter.isClosed) {
            val response = FileResponse(status = status,
                    type = FileRequest.TYPE_INVALID,
                    connection = CLOSE_CONNECTION,
                    date = Date().time,
                    contentLength = 0,
                    sessionId = sessionId)
            sendResponse(response)
        }
        interrupted = true
    }

    private fun sendCatalogResponse(contentLength: Long, md5: String) {
        val response = FileResponse(status = HttpURLConnection.HTTP_OK,
                type = FileRequest.TYPE_CATALOG,
                connection = OPEN_CONNECTION,
                date = Date().time,
                contentLength = contentLength,
                md5 = md5,
                sessionId = sessionId)
        sendResponse(response)
    }

    private fun sendFileResourceResponse(contentLength: Long, md5: String) {
        val response = FileResponse(status = HttpURLConnection.HTTP_PARTIAL,
                type = FileRequest.TYPE_FILE,
                connection = OPEN_CONNECTION,
                date = Date().time,
                contentLength = contentLength,
                md5 = md5,
                sessionId = sessionId)
        sendResponse(response)
    }

    override fun interrupt() {
        synchronized(lock) {
            interrupted = true
        }
        // Closing the socket is what actually unblocks a thread waiting on read or write.
        transporter.close()
    }

    override fun finishAndClose() {
        synchronized(lock) {
            finishRequested = true
            persistConnection = false
        }
        if (!transferring) {
            interrupt()
        }
    }

    override fun isServingFileResource(fileResource: FileResource): Boolean {
        // By id, like the database delete. Full equality also compares the md5 the server filled in, so
        // removing with a fresh FileResource deleted the row but left the transfer in progress running.
        return this.fileResource?.id == fileResource.id
    }

}