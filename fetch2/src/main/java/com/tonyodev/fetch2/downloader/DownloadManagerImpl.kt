package com.tonyodev.fetch2.downloader

import com.tonyodev.fetch2.*
import com.tonyodev.fetch2.exception.FetchException
import com.tonyodev.fetch2.database.DownloadInfo
import com.tonyodev.fetch2.helper.DownloadInfoUpdater
import com.tonyodev.fetch2.helper.FileDownloaderDelegate
import com.tonyodev.fetch2.fetch.ListenerCoordinator
import com.tonyodev.fetch2.helper.PriorityBackoffResetCallback
import com.tonyodev.fetch2.provider.GroupInfoProvider
import com.tonyodev.fetch2.provider.NetworkInfoProvider
import com.tonyodev.fetch2.util.getRequestForDownload
import com.tonyodev.fetch2core.*
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

class DownloadManagerImpl(private val httpDownloader: Downloader<*, *>,
                          concurrentLimit: Int,
                          private val progressReportingIntervalMillis: Long,
                          private val logger: Logger,
                          private val networkInfoProvider: NetworkInfoProvider,
                          private val retryOnNetworkGain: Boolean,
                          private val downloadInfoUpdater: DownloadInfoUpdater,
                          private val downloadManagerCoordinator: DownloadManagerCoordinator,
                          private val listenerCoordinator: ListenerCoordinator,
                          private val fileServerDownloader: FileServerDownloader,
                          private val hashCheckingEnabled: Boolean,
                          private val storageResolver: StorageResolver,
                          private val namespace: String,
                          private val groupInfoProvider: GroupInfoProvider,
                          private val globalAutoRetryMaxAttempts: Int,
                          private val preAllocateFileOnCreation: Boolean
    ) : DownloadManager {

    private val lock = Any()
    private var executor: ExecutorService? = getNewDownloadExecutorService(concurrentLimit)

    @Volatile
    var priorityBackoffResetCallback: PriorityBackoffResetCallback? = null

    @Volatile
    override var concurrentLimit: Int = concurrentLimit
        set(value) {
            synchronized(lock) {
                try {
                    currentDownloadsMap.keys.toList().forEach { id ->
                        cancelDownloadNoLock(id)
                    }
                } catch (_: Exception) {
                }
                try {
                    executor?.shutdown()
                } catch (_: Exception) {
                }
                executor = getNewDownloadExecutorService(value)
                logger.d("DownloadManager concurrentLimit changed from $field to $value")
                field = value
            }
        }
    private val currentDownloadsMap = hashMapOf<Int, FileDownloader?>()
    private val runTokens = hashMapOf<Int, Any>()
    @Volatile
    private var downloadCounter = 0
    @Volatile
    private var closed = false
    override val isClosed: Boolean
        get() {
            return closed
        }

    override fun start(download: Download): Boolean {
        return synchronized(lock) {
            throwExceptionIfClosed()
            if (currentDownloadsMap.containsKey(download.id)) {
                logger.d("DownloadManager already running download $download")
                return false
            }
            if (downloadCounter >= concurrentLimit) {
                logger.d("DownloadManager cannot init download $download because " +
                        "the download queue is full")
                return false
            }
            val downloadExecutor = executor
            if (downloadExecutor == null || downloadExecutor.isShutdown) {
                return false
            }
            // Each run gets its own token. A worker only touches the bookkeeping while it still owns the
            // token, so a slow, cancelled worker can't remove the entry of a newer run of the same download.
            val runToken = Any()
            downloadCounter += 1
            currentDownloadsMap[download.id] = null
            runTokens[download.id] = runToken
            downloadManagerCoordinator.addFileDownloader(download.id, null)
            downloadExecutor.execute {
                try {
                    Thread.currentThread().name = "${download.namespace}-${download.id}"
                } catch (_: Exception) {

                }
                var created: FileDownloader? = null
                try {
                    val fileDownloader = getNewFileDownloaderForDownload(download)
                    created = fileDownloader
                    val runDownload = synchronized(lock) {
                        // A cancel that arrived while the downloader was being created releases the token.
                        if (runTokens[download.id] === runToken) {
                            fileDownloader.delegate = getFileDownloaderDelegate()
                            currentDownloadsMap[download.id] = fileDownloader
                            downloadManagerCoordinator.addFileDownloader(download.id, fileDownloader)
                            logger.d("DownloadManager starting download $download")
                            true
                        } else {
                            logger.d("DownloadManager download $download was cancelled before it started")
                            false
                        }
                    }
                    if (runDownload) {
                        fileDownloader.run()
                    }
                    groupInfoProvider.clean()
                } catch (e: Exception) {
                    logger.e("DownloadManager failed to start download $download", e)
                    if (created == null) {
                        reportStartFailure(download, runToken, e)
                    }
                } finally {
                    removeDownloadMappings(download.id, runToken)
                    priorityBackoffResetCallback?.onResetBackoffTime(namespace)
                }
            }
            true
        }
    }

    /**
     * The downloader for [download] could not be created, so nothing else will report this run. Without
     * this the download stayed QUEUED and was started again, and failed again, forever.
     */
    private fun reportStartFailure(download: Download, runToken: Any, exception: Exception) {
        synchronized(lock) {
            // A pause, cancel or delete that arrived meanwhile released the token and wrote its own status.
            if (runTokens[download.id] !== runToken) return
            try {
                val error = getErrorFromThrowable(exception)
                error.throwable = exception
                (download as? DownloadInfo)?.error = error
                getFileDownloaderDelegate().onError(download, error, exception)
            } catch (e: Exception) {
                logger.e("DownloadManager failed to report the start failure of $download", e)
            }
        }
    }

    private fun removeDownloadMappings(downloadId: Int, runToken: Any) {
        synchronized(lock) {
            if (runTokens[downloadId] === runToken) {
                runTokens.remove(downloadId)
                currentDownloadsMap.remove(downloadId)
                downloadCounter = maxOf(0, downloadCounter - 1)
                downloadManagerCoordinator.removeFileDownloader(downloadId)
            }
        }
    }

    override fun cancel(downloadId: Int): Boolean {
        return synchronized(lock) {
            cancelDownloadNoLock(downloadId)
        }
    }

    private fun cancelDownloadNoLock(downloadId: Int): Boolean {
        throwExceptionIfClosed()
        if (!currentDownloadsMap.containsKey(downloadId)) {
            downloadManagerCoordinator.interruptDownload(downloadId)
            return false
        }
        // The entry is null while the FileDownloader is still being created. Releasing the token makes
        // the worker skip the download instead of running it after a pause/cancel/delete.
        val fileDownloader = currentDownloadsMap.remove(downloadId)
        runTokens.remove(downloadId)
        downloadCounter = maxOf(0, downloadCounter - 1)
        downloadManagerCoordinator.removeFileDownloader(downloadId)
        if (fileDownloader != null) {
            fileDownloader.interrupted = true
            logger.d("DownloadManager cancelled download ${fileDownloader.download}")
        } else {
            logger.d("DownloadManager cancelled download $downloadId before it started")
        }
        return true
    }

    override fun cancelAll() {
        synchronized(lock) {
            throwExceptionIfClosed()
            cancelAllDownloads()
        }
    }

    private fun cancelAllDownloads() {
        if (concurrentLimit > 0) {
            downloadManagerCoordinator.getFileDownloaderList()
                    .iterator()
                    .forEach {
                        val fileDownloader = it
                        if (fileDownloader != null) {
                            fileDownloader.interrupted = true
                            downloadManagerCoordinator.removeFileDownloader(fileDownloader.download.id)
                            logger.d("DownloadManager cancelled download ${fileDownloader.download}")
                        }
                    }
        }
        currentDownloadsMap.forEach { (id, fileDownloader) ->
            fileDownloader?.interrupted = true
            // Also covers downloads whose FileDownloader isn't created yet (null entries).
            downloadManagerCoordinator.removeFileDownloader(id)
        }
        currentDownloadsMap.clear()
        runTokens.clear()
        downloadCounter = 0
    }

    private fun terminateAllDownloads() {
        currentDownloadsMap.iterator()
                .forEach {
                    val fileDownloader = it.value
                    if (fileDownloader != null) {
                        fileDownloader.terminated = true
                        logger.d("DownloadManager terminated download ${fileDownloader.download}")
                    }
                    downloadManagerCoordinator.removeFileDownloader(it.key)
                }
        currentDownloadsMap.clear()
        runTokens.clear()
        downloadCounter = 0
    }

    override fun close() {
        synchronized(lock) {
            if (closed) {
                return
            }
            closed = true
            if (concurrentLimit > 0) {
                terminateAllDownloads()
            }
            logger.d("DownloadManager closing download manager")
            try {
                executor?.shutdown()
            } catch (_: Exception) {
            }
        }
    }

    override fun contains(downloadId: Int): Boolean {
        synchronized(lock) {
            return !isClosed && downloadManagerCoordinator.containsFileDownloader(downloadId)
        }
    }

    override fun canAccommodateNewDownload(): Boolean {
        synchronized(lock) {
            return !closed && downloadCounter < concurrentLimit
        }
    }

    override fun getActiveDownloadCount(): Int {
        synchronized(lock) {
            throwExceptionIfClosed()
            return downloadCounter
        }
    }

    override fun getActiveDownloads(): List<Download> {
        synchronized(lock) {
            throwExceptionIfClosed()
            return currentDownloadsMap.values.filterNotNull().map { it.download }
        }
    }

    override fun getActiveDownloadsIds(): List<Int> {
        synchronized(lock) {
            throwExceptionIfClosed()
            return currentDownloadsMap.filter { it.value != null }.map { it.key }
        }
    }

    private fun throwExceptionIfClosed() {
        if (closed) {
            throw FetchException("DownloadManager is already shutdown.")
        }
    }

    override fun getNewFileDownloaderForDownload(download: Download): FileDownloader {
        return if (!isFetchFileServerUrl(download.url)) {
            getFileDownloader(download, httpDownloader)
        } else {
            getFileDownloader(download, fileServerDownloader)
        }
    }

    private fun getFileDownloader(download: Download, downloader: Downloader<*, *>): FileDownloader {
        val originalRequest = getRequestForDownload(download)
        val request = if (downloader.getHeadRequestMethodSupported(originalRequest)) {
            getRequestForDownload(download, HEAD_REQUEST_METHOD)
        } else {
            originalRequest
        }
        val supportedDownloadTypes = downloader.getRequestSupportedFileDownloaderTypes(request)
        return if (downloader.getRequestFileDownloaderType(request, supportedDownloadTypes) == Downloader.FileDownloaderType.SEQUENTIAL) {
            SequentialFileDownloaderImpl(
                    initialDownload = download,
                    downloader = downloader,
                    progressReportingIntervalMillis = progressReportingIntervalMillis,
                    logger = logger,
                    networkInfoProvider = networkInfoProvider,
                    retryOnNetworkGain = retryOnNetworkGain,
                    hashCheckingEnabled = hashCheckingEnabled,
                    storageResolver = storageResolver,
                    preAllocateFileOnCreation = preAllocateFileOnCreation)
        } else {
            ParallelFileDownloaderImpl(
                    initialDownload = download,
                    downloader = downloader,
                    progressReportingIntervalMillis = progressReportingIntervalMillis,
                    logger = logger,
                    networkInfoProvider = networkInfoProvider,
                    retryOnNetworkGain = retryOnNetworkGain,
                    fileTempDir = storageResolver.getDirectoryForFileDownloaderTypeParallel(request),
                    hashCheckingEnabled = hashCheckingEnabled,
                    storageResolver = storageResolver,
                    preAllocateFileOnCreation = preAllocateFileOnCreation)
        }
    }

    override fun getFileDownloaderDelegate(): FileDownloader.Delegate {
        return FileDownloaderDelegate(
                downloadInfoUpdater = downloadInfoUpdater,
                fetchListener = listenerCoordinator.mainListener,
                retryOnNetworkGain = retryOnNetworkGain,
                globalAutoRetryMaxAttempts = globalAutoRetryMaxAttempts)
    }

    override fun getDownloadFileTempDir(download: Download): String {
        val request = getRequestForDownload(download)
        return storageResolver.getDirectoryForFileDownloaderTypeParallel(request)
    }

    private fun getNewDownloadExecutorService(concurrentLimit: Int): ExecutorService? {
        return if (concurrentLimit > 0) {
            Executors.newFixedThreadPool(concurrentLimit)
        } else {
            null
        }
    }

}