package com.tonyodev.fetch2.fetch

import android.net.Uri
import android.os.Handler
import android.os.Looper
import com.tonyodev.fetch2.*
import com.tonyodev.fetch2.database.DownloadInfo
import com.tonyodev.fetch2.database.FetchDatabaseManagerWrapper
import com.tonyodev.fetch2.downloader.DownloadManager
import com.tonyodev.fetch2.exception.FetchException
import com.tonyodev.fetch2.helper.PriorityListProcessor
import com.tonyodev.fetch2.provider.GroupInfoProvider
import com.tonyodev.fetch2.util.*
import com.tonyodev.fetch2core.*
import java.io.File
import java.io.IOException
import java.util.*

/**
 * This handlerWrapper class handles all tasks and operations of Fetch.
 * */
class FetchHandlerImpl(private val namespace: String,
                       private val fetchDatabaseManagerWrapper: FetchDatabaseManagerWrapper,
                       private val downloadManager: DownloadManager,
                       private val priorityListProcessor: PriorityListProcessor<Download>,
                       private val logger: Logger,
                       private val autoStart: Boolean,
                       private val httpDownloader: Downloader<*, *>,
                       private val fileServerDownloader: FileServerDownloader,
                       private val listenerCoordinator: ListenerCoordinator,
                       private val uiHandler: Handler,
                       private val storageResolver: StorageResolver,
                       private val fetchNotificationManager: FetchNotificationManager?,
                       private val groupInfoProvider: GroupInfoProvider,
                       private val prioritySort: PrioritySort,
                       private val createFileOnEnqueue: Boolean) : FetchHandler {

    private val listenerId = UUID.randomUUID().hashCode()
    private val listenerSet = mutableSetOf<FetchListener>()

    @Volatile
    private var isTerminating = false

    override fun init() {
        if (fetchNotificationManager != null) {
            listenerCoordinator.addNotificationManager(fetchNotificationManager)
        }
        fetchDatabaseManagerWrapper.sanitizeOnFirstEntry()
        if (autoStart) {
            priorityListProcessor.start()
        }
    }

    override fun enqueue(request: Request): Pair<Download, Error> {
        return enqueueRequests(listOf(request)).first()
    }

    override fun enqueue(requests: List<Request>): List<Pair<Download, Error>> {
        return enqueueRequests(requests)
    }

    override fun enqueueBatch(requests: List<Request>): List<Pair<DownloadInfo, Boolean>> {
        val downloads = storeRequests(requests)
        startPriorityQueueIfNotStarted()
        return downloads.map { Pair(it, true) }
    }

    private fun enqueueRequests(requests: List<Request>): List<Pair<Download, Error>> {
        val results = requests.map { request ->
            try {
                val download = storeRequests(listOf(request)).single()
                if (prioritySort == PrioritySort.DESC && !downloadManager.canAccommodateNewDownload()) {
                    freeze()
                }
                Pair(download, Error.NONE)
            } catch (e: Exception) {
                val info = request.toDownloadInfo(fetchDatabaseManagerWrapper.getNewDownloadInfoInstance())
                info.namespace = namespace
                Pair(info, getErrorFromThrowable(e))
            }
        }
        startPriorityQueueIfNotStarted()
        return results
    }

    private fun storeRequests(requests: List<Request>): List<DownloadInfo> {
        if (requests.isEmpty()) return emptyList()
        val reservedFiles = mutableSetOf<String>()
        val reservedIds = mutableSetOf<Int>()
        val downloads = requests.map { request ->
            val info = request.toDownloadInfo(fetchDatabaseManagerWrapper.getNewDownloadInfoInstance())
            info.namespace = namespace
            if (info.enqueueAction == EnqueueAction.INCREMENT_FILE_NAME) {
                info.file = getUniqueIncrementedFilePath(info.file, reservedFiles)
                info.id = getUniqueId(info.url, info.file)
            }
            val existing = fetchDatabaseManagerWrapper.getByFile(info.file)
            if (!reservedFiles.add(info.file) || existing != null &&
                    (info.enqueueAction == EnqueueAction.DO_NOT_ENQUEUE_IF_EXISTING ||
                            info.enqueueAction == EnqueueAction.INCREMENT_FILE_NAME)) {
                throw FetchException(REQUEST_WITH_FILE_PATH_ALREADY_EXIST)
            }
            if (!reservedIds.add(info.id) || (existing?.id != info.id && fetchDatabaseManagerWrapper.get(info.id) != null)) {
                throw FetchException(UNIQUE_ID_DATABASE)
            }
            info
        }

        val createdFiles = mutableListOf<String>()
        val previous = mutableListOf<DownloadInfo>()
        val copiedProgress = mutableListOf<File>()
        try {
            for (info in downloads) {
                val fileExists = storageResolver.fileExists(info.file)
                // A content URI is an existing provider handle. Opening it for creation may truncate it.
                if (!fileExists && createFileOnEnqueue && !info.file.startsWith("content://")) {
                    val increment = info.enqueueAction == EnqueueAction.INCREMENT_FILE_NAME
                    val path = storageResolver.createFile(info.file, increment)
                    if (path != info.file) {
                        reservedFiles.remove(info.file)
                        reservedIds.remove(info.id)
                        info.file = path
                        info.id = getUniqueId(info.url, path)
                        if (!reservedFiles.add(path) || fetchDatabaseManagerWrapper.getByFile(path) != null) {
                            throw FetchException(REQUEST_WITH_FILE_PATH_ALREADY_EXIST)
                        }
                        if (!reservedIds.add(info.id) || fetchDatabaseManagerWrapper.get(info.id) != null) {
                            throw FetchException(UNIQUE_ID_DATABASE)
                        }
                    }
                    createdFiles.add(path)
                }
                val existing = fetchDatabaseManagerWrapper.getByFile(info.file)
                info.status = if (info.downloadOnEnqueue) Status.QUEUED else Status.ADDED
                if (existing != null) {
                    downloadManager.cancel(existing.id)
                    val stopped = fetchDatabaseManagerWrapper.get(existing.id) ?: continue
                    if (stopped.status == Status.DOWNLOADING) {
                        stopped.status = Status.QUEUED
                        fetchDatabaseManagerWrapper.update(stopped)
                    }
                    previous.add(stopped)
                    val hasStage = stopped.status != Status.COMPLETED && stopped.downloaded > 0 && stagedOutput(storageResolver, stopped).isFile
                    if (info.enqueueAction == EnqueueAction.UPDATE_ACCORDINGLY && (fileExists || hasStage)) {
                        inheritProgress(stopped, info, copiedProgress)
                        if (stopped.status == Status.COMPLETED) info.status = Status.COMPLETED
                    }
                }
            }
            fetchDatabaseManagerWrapper.storeEnqueued(previous, downloads)
        } catch (failure: Exception) {
            copiedProgress.forEach { it.delete() }
            createdFiles.forEach {
                try {
                    storageResolver.deleteFile(it)
                } catch (cleanup: Exception) {
                    failure.addSuppressed(cleanup)
                }
            }
            throw failure
        }
        val byFile = downloads.associateBy { it.file }
        previous.forEach { old ->
            val new = byFile.getValue(old.file)
            if (old.id != new.id || new.enqueueAction == EnqueueAction.REPLACE_EXISTING || new.downloaded == 0L) {
                try {
                    fetchDatabaseManagerWrapper.delegate?.deleteTempFilesForDownload(old)
                } catch (e: Exception) {
                    logger.e("Failed to clear old download progress", e)
                }
            }
        }
        return downloads
    }

    private fun inheritProgress(old: DownloadInfo, new: DownloadInfo, copied: MutableList<File>) {
        if (old.url != new.url && old.status != Status.COMPLETED) {
            // Strong validators apply to a resource. Signed query parameters may be renewed.
            val before = Uri.parse(old.url)
            val after = Uri.parse(new.url)
            if (old.entityTag == null || before.scheme != after.scheme ||
                    before.encodedAuthority != after.encodedAuthority || before.encodedPath != after.encodedPath) return
        }
        new.total = old.total
        new.downloaded = old.downloaded
        new.entityTag = old.entityTag
        if (old.id != new.id && new.downloaded > 0 && old.status != Status.COMPLETED) {
            val source = File(downloadManager.getDownloadFileTempDir(old))
            val dest = File(downloadManager.getDownloadFileTempDir(new))
            dest.mkdirs()
            deleteAllInFolderForId(new.id, dest.path)
            source.listFiles()?.filter { it.name.startsWith("${old.id}.") && it.extension == "data" }?.forEach {
                val file = File(dest, "${new.id}." + it.name.substringAfter('.'))
                copied.add(file)
                it.copyTo(file)
            }
        }
    }

    private fun getUniqueIncrementedFilePath(originalPath: String, reservedFiles: Set<String>): String {
        if (originalPath.startsWith("content://")) {
            return originalPath
        }
        val isFileUri = originalPath.startsWith("file://")
        val rawPath = if (isFileUri) Uri.parse(originalPath).path ?: return originalPath else originalPath
        var candidate = originalPath
        var counter = 0
        val baseFile = File(rawPath)
        val parentPath = baseFile.parent?.let { "$it/" } ?: ""
        val extension = baseFile.extension
        val extSuffix = if (extension.isNotEmpty()) ".$extension" else ""
        val fileName = baseFile.nameWithoutExtension
        while (reservedFiles.contains(candidate)
                || fetchDatabaseManagerWrapper.getByFile(candidate) != null
                || storageResolver.fileExists(candidate)) {
            ++counter
            val nextPath = "$parentPath$fileName ($counter)$extSuffix"
            candidate = if (isFileUri) Uri.fromFile(File(nextPath)).toString() else nextPath
        }
        return candidate
    }

    override fun enqueueCompletedDownload(completedDownload: CompletedDownload): Download {
        return enqueueCompletedDownloads(listOf(completedDownload)).first()
    }

    override fun enqueueCompletedDownloads(completedDownloads: List<CompletedDownload>): List<Download> {
        return completedDownloads.map {
            val downloadInfo = it.toDownloadInfo(fetchDatabaseManagerWrapper.getNewDownloadInfoInstance())
            downloadInfo.namespace = namespace
            downloadInfo.status = Status.COMPLETED
            prepareCompletedDownloadInfoForEnqueue(downloadInfo)
            val downloadPair = fetchDatabaseManagerWrapper.insert(downloadInfo)
            logger.d("Enqueued CompletedDownload ${downloadPair.first}")
            downloadPair.first
        }
    }

    private fun prepareCompletedDownloadInfoForEnqueue(downloadInfo: DownloadInfo) {
        val existingDownload = fetchDatabaseManagerWrapper.getByFile(downloadInfo.file)
        if (existingDownload != null) {
            removeDownloads(listOf(existingDownload))
        }
    }

    override fun pause(ids: List<Int>): List<Download> {
        return pauseDownloads(fetchDatabaseManagerWrapper.get(ids).filterNotNull())
    }

    override fun pausedGroup(id: Int): List<Download> {
        return pauseDownloads(fetchDatabaseManagerWrapper.getByGroup(id))
    }

    private fun pauseDownloads(downloads: List<DownloadInfo>): List<Download> {
        cancelDownloadsIfDownloading(downloads)
        val pausedDownloads = mutableListOf<DownloadInfo>()
        downloads.forEach {
            if (canPauseDownload(it)) {
                it.status = Status.PAUSED
                pausedDownloads.add(it)
            }
        }
        fetchDatabaseManagerWrapper.update(pausedDownloads)
        return pausedDownloads
    }

    override fun pauseAll(): List<Download> {
        return pauseDownloads(fetchDatabaseManagerWrapper.get())
    }

    override fun freeze() {
        priorityListProcessor.pause()
        requeueInterruptedDownloads()
    }

    override fun unfreeze() {
        priorityListProcessor.resume()
    }

    override fun resume(ids: List<Int>): List<Download> {
        return resumeDownloads(ids)
    }

    override fun resumeGroup(id: Int): List<Download> {
        return resumeDownloads(fetchDatabaseManagerWrapper.getByGroup(id).map { it.id })
    }

    private fun resumeDownloads(downloadIds: List<Int>): List<Download> {
        val downloads = fetchDatabaseManagerWrapper.get(downloadIds).filterNotNull()
        val resumedDownloads = mutableListOf<DownloadInfo>()
        downloads.forEach {
            if (!downloadManager.contains(it.id) && canResumeDownload(it)) {
                it.status = Status.QUEUED
                resumedDownloads.add(it)
            }
        }
        fetchDatabaseManagerWrapper.update(resumedDownloads)
        startPriorityQueueIfNotStarted()
        return resumedDownloads
    }

    override fun resumeAll(): List<Download> {
        return resumeDownloads(fetchDatabaseManagerWrapper.get().map { it.id })
    }

    override fun remove(ids: List<Int>): List<Download> {
        return removeDownloads(fetchDatabaseManagerWrapper.get(ids).filterNotNull())
    }

    override fun removeGroup(id: Int): List<Download> {
        return removeDownloads(fetchDatabaseManagerWrapper.getByGroup(id))
    }

    override fun removeAll(): List<Download> {
        return removeDownloads(fetchDatabaseManagerWrapper.get())
    }

    override fun removeAllWithStatus(status: Status): List<Download> {
        return removeDownloads(fetchDatabaseManagerWrapper.getByStatus(status))
    }

    override fun removeAllInGroupWithStatus(groupId: Int, statuses: List<Status>): List<Download> {
        return removeDownloads(fetchDatabaseManagerWrapper.getDownloadsInGroupWithStatus(groupId, statuses))
    }

    private fun removeDownloads(downloads: List<DownloadInfo>): List<Download> {
        cancelDownloadsIfDownloading(downloads)
        fetchDatabaseManagerWrapper.delete(downloads)
        downloads.forEach {
            it.status = Status.REMOVED
            fetchDatabaseManagerWrapper.delegate?.deleteTempFilesForDownload(it)
        }
        return downloads
    }

    override fun delete(ids: List<Int>): List<Download> {
        return deleteDownloads(fetchDatabaseManagerWrapper.get(ids).filterNotNull())
    }

    override fun deleteGroup(id: Int): List<Download> {
        return deleteDownloads(fetchDatabaseManagerWrapper.getByGroup(id))
    }

    override fun deleteAll(): List<Download> {
        return deleteDownloads(fetchDatabaseManagerWrapper.get())
    }

    override fun deleteAllWithStatus(status: Status): List<Download> {
        return deleteDownloads(fetchDatabaseManagerWrapper.getByStatus(status))
    }

    override fun deleteAllInGroupWithStatus(groupId: Int, statuses: List<Status>): List<Download> {
        return deleteDownloads(fetchDatabaseManagerWrapper.getDownloadsInGroupWithStatus(groupId, statuses))
    }

    private fun deleteDownloads(downloads: List<DownloadInfo>): List<Download> {
        cancelDownloadsIfDownloading(downloads)
        fetchDatabaseManagerWrapper.delete(downloads)
        downloads.forEach {
            it.status = Status.DELETED
            storageResolver.deleteFile(it.file)
            fetchDatabaseManagerWrapper.delegate?.deleteTempFilesForDownload(it)
        }
        return downloads
    }

    override fun cancel(ids: List<Int>): List<Download> {
        return cancelDownloads(fetchDatabaseManagerWrapper.get(ids).filterNotNull())
    }

    override fun cancelGroup(id: Int): List<Download> {
        return cancelDownloads(fetchDatabaseManagerWrapper.getByGroup(id))
    }

    override fun cancelAll(): List<Download> {
        return cancelDownloads(fetchDatabaseManagerWrapper.get())
    }

    private fun cancelDownloads(downloads: List<DownloadInfo>): List<Download> {
        cancelDownloadsIfDownloading(downloads)
        val cancelledDownloads = mutableListOf<DownloadInfo>()
        downloads.forEach {
            if (canCancelDownload(it)) {
                it.status = Status.CANCELLED
                it.error = defaultNoError
                cancelledDownloads.add(it)
            }
        }
        fetchDatabaseManagerWrapper.update(cancelledDownloads)
        return cancelledDownloads
    }

    override fun retry(ids: List<Int>): List<Download> {
        val downloadInfoList = fetchDatabaseManagerWrapper.get(ids).filterNotNull()
        val retryDownloads = mutableListOf<DownloadInfo>()
        downloadInfoList.forEach {
            if (canRetryDownload(it)) {
                it.status = Status.QUEUED
                it.error = defaultNoError
                retryDownloads.add(it)
            }
        }
        fetchDatabaseManagerWrapper.update(retryDownloads)
        startPriorityQueueIfNotStarted()
        return retryDownloads
    }

    override fun resetAutoRetryAttempts(downloadId: Int, retryDownload: Boolean): Download? {
        downloadManager.cancel(downloadId)
        val download = fetchDatabaseManagerWrapper.get(downloadId) ?: return null
        if (download.status == Status.DOWNLOADING || (retryDownload && canRetryDownload(download))) {
            download.status = Status.QUEUED
            download.error = defaultNoError
        }
        download.autoRetryAttempts = 0
        fetchDatabaseManagerWrapper.update(download)
        startPriorityQueueIfNotStarted()
        return download
    }

    override fun updateRequest(requestId: Int, newRequest: Request): Pair<Download, Boolean> {
        var oldDownloadInfo = fetchDatabaseManagerWrapper.get(requestId)
        if (oldDownloadInfo != null) {
            cancelDownloadsIfDownloading(listOf(oldDownloadInfo))
            oldDownloadInfo = fetchDatabaseManagerWrapper.get(requestId)
        }
        return if (oldDownloadInfo != null) {
            if (newRequest.file == oldDownloadInfo.file) {
                val newDownloadInfo = newRequest.toDownloadInfo(fetchDatabaseManagerWrapper.getNewDownloadInfoInstance())
                newDownloadInfo.namespace = namespace
                if (newRequest.url == oldDownloadInfo.url) newDownloadInfo.id = oldDownloadInfo.id
                if (newDownloadInfo.id != requestId && fetchDatabaseManagerWrapper.get(newDownloadInfo.id) != null) {
                    throw FetchException(UNIQUE_ID_DATABASE)
                }
                val copied = mutableListOf<File>()
                if (oldDownloadInfo.status == Status.DOWNLOADING) {
                    newDownloadInfo.status = Status.QUEUED
                    newDownloadInfo.error = defaultNoError
                } else {
                    newDownloadInfo.status = oldDownloadInfo.status
                    newDownloadInfo.error = oldDownloadInfo.error
                }
                try {
                    if (hasDownloadBytes(storageResolver, oldDownloadInfo)) {
                        inheritProgress(oldDownloadInfo, newDownloadInfo, copied)
                    } else if (newDownloadInfo.status == Status.COMPLETED) {
                        newDownloadInfo.status = if (newDownloadInfo.downloadOnEnqueue) Status.QUEUED else Status.ADDED
                    }
                    fetchDatabaseManagerWrapper.storeEnqueued(listOf(oldDownloadInfo), listOf(newDownloadInfo))
                } catch (failure: Exception) {
                    copied.forEach { it.delete() }
                    throw failure
                }
                if (oldDownloadInfo.id != newDownloadInfo.id) {
                    fetchDatabaseManagerWrapper.delegate?.deleteTempFilesForDownload(oldDownloadInfo)
                }
                listenerCoordinator.mainListener.onDeleted(oldDownloadInfo)
                startPriorityQueueIfNotStarted()
                return Pair(newDownloadInfo, true)
            } else {
                delete(listOf(requestId))
                val enqueuePair = enqueue(newRequest)
                Pair(enqueuePair.first, enqueuePair.second == Error.NONE)
            }
        } else {
            throw FetchException(REQUEST_DOES_NOT_EXIST)
        }
    }

    override fun renameCompletedDownloadFile(id: Int, newFileName: String): Download {
        val download = fetchDatabaseManagerWrapper.get(id)
                ?: throw FetchException(REQUEST_DOES_NOT_EXIST)
        if (download.status != Status.COMPLETED) {
            throw FetchException(FAILED_RENAME_FILE_ASSOCIATED_WITH_INCOMPLETE_DOWNLOAD)
        }
        val downloadWithFile = fetchDatabaseManagerWrapper.getByFile(newFileName)
        if (downloadWithFile != null) {
            throw FetchException(REQUEST_WITH_FILE_PATH_ALREADY_EXIST)
        }
        val copy = download.toDownloadInfo(fetchDatabaseManagerWrapper.getNewDownloadInfoInstance())
        copy.id = getUniqueId(download.url, newFileName)
        copy.file = newFileName
        val pair = fetchDatabaseManagerWrapper.insert(copy)
        if (!pair.second) {
            throw FetchException(FILE_CANNOT_BE_RENAMED)
        }
        val renamed = storageResolver.renameFile(download.file, newFileName)
        return if (!renamed) {
            fetchDatabaseManagerWrapper.delete(copy)
            throw FetchException(FILE_CANNOT_BE_RENAMED)
        } else {
            fetchDatabaseManagerWrapper.delete(download)
            pair.first
        }
    }

    override fun replaceExtras(id: Int, extras: Extras): Download {
        var downloadInfo = fetchDatabaseManagerWrapper.get(id)
        if (downloadInfo != null) {
            cancelDownloadsIfDownloading(listOf(downloadInfo))
            downloadInfo = fetchDatabaseManagerWrapper.get(id)
        }
        return if (downloadInfo != null) {
            if (downloadInfo.status == Status.DOWNLOADING) {
                downloadInfo.status = Status.QUEUED
                fetchDatabaseManagerWrapper.update(downloadInfo)
                priorityListProcessor.sendBackOffResetSignal()
            }
            val download = fetchDatabaseManagerWrapper.updateExtras(id, extras)
            download ?: throw FetchException(REQUEST_DOES_NOT_EXIST)
        } else {
            throw FetchException(REQUEST_DOES_NOT_EXIST)
        }
    }

    override fun getDownloads(): List<Download> {
        return fetchDatabaseManagerWrapper.get()
    }

    override fun getDownload(id: Int): Download? {
        return fetchDatabaseManagerWrapper.get(id)
    }

    override fun getDownloads(idList: List<Int>): List<Download> {
        return fetchDatabaseManagerWrapper.get(idList).filterNotNull()
    }

    override fun getDownloadsInGroup(id: Int): List<Download> {
        return fetchDatabaseManagerWrapper.getByGroup(id)
    }

    override fun getDownloadsWithStatus(status: Status): List<Download> {
        return fetchDatabaseManagerWrapper.getByStatus(status)
    }

    override fun getDownloadsWithStatus(statuses: List<Status>): List<Download> {
        return fetchDatabaseManagerWrapper.getByStatus(statuses)
    }

    override fun getDownloadsInGroupWithStatus(groupId: Int, statuses: List<Status>): List<Download> {
        return fetchDatabaseManagerWrapper.getDownloadsInGroupWithStatus(groupId, statuses)
    }

    override fun getDownloadsByRequestIdentifier(identifier: Long): List<Download> {
        return fetchDatabaseManagerWrapper.getDownloadsByRequestIdentifier(identifier)
    }

    override fun getAllGroupIds(): List<Int> {
        return fetchDatabaseManagerWrapper.getAllGroupIds()
    }

    override fun getDownloadsByTag(tag: String): List<Download> {
        return fetchDatabaseManagerWrapper.getDownloadsByTag(tag)
    }

    override fun getDownloadBlocks(id: Int): List<DownloadBlock> {
        val download = fetchDatabaseManagerWrapper.get(id)
        return if (download != null) {
            val fileTempDir = downloadManager.getDownloadFileTempDir(download)
            val fileSliceInfo = savedSliceLayout(download.id, fileTempDir, download.total) ?: FileSliceInfo(1, download.total)
            when {
                download.total < 1 -> listOf()
                fileSliceInfo.slicingCount < 2 -> {
                    val downloadBlockInfo = DownloadBlockInfo()
                    downloadBlockInfo.downloadId = download.id
                    downloadBlockInfo.blockPosition = 1
                    downloadBlockInfo.startByte = 0
                    downloadBlockInfo.endByte = download.total
                    downloadBlockInfo.downloadedBytes = download.downloaded
                    listOf(downloadBlockInfo)
                }
                else -> {
                    var counterBytes = 0L
                    val downloadBlocksList = mutableListOf<DownloadBlockInfo>()
                    for (position in 1..fileSliceInfo.slicingCount) {
                        if (counterBytes >= download.total) {
                            break
                        }
                        val startBytes = counterBytes
                        val endBytes = if (fileSliceInfo.slicingCount == position) {
                            download.total
                        } else {
                            minOf(counterBytes + fileSliceInfo.bytesPerFileSlice, download.total)
                        }
                        counterBytes = endBytes
                        val downloadBlockInfo = DownloadBlockInfo()
                        downloadBlockInfo.downloadId = download.id
                        downloadBlockInfo.blockPosition = position
                        downloadBlockInfo.startByte = startBytes
                        downloadBlockInfo.endByte = endBytes
                        downloadBlockInfo.downloadedBytes = getSavedDownloadedInfo(download.id, position, fileTempDir)
                        downloadBlocksList.add(downloadBlockInfo)
                    }
                    downloadBlocksList
                }
            }
        } else {
            return emptyList()
        }
    }

    override fun getContentLengthForRequest(request: Request, fromServer: Boolean): Long {
        val download = fetchDatabaseManagerWrapper.get(request.id)
        if (download != null && download.total > 0) {
            return download.total
        }
        return if (fromServer) {
            if (isFetchFileServerUrl(request.url)) {
                fileServerDownloader.getRequestContentLength(getServerRequestFromRequest(request))
            } else {
                httpDownloader.getRequestContentLength(getServerRequestFromRequest(request))
            }
        } else {
            -1L
        }
    }

    override fun getServerResponse(url: String, header: Map<String, String>?): Downloader.Response {
        val request = Request(url, "")
        header?.forEach {
            request.addHeader(it.key, it.value)
        }
        val serverRequest = getServerRequestFromRequest(request)
        val interruptMonitor = object : InterruptMonitor {
            override val isInterrupted: Boolean
                get() = false
        }
        if (isFetchFileServerUrl(request.url)) {
            val response = fileServerDownloader.execute(serverRequest, interruptMonitor)
            if (response != null) {
                val copy = copyDownloadResponseNoStream(response)
                fileServerDownloader.disconnect(response)
                return copy
            }
        } else {
            val response = httpDownloader.execute(serverRequest, interruptMonitor)
            if (response != null) {
                val copy = copyDownloadResponseNoStream(response)
                httpDownloader.disconnect(response)
                return copy
            }
        }
        throw IOException(RESPONSE_NOT_SUCCESSFUL)
    }

    override fun getFetchFileServerCatalog(request: Request): List<FileResource> {
        return fileServerDownloader.getFetchFileServerCatalog(getCatalogServerRequestFromRequest(request))
    }

    override fun close() {
        if (isTerminating) {
            return
        }
        isTerminating = true
        synchronized(listenerSet) {
            listenerSet.iterator().forEach {
                listenerCoordinator.removeListener(listenerId, it)
            }
            listenerSet.clear()
        }
        if (fetchNotificationManager != null) {
            listenerCoordinator.removeNotificationManager(fetchNotificationManager)
            listenerCoordinator.cancelOnGoingNotifications(fetchNotificationManager)
        }
        priorityListProcessor.stop()
        requeueInterruptedDownloads()
        priorityListProcessor.close()
        downloadManager.close()
        FetchModulesBuilder.removeNamespaceInstanceReference(namespace)
    }

    override fun setGlobalNetworkType(networkType: NetworkType) {
        priorityListProcessor.stop()
        requeueInterruptedDownloads()
        priorityListProcessor.globalNetworkType = networkType
        priorityListProcessor.start()
    }

    override fun setDownloadConcurrentLimit(downloadConcurrentLimit: Int) {
        priorityListProcessor.stop()
        requeueInterruptedDownloads()
        downloadManager.concurrentLimit = downloadConcurrentLimit
        priorityListProcessor.downloadConcurrentLimit = downloadConcurrentLimit
        priorityListProcessor.start()
    }

    private fun requeueInterruptedDownloads() {
        val stopped = fetchDatabaseManagerWrapper.getByStatus(Status.DOWNLOADING)
                .filterNot { downloadManager.contains(it.id) }
        stopped.forEach { it.status = Status.QUEUED }
        if (stopped.isNotEmpty()) fetchDatabaseManagerWrapper.update(stopped)
    }

    override fun enableLogging(enabled: Boolean) {
        logger.d("Enable logging - $enabled")
        logger.enabled = enabled
    }

    override fun addListener(listener: FetchListener, notify: Boolean, autoStart: Boolean) {
        synchronized(listenerSet) {
            listenerSet.add(listener)
        }
        listenerCoordinator.addListener(listenerId, listener)
        if (notify) {
            val downloads = fetchDatabaseManagerWrapper.get()
            downloads.forEach {
                uiHandler.post {
                    when (it.status) {
                        Status.COMPLETED -> {
                            listener.onCompleted(it)
                        }
                        Status.FAILED -> {
                            listener.onError(it, it.error, null)
                        }
                        Status.CANCELLED -> {
                            listener.onCancelled(it)
                        }
                        Status.DELETED -> {
                            listener.onDeleted(it)
                        }
                        Status.PAUSED -> {
                            listener.onPaused(it)
                        }
                        Status.QUEUED -> {
                            listener.onQueued(it, false)
                        }
                        Status.REMOVED -> {
                            listener.onRemoved(it)
                        }
                        Status.DOWNLOADING -> {
                        }
                        Status.ADDED -> {
                            listener.onAdded(it)
                        }
                        Status.NONE -> {
                        }
                    }
                }
            }
        }
        logger.d("Added listener $listener")
        if (autoStart) {
            startPriorityQueueIfNotStarted()
        }
    }

    override fun removeListener(listener: FetchListener) {
        synchronized(listenerSet) {
            val iterator = listenerSet.iterator()
            while (iterator.hasNext()) {
                val fetchListener = iterator.next()
                if (fetchListener == listener) {
                    iterator.remove()
                    logger.d("Removed listener $listener")
                    break
                }
            }
            listenerCoordinator.removeListener(listenerId, listener)
        }
    }

    override fun getListenerSet(): Set<FetchListener> {
        return synchronized(listenerSet) {
            listenerSet.toSet()
        }
    }

    override fun hasActiveDownloads(includeAddedDownloads: Boolean): Boolean {
        if (Thread.currentThread() == Looper.getMainLooper().thread) {
            throw FetchException(BLOCKING_CALL_ON_UI_THREAD)
        }
        return fetchDatabaseManagerWrapper.getPendingCount(includeAddedDownloads) > 0
    }

    override fun getPendingCount(): Long {
        return fetchDatabaseManagerWrapper.getPendingCount(false)
    }

    private fun cancelDownloadsIfDownloading(downloads: List<DownloadInfo>) {
        for (download in downloads) {
            downloadManager.cancel(download.id)
        }
    }

    private fun startPriorityQueueIfNotStarted() {
        priorityListProcessor.sendBackOffResetSignal()
        if (priorityListProcessor.isStopped && !isTerminating) {
            priorityListProcessor.start()
        }
        if (priorityListProcessor.isPaused && !isTerminating) {
            priorityListProcessor.resume()
        }
    }

    override fun getFetchGroup(id: Int): FetchGroup {
        return groupInfoProvider.getGroupInfo(id, Reason.OBSERVER_ATTACHED)
    }

    override fun addFetchObserversForDownload(downloadId: Int, vararg fetchObservers: FetchObserver<Download>) {
        listenerCoordinator.addFetchObserversForDownload(downloadId, *fetchObservers)
    }

    override fun removeFetchObserversForDownload(downloadId: Int, vararg fetchObservers: FetchObserver<Download>) {
        listenerCoordinator.removeFetchObserversForDownload(downloadId, *fetchObservers)
    }

}