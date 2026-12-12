package com.tonyodev.fetch2fileserver

import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import com.tonyodev.fetch2core.*

import com.tonyodev.fetch2fileserver.database.FetchFileResourceInfoDatabase
import com.tonyodev.fetch2fileserver.database.FileResourceInfo
import com.tonyodev.fetch2fileserver.database.toFileResource
import com.tonyodev.fetch2fileserver.database.toFileResourceInfo
import com.tonyodev.fetch2fileserver.provider.FileResourceProvider
import com.tonyodev.fetch2fileserver.provider.FileResourceProviderDelegate
import com.tonyodev.fetch2fileserver.provider.FetchFileResourceProvider
import com.tonyodev.fetch2core.server.FileRequest
import com.tonyodev.fetch2core.server.FileResourceTransporterWriter
import org.json.JSONObject
import java.net.ServerSocket
import java.net.Socket
import java.util.*


class FetchFileServerImpl(context: Context,
                          private val serverSocket: ServerSocket,
                          private val clearFileResourcesDatabaseOnShutdown: Boolean,
                          private val logger: FetchLogger,
                          databaseName: String,
                          private val fetchFileServerAuthenticator: FetchFileServerAuthenticator?,
                          private val fetchFileServerDelegate: FetchFileServerDelegate?,
                          private val fetchTransferListener: FetchTransferListener?,
                          private val progressReportingInMillis: Long,
                          private val persistentTimeoutInMillis: Long,
                          private val fileResolver: FileResolver) : FetchFileServer {

    private val lock = Any()
    private val uuid = UUID.randomUUID().toString()
    override val id: String
        get() {
            return uuid
        }
    // Concurrent map: providers are added on the accept thread, removed on provider threads and iterated on
    // the io thread. Iterating a Collections.synchronizedMap without holding its lock could throw.
    private val fileResourceProviderMap = java.util.concurrent.ConcurrentHashMap<String, FileResourceProvider>()
    private val cleanedUp = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile
    private var isTerminated = false
    private var isForcedTerminated = false
    private var isStarted = false
    private val fileResourceServerDatabase = FetchFileResourceInfoDatabase(context.applicationContext, databaseName)
    private val ioHandler = {
        val handlerThread = HandlerThread("FetchFileServer - $id")
        handlerThread.start()
        Handler(handlerThread.looper)
    }()
    private val mainHandler = Handler(Looper.getMainLooper())

    override val port: Int
        get() {
            return if (!isTerminated) {
                serverSocket.localPort
            } else {
                0
            }
        }

    override val address: String
        get() {
            return if (!isTerminated) {
                serverSocket.inetAddress.hostAddress
            } else {
                "00:00:00:00"
            }
        }

    override val isShutDown: Boolean
        get() {
            return isTerminated
        }

    override fun start() {
        synchronized(lock) {
            throwIfTerminated()
            if (!isStarted && !isTerminated) {
                isStarted = true
                Thread {
                    var consecutiveFailures = 0
                    while (!isTerminated) {
                        try {
                            val client = serverSocket.accept()
                            consecutiveFailures = 0
                            if (!isTerminated) {
                                processClient(client)
                            } else {
                                client.close()
                            }
                        } catch (e: Exception) {
                            if (isTerminated || serverSocket.isClosed) {
                                break
                            }
                            logger.e(TAG + "- ${e.message}")
                            // Back off instead of spinning at 100% CPU when accept() keeps failing (e.g. EMFILE).
                            consecutiveFailures++
                            try {
                                Thread.sleep(minOf(1000L, 10L * consecutiveFailures))
                            } catch (_: InterruptedException) {
                                break
                            }
                        }
                    }
                    if (fileResourceProviderMap.isEmpty()) {
                        cleanUpServer()
                    }
                }.start()
            }
        }
    }

    private fun processClient(clientSocket: Socket) {
        var fileResourceProvider: FetchFileResourceProvider? = null
        try {
            // Checked and registered under the lock shutDown() holds, so a client accepted while the server
            // shuts down is either closed here or seen (and finished) by shutDown, never left running.
            synchronized(lock) {
                if (isTerminated) {
                    try {
                        clientSocket.close()
                    } catch (_: Exception) {
                    }
                    return
                }
                fileResourceProvider = FetchFileResourceProvider(
                        client = clientSocket,
                        fileResourceProviderDelegate = fileResourceProviderDelegate,
                        logger = logger,
                        ioHandler = ioHandler,
                        progressReportingInMillis = progressReportingInMillis,
                        persistentTimeoutInMillis = persistentTimeoutInMillis,
                        fileResolver = fileResolver
                ).also { fileResourceProviderMap[it.id] = it }
            }
            fileResourceProvider?.execute()
        } catch (e: Exception) {
            logger.e(TAG + "- ${e.message}")
            try {
                clientSocket.close()
            } catch (_: Exception) {
            }
            fileResourceProvider?.let { fileResourceProviderDelegate.onFinished(it.id) }
        }
    }

    private val fileResourceProviderDelegate = object : FileResourceProviderDelegate {

        override fun onFinished(providerId: String) {
            try {
                fileResourceProviderMap.remove(providerId)
            } catch (e: Exception) {
                logger.e(TAG + "- ${e.message}")
            }
            if (fileResourceProviderMap.isEmpty() && isTerminated) {
                cleanUpServer()
            }
        }

        override fun getFileResource(fileResourceIdentifier: String): FileResource? {
            return try {
                val id: Long = fileResourceIdentifier.toLong()
                if (id == FileRequest.CATALOG_ID) {
                    getCatalogResourceFile()
                } else {
                    fileResourceServerDatabase.get(id)?.toFileResource()
                }
            } catch (e: Exception) {
                if (fileResourceIdentifier == FileRequest.CATALOG_NAME) {
                    getCatalogResourceFile()
                } else {
                    fileResourceServerDatabase.get(fileResourceIdentifier)?.toFileResource()
                }
            }
        }

        private fun getCatalogResourceFile(): FileResource {
            val catalog = fileResourceServerDatabase.getRequestedCatalog()
            val catalogFileResourceInfo = FileResourceInfo()
            catalogFileResourceInfo.id = FileRequest.CATALOG_ID
            val catalogMap = mutableMapOf<String, String>()
            catalogMap["data"] = catalog
            catalogFileResourceInfo.extras = JSONObject(catalogMap as Map<*, *>).toString()
            catalogFileResourceInfo.name = FileRequest.CATALOG_NAME
            catalogFileResourceInfo.file = FileRequest.CATALOG_FILE
            return catalogFileResourceInfo.toFileResource()
        }

        override fun acceptAuthorization(sessionId: String, authorization: String, fileRequest: FileRequest): Boolean {
            return fetchFileServerAuthenticator?.accept(sessionId, authorization, fileRequest)
                    ?: true
        }

        override fun onClientConnected(sessionId: String, fileRequest: FileRequest) {
            mainHandler.post {
                fetchFileServerDelegate?.onClientConnected(sessionId, fileRequest)
            }
        }

        override fun onClientDidProvideExtras(sessionId: String, extras: Extras, fileRequest: FileRequest) {
            mainHandler.post {
                fetchFileServerDelegate?.onClientDidProvideExtras(sessionId, extras, fileRequest)
            }
        }

        override fun onClientDisconnected(sessionId: String, fileRequest: FileRequest) {
            mainHandler.post {
                fetchFileServerDelegate?.onClientDisconnected(sessionId, fileRequest)
            }
        }

        override fun getCatalog(page: Int, size: Int): String {
            return fileResourceServerDatabase.getRequestedCatalog(page, size)
        }

        override fun getFileInputResourceWrapper(sessionId: String, fileRequest: FileRequest, fileResource: FileResource, fileOffset: Long): InputResourceWrapper? {
            return fetchFileServerDelegate?.getFileInputResourceWrapper(sessionId, fileRequest, fileResource, fileOffset)
        }

        override fun onStarted(sessionId: String, fileRequest: FileRequest, fileResource: FileResource) {
            mainHandler.post {
                fetchTransferListener?.onStarted(sessionId, fileRequest, fileResource)
            }
        }

        override fun onProgress(sessionId: String, fileRequest: FileRequest, fileResource: FileResource, progress: Int) {
            mainHandler.post {
                fetchTransferListener?.onProgress(sessionId, fileRequest, fileResource, progress)
            }
        }

        override fun onComplete(sessionId: String, fileRequest: FileRequest, fileResource: FileResource) {
            mainHandler.post {
                fetchTransferListener?.onComplete(sessionId, fileRequest, fileResource)
            }
        }

        override fun onError(sessionId: String, fileRequest: FileRequest, fileResource: FileResource, throwable: Throwable) {
            mainHandler.post {
                fetchTransferListener?.onError(sessionId, fileRequest, fileResource, throwable)
            }
        }

        override fun onCustomRequest(sessionId: String, fileRequest: FileRequest,
                                     fileResourceTransporterWriter: FileResourceTransporterWriter,
                                     interruptMonitor: InterruptMonitor) {
            fetchFileServerDelegate?.onCustomRequest(sessionId, fileRequest,
                    fileResourceTransporterWriter, interruptMonitor)
        }

    }

    private fun cleanUpServer() {
        // Can be reached from the accept thread, provider threads and shutDown. Run it once.
        if (cleanedUp.getAndSet(true)) {
            return
        }
        try {
            if (!serverSocket.isClosed) {
                serverSocket.close()
            }
        } catch (e: Exception) {
            logger.e(TAG + "- ${e.message}")
        }
        try {
            fileResourceProviderMap.clear()
        } catch (e: Exception) {
            logger.e(TAG + "- ${e.message}")
        }
        try {
            if (clearFileResourcesDatabaseOnShutdown) {
                postIo {
                    // A failed delete must not skip closing the database and quitting the io thread.
                    try {
                        fileResourceServerDatabase.deleteAll()
                    } catch (e: Exception) {
                        logger.e(TAG + "- ${e.message}")
                    }
                    try {
                        fileResourceServerDatabase.close()
                    } catch (e: Exception) {
                        logger.e(TAG + "- ${e.message}")
                    }
                    try {
                        ioHandler.removeCallbacksAndMessages(null)
                        ioHandler.looper.quit()
                    } catch (e: Exception) {
                        logger.e(TAG + "- ${e.message}")
                    }
                }
            } else {
                // Close on the io thread, after any queued add/remove work, not from the caller's thread
                // while that work may still be using the database.
                ioHandler.post {
                    try {
                        fileResourceServerDatabase.close()
                    } catch (e: Exception) {
                        logger.e(TAG + "- ${e.message}")
                    }
                    try {
                        ioHandler.removeCallbacksAndMessages(null)
                        ioHandler.looper.quit()
                    } catch (e: Exception) {
                        logger.e(TAG + "- ${e.message}")
                    }
                }
            }
        } catch (e: Exception) {
            logger.e(TAG + "- ${e.message}")
        }
        isStarted = false
    }

    override fun shutDown(forced: Boolean) {
        synchronized(lock) {
            if (!isTerminated) {
                isTerminated = true
                isForcedTerminated = forced
                // Stop accepting new clients right away; accept() is unblocked by closing the socket.
                try {
                    serverSocket.close()
                } catch (e: Exception) {
                    logger.e(TAG + "- ${e.message}")
                }
                if (forced) {
                    interruptAllProviders()
                    forceShutdown()
                } else {
                    // Graceful: let running transfers finish, close idle connections. Cleanup runs when the
                    // last provider finishes (onFinished).
                    fileResourceProviderMap.values.forEach { it.finishAndClose() }
                    if (fileResourceProviderMap.isEmpty()) {
                        cleanUpServer()
                    }
                }
            }
        }
    }

    private fun forceShutdown() {
        cleanUpServer()
    }

    private fun interruptAllProviders() {
        try {
            fileResourceProviderMap.values.forEach { it.interrupt() }
        } catch (e: Exception) {
            logger.e(TAG + "- ${e.message}")
        }
    }

    /** Work posted to the io thread must never throw: an uncaught exception there kills the app process. */
    private fun postIo(work: () -> Unit) {
        ioHandler.post {
            try {
                work()
            } catch (e: Exception) {
                logger.e(TAG + "- ${e.message}")
            }
        }
    }

    /**
     * A resource added without a length was served as a successful 0 byte file, which clients saved as a
     * completed, empty download. Read the length from the file when it is a plain path.
     */
    private fun setLengthIfMissing(fileResource: FileResource) {
        if (fileResource.length <= 0L) {
            try {
                val file = java.io.File(fileResource.file)
                if (file.isFile) {
                    fileResource.length = file.length()
                }
            } catch (e: Exception) {
                logger.e("Could not read the length of ${fileResource.file}", e)
            }
        }
    }

    override fun addFileResource(fileResource: FileResource) {
        synchronized(lock) {
            throwIfTerminated()
            // Validate on the caller's thread so the documented IllegalArgumentException reaches the caller.
            throwIfAddingReservedCatalogInfo(fileResource)
            postIo {
                setLengthIfMissing(fileResource)
                if (fileResource.md5.isEmpty()) {
                    fileResource.md5 = getMd5CheckSumForFileResource(fileResource)
                }
                fileResourceServerDatabase.insert(fileResource.toFileResourceInfo())
            }
        }
    }

    override fun addFileResources(fileResources: Collection<FileResource>) {
        synchronized(lock) {
            throwIfTerminated()
            fileResources.forEach { throwIfAddingReservedCatalogInfo(it) }
            postIo {
                fileResources.forEach {
                    setLengthIfMissing(it)
                    if (it.md5.isEmpty()) {
                        it.md5 = getMd5CheckSumForFileResource(it)
                    }
                }
                fileResourceServerDatabase.insert(fileResources.map { it.toFileResourceInfo() })
            }
        }
    }

    override fun removeFileResource(fileResource: FileResource) {
        synchronized(lock) {
            throwIfTerminated()
            postIo {
                fileResourceServerDatabase.delete(fileResource.toFileResourceInfo())
                // Every client serving the resource is stopped, not just the first one found.
                fileResourceProviderMap.values.forEach { provider ->
                    if (provider.isServingFileResource(fileResource)) {
                        provider.interrupt()
                    }
                }
            }
        }
    }

    override fun removeAllFileResources() {
        synchronized(lock) {
            throwIfTerminated()
            postIo {
                fileResourceServerDatabase.deleteAll()
                interruptAllProviders()
            }
        }
    }

    override fun removeFileResources(fileResources: Collection<FileResource>) {
        synchronized(lock) {
            throwIfTerminated()
            postIo {
                fileResourceServerDatabase.delete(fileResources.map { it.toFileResourceInfo() })
                fileResources.forEach { resource ->
                    fileResourceProviderMap.values.forEach { provider ->
                        if (provider.isServingFileResource(resource)) {
                            provider.interrupt()
                        }
                    }
                }
            }
        }
    }

    override fun getFileResources(func: Func<List<FileResource>>) {
        synchronized(lock) {
            throwIfTerminated()
            postIo {
                val filesResources = fileResourceServerDatabase.get()
                mainHandler.post {
                    func.call(filesResources.map { it.toFileResource() })
                }
            }
        }
    }

    override fun containsFileResource(fileResourceId: Long, func: Func<Boolean>) {
        synchronized(lock) {
            throwIfTerminated()
            postIo {
                val fileResource = fileResourceServerDatabase.get(fileResourceId)
                mainHandler.post {
                    if (fileResource != null) {
                        func.call(true)
                    } else {
                        func.call(false)
                    }
                }
            }
        }
    }

    override fun getFileResource(fileResourceId: Long, func2: Func2<FileResource?>) {
        synchronized(lock) {
            throwIfTerminated()
            postIo {
                val fileResource = fileResourceServerDatabase.get(fileResourceId)
                mainHandler.post {
                    func2.call(fileResource?.toFileResource())
                }
            }
        }
    }

    override fun getCatalog(func: Func<String>) {
        synchronized(lock) {
            throwIfTerminated()
            postIo {
                val catalog = fileResourceServerDatabase.getRequestedCatalog()
                mainHandler.post {
                    func.call(catalog)
                }
            }
        }
    }

    private fun getMd5CheckSumForFileResource(fileResource: FileResource): String {
        return getFileMd5String(fileResource.file) ?: ""
    }

    private fun throwIfTerminated() {
        if (isTerminated) {
            throw Exception("FetchFileServer was already Shutdown. It cannot be restarted. Get a new Instance.")
        }
    }

    private fun throwIfAddingReservedCatalogInfo(fileResource: FileResource) {
        if (fileResource.id == FileRequest.CATALOG_ID
                || fileResource.name == FileRequest.CATALOG_NAME
                || fileResource.file == FileRequest.CATALOG_FILE) {
            throw IllegalArgumentException("File Resources 'id' cannot be: ${FileRequest.CATALOG_ID} " +
                    "and 'name' cannot be: Catalog.json and " +
                    "'file' cannot be: /Catalog.json")
        }
    }

    companion object {
        const val TAG = "FetchFileServer"
    }

}