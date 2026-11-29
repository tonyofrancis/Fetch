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
    private val fileResourceProviderMap = Collections.synchronizedMap(mutableMapOf<String, FileResourceProvider>())
    @Volatile
    private var isTerminated = false
    @Volatile
    private var isCleanedUp = false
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
                    while (!isTerminated && !serverSocket.isClosed) {
                        try {
                            val client = serverSocket.accept()
                            if (!isTerminated) {
                                processClient(client)
                            } else {
                                client.close()
                            }
                        } catch (e: Exception) {
                            logger.e(TAG + "- ${e.message}")
                            if (serverSocket.isClosed) {
                                break
                            }
                        }
                    }
                    if (isTerminated) {
                        cleanUpServer()
                    }
                }.start()
            }
        }
    }

    private fun processClient(clientSocket: Socket) {
        val fileResourceProvider: FetchFileResourceProvider? = synchronized(lock) {
            if (isTerminated) {
                try {
                    clientSocket.close()
                } catch (_: Exception) {
                }
                null
            } else {
                val provider = FetchFileResourceProvider(
                        client = clientSocket,
                        fileResourceProviderDelegate = fileResourceProviderDelegate,
                        logger = logger,
                        ioHandler = ioHandler,
                        progressReportingInMillis = progressReportingInMillis,
                        persistentTimeoutInMillis = persistentTimeoutInMillis,
                        fileResolver = fileResolver
                )
                fileResourceProviderMap[provider.id] = provider
                provider
            }
        }
        if (fileResourceProvider != null) {
            try {
                fileResourceProvider.execute()
            } catch (e: Exception) {
                logger.e(TAG + "- ${e.message}")
                fileResourceProviderDelegate.onFinished(fileResourceProvider.id)
            }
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
        synchronized(lock) {
            if (isCleanedUp) {
                return
            }
            isCleanedUp = true
        }
        try {
            if (!serverSocket.isClosed) {
                serverSocket.close()
            }
        } catch (e: Exception) {
            logger.e(TAG + "- ${e.message}")
        }
        try {
            synchronized(fileResourceProviderMap) {
                fileResourceProviderMap.clear()
            }
        } catch (e: Exception) {
            logger.e(TAG + "- ${e.message}")
        }
        try {
            ioHandler.post {
                if (clearFileResourcesDatabaseOnShutdown) {
                    try {
                        fileResourceServerDatabase.deleteAll()
                    } catch (e: Exception) {
                        logger.e(TAG + "- ${e.message}")
                    }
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
                interruptAllProviders(cleanUpIfEmpty = true)
                if (isForcedTerminated) {
                    forceShutdown()
                }
            }
        }
    }

    private fun forceShutdown() {
        cleanUpServer()
    }

    private fun interruptAllProviders(cleanUpIfEmpty: Boolean) {
        try {
            val providers = synchronized(fileResourceProviderMap) {
                fileResourceProviderMap.values.toList()
            }
            for (provider in providers) {
                provider.interrupt()
            }
            if (cleanUpIfEmpty && fileResourceProviderMap.isEmpty()) {
                cleanUpServer()
            }
        } catch (e: Exception) {
            logger.e(TAG + "- ${e.message}")
        }
    }

    override fun addFileResource(fileResource: FileResource) {
        synchronized(lock) {
            throwIfTerminated()
            throwIfAddingReservedCatalogInfo(fileResource)
            ioHandler.post {
                try {
                    if (fileResource.md5.isEmpty()) {
                        fileResource.md5 = getMd5CheckSumForFileResource(fileResource)
                    }
                    fileResourceServerDatabase.insert(fileResource.toFileResourceInfo())
                } catch (e: Exception) {
                    logger.e(TAG + "- ${e.message}")
                }
            }
        }
    }

    override fun addFileResources(fileResources: Collection<FileResource>) {
        synchronized(lock) {
            throwIfTerminated()
            fileResources.forEach { throwIfAddingReservedCatalogInfo(it) }
            ioHandler.post {
                try {
                    fileResources.forEach {
                        if (it.md5.isEmpty()) {
                            it.md5 = getMd5CheckSumForFileResource(it)
                        }
                    }
                    fileResourceServerDatabase.insert(fileResources.map { it.toFileResourceInfo() })
                } catch (e: Exception) {
                    logger.e(TAG + "- ${e.message}")
                }
            }
        }
    }

    override fun removeFileResource(fileResource: FileResource) {
        synchronized(lock) {
            throwIfTerminated()
            ioHandler.post {
                try {
                    fileResourceServerDatabase.delete(fileResource.toFileResourceInfo())
                    val providers = synchronized(fileResourceProviderMap) {
                        fileResourceProviderMap.values.toList()
                    }
                    for (provider in providers) {
                        if (provider.isServingFileResource(fileResource)) {
                            provider.interrupt()
                        }
                    }
                } catch (e: Exception) {
                    logger.e(TAG + "- ${e.message}")
                }
            }
        }
    }

    override fun removeAllFileResources() {
        synchronized(lock) {
            throwIfTerminated()
            ioHandler.post {
                try {
                    fileResourceServerDatabase.deleteAll()
                    interruptAllProviders(cleanUpIfEmpty = false)
                } catch (e: Exception) {
                    logger.e(TAG + "- ${e.message}")
                }
            }
        }
    }

    override fun removeFileResources(fileResources: Collection<FileResource>) {
        synchronized(lock) {
            throwIfTerminated()
            ioHandler.post {
                try {
                    fileResourceServerDatabase.delete(fileResources.map { it.toFileResourceInfo() })
                    val providers = synchronized(fileResourceProviderMap) {
                        fileResourceProviderMap.values.toList()
                    }
                    fileResources.forEach { resource ->
                        for (provider in providers) {
                            if (provider.isServingFileResource(resource)) {
                                provider.interrupt()
                            }
                        }
                    }
                } catch (e: Exception) {
                    logger.e(TAG + "- ${e.message}")
                }
            }
        }
    }

    override fun getFileResources(func: Func<List<FileResource>>) {
        synchronized(lock) {
            throwIfTerminated()
            ioHandler.post {
                try {
                    val filesResources = fileResourceServerDatabase.get()
                    mainHandler.post {
                        func.call(filesResources.map { it.toFileResource() })
                    }
                } catch (e: Exception) {
                    logger.e(TAG + "- ${e.message}")
                }
            }
        }
    }

    override fun containsFileResource(fileResourceId: Long, func: Func<Boolean>) {
        synchronized(lock) {
            throwIfTerminated()
            ioHandler.post {
                try {
                    val fileResource = fileResourceServerDatabase.get(fileResourceId)
                    mainHandler.post {
                        if (fileResource != null) {
                            func.call(true)
                        } else {
                            func.call(false)
                        }
                    }
                } catch (e: Exception) {
                    logger.e(TAG + "- ${e.message}")
                }
            }
        }
    }

    override fun getFileResource(fileResourceId: Long, func2: Func2<FileResource?>) {
        synchronized(lock) {
            throwIfTerminated()
            ioHandler.post {
                try {
                    val fileResource = fileResourceServerDatabase.get(fileResourceId)
                    mainHandler.post {
                        func2.call(fileResource?.toFileResource())
                    }
                } catch (e: Exception) {
                    logger.e(TAG + "- ${e.message}")
                }
            }
        }
    }

    override fun getCatalog(func: Func<String>) {
        synchronized(lock) {
            throwIfTerminated()
            ioHandler.post {
                try {
                    val catalog = fileResourceServerDatabase.getRequestedCatalog()
                    mainHandler.post {
                        func.call(catalog)
                    }
                } catch (e: Exception) {
                    logger.e(TAG + "- ${e.message}")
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