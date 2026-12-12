package com.tonyodev.fetch2.fetch

import com.tonyodev.fetch2core.isUriPath

import android.content.Context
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
import java.lang.ref.WeakReference
import java.util.*

/**
 * This handlerWrapper class handles all tasks and operations of Fetch.
 * */
class FetchHandlerImpl @JvmOverloads constructor(private val namespace: String,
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
                       private val createFileOnEnqueue: Boolean,
                       /** Identifies this instance's listeners in the shared ListenerCoordinator. */
                       private val listenerId: Int = UUID.randomUUID().hashCode(),
                       /** Shared by every instance on the namespace. Holds whether the app froze the queue. */
                       private val liveSettings: LiveSettings = LiveSettings(namespace),
                       /** Used to read a content:// destination back. Without it such files are never read. */
                       private val context: Context? = null) : FetchHandler {

    private val listenerSet = mutableSetOf<FetchListener>()
    /** Observers attached through this instance, so close() can release them from the shared coordinator. */
    private val attachedObservers = mutableListOf<Pair<Int, WeakReference<FetchObserver<Download>>>>()

    /**
     * Files INCREMENT_FILE_NAME reserved on disk for the enqueue in progress. They are deleted again when
     * that enqueue fails, otherwise each failure left an empty "file (n).ext" behind. Namespace thread only.
     */
    private val reservedFiles = mutableListOf<String>()
    /** Slice and staged files copied to a replacement download's id by an enqueue that has not been stored yet. */
    private val copiedProgressFiles = mutableListOf<File>()

    @Volatile
    private var isTerminating = false

    override fun init() {
        if (fetchNotificationManager != null && listenerCoordinator.addNotificationManager(fetchNotificationManager)) {
            // Re-register in case an earlier instance released this manager (and unregistered its receiver).
            // DefaultFetchNotificationManager makes this a no-op when it is already registered.
            fetchNotificationManager.registerBroadcastReceiver()
        }
        try {
            fetchDatabaseManagerWrapper.sanitizeOnFirstEntry()
        } catch (e: Exception) {
            // This runs on the namespace thread with no caller to report to. Thrown from here, a database
            // error would crash the app. The clean-up is tried again by the next instance on the namespace,
            // and later calls report their own database errors through their callbacks.
            logger.e("Fetch could not clean up the database on startup", e)
        }
        // The queue is shared by every instance on this namespace. If another instance froze it, a new
        // instance must not un-freeze it; only unfreeze() does that.
        if (autoStart && !priorityListProcessor.isPaused) {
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
        val downloadInfos = mutableListOf<DownloadInfo>()
        val existingUpdates = mutableListOf<DownloadInfo>()
        val results = mutableListOf<Pair<DownloadInfo, Boolean>>()
        // The batch succeeds or fails as a whole, so reject it before any request is prepared. Preparing has
        // side effects (REPLACE_EXISTING deletes the existing download and its file), and they used to be
        // applied for the requests ahead of the one that failed.
        val files = mutableSetOf<String>()
        requests.forEach {
            val isDuplicate = it.enqueueAction != EnqueueAction.INCREMENT_FILE_NAME && !files.add(it.file)
            if (isDuplicate || (it.enqueueAction == EnqueueAction.DO_NOT_ENQUEUE_IF_EXISTING
                            && fetchDatabaseManagerWrapper.getByFile(it.file) != null)) {
                throw FetchException(REQUEST_WITH_FILE_PATH_ALREADY_EXIST)
            }
        }
        reservedFiles.clear()
        copiedProgressFiles.clear()
        try {
            enqueueBatch(requests, downloadInfos, existingUpdates, results)
        } catch (e: Exception) {
            deleteReservedFiles()
            throw e
        }
        startPriorityQueueIfNotStarted()
        return results
    }

    private fun enqueueBatch(requests: List<Request>,
                             downloadInfos: MutableList<DownloadInfo>,
                             existingUpdates: MutableList<DownloadInfo>,
                             results: MutableList<Pair<DownloadInfo, Boolean>>) {
        requests.forEach {
            val downloadInfo = it.toDownloadInfo(fetchDatabaseManagerWrapper.getNewDownloadInfoInstance())

            downloadInfo.namespace = namespace
            val existing = prepareDownloadInfoForEnqueue(downloadInfo)
            if (downloadInfo.status != Status.COMPLETED) {
                downloadInfo.status = if (it.downloadOnEnqueue) {
                    Status.QUEUED
                } else {
                    Status.ADDED
                }
                if (!existing) {
                    downloadInfos.add(downloadInfo)
                } else {
                    existingUpdates.add(downloadInfo)
                }
            } else {
                results.add(Pair(downloadInfo, true))
            }
        }
        if (downloadInfos.isNotEmpty()) {
            results.addAll(fetchDatabaseManagerWrapper.insert(downloadInfos))
            // The reserved files now belong to inserted downloads.
            reservedFiles.clear()
            copiedProgressFiles.clear()
        }
        if (existingUpdates.isNotEmpty()) {
            fetchDatabaseManagerWrapper.update(existingUpdates)
            existingUpdates.forEach { results.add(Pair(it, true)) }
        }
    }

    private fun deleteReservedFiles() {
        reservedFiles.forEach {
            try {
                storageResolver.deleteFile(it)
            } catch (e: Exception) {
                logger.e("Failed to delete reserved file $it", e)
            }
        }
        reservedFiles.clear()
        copiedProgressFiles.forEach { it.delete() }
        copiedProgressFiles.clear()
    }

    /**
     * Carries the saved progress of [old] over to [new], which replaces it for the same file, and returns
     * whether it did. Progress made against one url is only valid for another when both name the same
     * resource: same scheme, host and path (signed query parameters may be renewed) and a strong ETag that
     * the resume request can validate with If-Range. Slice and staged files are named after the download
     * id, so they are copied to the new id; [copied] collects them for cleanup if storing [new] fails.
     */
    private fun inheritProgress(old: DownloadInfo, new: DownloadInfo, copied: MutableList<File>): Boolean {
        if (old.url != new.url && old.status != Status.COMPLETED) {
            val before = Uri.parse(old.url)
            val after = Uri.parse(new.url)
            if (old.entityTag == null || before.scheme != after.scheme
                    || before.encodedAuthority != after.encodedAuthority || before.encodedPath != after.encodedPath) {
                return false
            }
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
                it.copyTo(file, overwrite = true)
            }
        }
        return true
    }

    private fun enqueueRequests(requests: List<Request>): List<Pair<Download, Error>> {
        val results = mutableListOf<Pair<Download, Error>>()
        requests.forEach {
            val downloadInfo = it.toDownloadInfo(fetchDatabaseManagerWrapper.getNewDownloadInfoInstance())
            downloadInfo.namespace = namespace
            reservedFiles.clear()
            copiedProgressFiles.clear()
            try {
                val existing = prepareDownloadInfoForEnqueue(downloadInfo)
                if (downloadInfo.status != Status.COMPLETED) {
                    downloadInfo.status = if (it.downloadOnEnqueue) {
                        Status.QUEUED
                    } else {
                        Status.ADDED
                    }
                    if (!existing) {
                        val downloadPair = fetchDatabaseManagerWrapper.insert(downloadInfo)
                        reservedFiles.clear()
                        copiedProgressFiles.clear()
                        logger.d("Enqueued download ${downloadPair.first}")
                        results.add(Pair(downloadPair.first, Error.NONE))
                        startPriorityQueueIfNotStarted()
                    } else {
                        fetchDatabaseManagerWrapper.update(downloadInfo)
                        logger.d("Updated download $downloadInfo")
                        results.add(Pair(downloadInfo, Error.NONE))
                    }
                } else {
                    results.add(Pair(downloadInfo, Error.NONE))
                }
                if (prioritySort == PrioritySort.DESC && !downloadManager.canAccommodateNewDownload()
                        && !liveSettings.isQueueFrozen) {
                    // Interrupts the running downloads so the newest request goes first. They must go back to
                    // QUEUED, or they stay DOWNLOADING with no worker and are never picked up again.
                    requeueActiveDownloadsAfter { priorityListProcessor.pause() }
                }
            } catch (e: Exception) {
                deleteReservedFiles()
                val error = getErrorFromThrowable(e)
                error.throwable = e
                results.add(Pair(downloadInfo, error))
            }
        }
        startPriorityQueueIfNotStarted()
        return results
    }

    private fun prepareDownloadInfoForEnqueue(downloadInfo: DownloadInfo): Boolean {
        // Reject before touching anything: cancelling first interrupted the download already running for
        // this file even though this enqueue was going to be refused.
        if (downloadInfo.enqueueAction == EnqueueAction.DO_NOT_ENQUEUE_IF_EXISTING
                && fetchDatabaseManagerWrapper.getByFile(downloadInfo.file) != null) {
            throw FetchException(REQUEST_WITH_FILE_PATH_ALREADY_EXIST)
        }
        // Only actions that change the existing download may interrupt it. INCREMENT_FILE_NAME gets a new file
        // (and id), so the download already running for the original path must keep going.
        val modifiesExisting = downloadInfo.enqueueAction == EnqueueAction.UPDATE_ACCORDINGLY
                || downloadInfo.enqueueAction == EnqueueAction.REPLACE_EXISTING
        if (modifiesExisting) {
            cancelDownloadsIfDownloading(listOf(downloadInfo))
        }
        var existingDownload = fetchDatabaseManagerWrapper.getByFile(downloadInfo.file)
        if (existingDownload == null) {
            if (downloadInfo.enqueueAction != EnqueueAction.INCREMENT_FILE_NAME) {
                if (createFileOnEnqueue) {
                    storageResolver.createFile(downloadInfo.file)
                }
            }
        } else if (modifiesExisting) {
            cancelDownloadsIfDownloading(listOf(existingDownload))
            existingDownload = fetchDatabaseManagerWrapper.getByFile(downloadInfo.file)
            if (existingDownload != null && existingDownload.status == Status.DOWNLOADING) {
                existingDownload.status = Status.QUEUED
                try {
                    fetchDatabaseManagerWrapper.update(existingDownload)
                } catch (e: Exception) {
                    logger.e(e.message ?: "", e)
                }
            } else if (existingDownload?.status == Status.COMPLETED
                    && downloadInfo.enqueueAction == EnqueueAction.UPDATE_ACCORDINGLY) {
                if (!storageResolver.fileExists(existingDownload.file)) {
                    try {
                        fetchDatabaseManagerWrapper.delete(existingDownload)
                    } catch (e: Exception) {
                        logger.e(e.message ?: "", e)
                    }
                    existingDownload = null
                    if (createFileOnEnqueue) {
                        storageResolver.createFile(downloadInfo.file)
                    }
                }
            }
        }
        return when (downloadInfo.enqueueAction) {
            EnqueueAction.UPDATE_ACCORDINGLY -> {
                if (existingDownload != null && existingDownload.id != downloadInfo.id) {
                    // Same file, different url. Download ids are derived from url + file, so updating would
                    // match no row. Replace the old entry, keeping the file. The new url starts from scratch
                    // unless it is the same resource with a renewed query (see inheritProgress).
                    val inherited = existingDownload.status != Status.COMPLETED
                            && hasDownloadBytes(storageResolver, existingDownload)
                            && inheritProgress(existingDownload, downloadInfo, copiedProgressFiles)
                    fetchDatabaseManagerWrapper.delete(existingDownload)
                    fetchDatabaseManagerWrapper.delegate?.deleteTempFilesForDownload(existingDownload)
                    notifyReplaced(existingDownload)
                    if (!inherited) {
                        downloadInfo.downloaded = 0L
                        downloadInfo.total = -1L
                    }
                    downloadInfo.error = defaultNoError
                    false
                } else if (existingDownload != null) {
                    downloadInfo.downloaded = existingDownload.downloaded
                    downloadInfo.total = existingDownload.total
                    downloadInfo.entityTag = existingDownload.entityTag
                    downloadInfo.error = existingDownload.error
                    downloadInfo.status = existingDownload.status
                    if (downloadInfo.status != Status.COMPLETED) {
                        downloadInfo.status = Status.QUEUED
                        downloadInfo.error = defaultNoError
                    }
                    // A completed download counts as gone when its file is missing, and also when the file is
                    // there but empty: an app writing to a document has to create it before it enqueues, so
                    // after the old document was deleted an empty one is all that exists.
                    val fileIsGone = downloadInfo.status == Status.COMPLETED
                            && (!storageResolver.fileExists(downloadInfo.file)
                            || downloadInfo.total > 0 && isStoredFileEmpty(context, storageResolver, downloadInfo))
                    if (fileIsGone) {
                        if (createFileOnEnqueue && !storageResolver.fileExists(downloadInfo.file)) {
                            storageResolver.createFile(downloadInfo.file)
                        }
                        downloadInfo.downloaded = 0L
                        downloadInfo.total = -1L
                        downloadInfo.status = Status.QUEUED
                        downloadInfo.error = defaultNoError
                    }
                    true
                } else {
                    false
                }
            }
            EnqueueAction.DO_NOT_ENQUEUE_IF_EXISTING -> {
                if (existingDownload != null) {
                    throw FetchException(REQUEST_WITH_FILE_PATH_ALREADY_EXIST)
                } else {
                    false
                }
            }
            EnqueueAction.REPLACE_EXISTING -> {
                // A content:// document (SAF, MediaStore) can't be recreated once deleted, so the download that
                // follows failed with FileNotFoundException. Keep the document; it is overwritten and trimmed
                // to the new size when the download completes.
                val deleteFile = !isUriPath(downloadInfo.file) || Uri.parse(downloadInfo.file).scheme == "file"
                if (existingDownload != null) {
                    deleteDownloads(listOf(existingDownload), deleteFile)
                    if (existingDownload.id != downloadInfo.id) {
                        notifyReplaced(existingDownload)
                    }
                }
                deleteDownloads(listOf(downloadInfo), deleteFile)
                if (deleteFile && createFileOnEnqueue) {
                    // The deletes above removed the file, including the one created earlier in this call.
                    storageResolver.createFile(downloadInfo.file)
                }
                return false
            }
            EnqueueAction.INCREMENT_FILE_NAME -> {
                // The resolver reserves a free name (e.g. "file (1).ext") on disk. It must run even when
                // createFileOnEnqueue is off, otherwise the existing file is overwritten.
                downloadInfo.file = reserveIncrementedFile(downloadInfo.file)
                downloadInfo.id = getUniqueId(downloadInfo.url, downloadInfo.file)
                false
            }
        }
    }

    /**
     * Reserves a free name for [file] on disk and returns it. The resolver only looks at the disk, so it
     * handed back a name that another download owns when that download's file was not there (not created
     * on enqueue, or deleted by the user), and the insert then failed on the unique file column. Names
     * owned by a download are held as placeholders until a free one is found.
     */
    private fun reserveIncrementedFile(file: String): String {
        // Only plain files get a new name. For a content:// uri the resolver hands back the same document,
        // which existed before this enqueue, so it is never a placeholder and never cleaned up.
        if (isUriPath(file) && Uri.parse(file).scheme != "file") {
            return storageResolver.createFile(file, true)
        }
        val placeholders = mutableListOf<Pair<String, Status>>()
        var candidate = storageResolver.createFile(file, true)
        var owner = fetchDatabaseManagerWrapper.getByFile(candidate)
        while (owner != null && placeholders.none { it.first == candidate }
                && placeholders.size < MAX_INCREMENT_ATTEMPTS) {
            placeholders.add(Pair(candidate, owner.status))
            candidate = storageResolver.createFile(file, true)
            owner = fetchDatabaseManagerWrapper.getByFile(candidate)
        }
        placeholders.filter { it.first != candidate }.forEach { (placeholder, ownerStatus) ->
            // A download that is queued or running may have opened the placeholder already. Deleting it
            // would leave that download writing to a file that is no longer on disk, so it keeps the
            // (empty) file, which it was about to create anyway.
            if (ownerStatus != Status.QUEUED && ownerStatus != Status.DOWNLOADING && ownerStatus != Status.ADDED) {
                try {
                    storageResolver.deleteFile(placeholder)
                } catch (e: Exception) {
                    logger.e("Failed to delete placeholder file $placeholder", e)
                }
            }
        }
        if (owner == null) {
            reservedFiles.add(candidate)
        }
        return candidate
    }

    /** Tells listeners that [download] is gone because an enqueue replaced it with a download of another id. */
    private fun notifyReplaced(download: DownloadInfo) {
        download.status = Status.DELETED
        listenerCoordinator.mainListener.onDeleted(download)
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
            // Drop the old record only. The file on disk is the completed download being registered.
            cancelDownloadsIfDownloading(listOf(existingDownload))
            fetchDatabaseManagerWrapper.delete(existingDownload)
            fetchDatabaseManagerWrapper.delegate?.deleteTempFilesForDownload(existingDownload)
            if (existingDownload.id != downloadInfo.id) {
                notifyReplaced(existingDownload)
            }
        }
    }

    override fun pause(ids: List<Int>): List<Download> {
        return pauseDownloads(fetchDatabaseManagerWrapper.get(ids).filterNotNull())
    }

    override fun pausedGroup(id: Int): List<Download> {
        return pauseDownloads(fetchDatabaseManagerWrapper.getByGroup(id))
    }

    private fun pauseDownloads(downloadInfoList: List<DownloadInfo>): List<Download> {
        val downloads = cancelDownloadsAndRefresh(downloadInfoList)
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
        liveSettings.isQueueFrozen = true
        liveSettings.queueFreezeOwner = this
        requeueActiveDownloadsAfter {
            priorityListProcessor.pause()
            downloadManager.cancelAll()
        }
    }

    /**
     * Runs [stopAction], which interrupts running downloads, then moves those downloads back to QUEUED.
     * Interrupted downloaders don't write to the database, so without this they stay DOWNLOADING forever:
     * the priority queue only picks QUEUED downloads and resume() rejects DOWNLOADING ones.
     * The ids must be read before [stopAction] because cancelling clears the download manager's map.
     */
    private fun requeueActiveDownloadsAfter(stopAction: () -> Unit) {
        val ids = downloadManager.getActiveDownloadsIds()
        stopAction()
        if (ids.isNotEmpty()) {
            val downloads = fetchDatabaseManagerWrapper.get(ids).filterNotNull().filter { it.status == Status.DOWNLOADING }
            downloads.forEach {
                it.status = Status.QUEUED
                it.error = defaultNoError
            }
            fetchDatabaseManagerWrapper.update(downloads)
            // Tell listeners and the notification manager, which otherwise keep showing "Downloading".
            downloads.forEach { listenerCoordinator.mainListener.onQueued(it, false) }
        }
    }

    override fun unfreeze() {
        liveSettings.isQueueFrozen = false
        liveSettings.queueFreezeOwner = null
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

    private fun deleteDownloads(downloads: List<DownloadInfo>, deleteFiles: Boolean = true): List<Download> {
        cancelDownloadsIfDownloading(downloads)
        fetchDatabaseManagerWrapper.delete(downloads)
        downloads.forEach {
            it.status = Status.DELETED
            // The rows are already gone. A resolver that throws for one file must not leave the rest of the
            // list with their files and temp files on disk.
            try {
                if (deleteFiles) {
                    storageResolver.deleteFile(it.file)
                }
            } catch (e: Exception) {
                logger.e("Failed to delete file for $it", e)
            }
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

    private fun cancelDownloads(downloadInfoList: List<DownloadInfo>): List<Download> {
        val downloads = cancelDownloadsAndRefresh(downloadInfoList)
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
        val download = fetchDatabaseManagerWrapper.get(downloadId)?.let { cancelDownloadsAndRefresh(listOf(it)).firstOrNull() }
        if (download != null) {
            if ((retryDownload && canRetryDownload(download)) || download.status == Status.DOWNLOADING) {
                // A running download was just interrupted and its worker won't write again; writing back
                // DOWNLOADING left it stuck with no worker.
                download.status = Status.QUEUED
                download.error = defaultNoError
            }
            download.autoRetryAttempts = 0
            fetchDatabaseManagerWrapper.update(download)
            startPriorityQueueIfNotStarted()
        }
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
                // Keep the download's place in the queue.
                newDownloadInfo.created = oldDownloadInfo.created
                // Progress only carries over to a url that names the same resource. Resuming another
                // resource at the old offset mixed two files into one.
                val inherited = hasDownloadBytes(storageResolver, oldDownloadInfo)
                        && inheritProgress(oldDownloadInfo, newDownloadInfo, copied)
                if (!inherited && newDownloadInfo.status == Status.COMPLETED) {
                    newDownloadInfo.status = if (newDownloadInfo.downloadOnEnqueue) Status.QUEUED else Status.ADDED
                    newDownloadInfo.error = defaultNoError
                }
                try {
                    fetchDatabaseManagerWrapper.storeEnqueued(listOf(oldDownloadInfo), listOf(newDownloadInfo))
                } catch (failure: Exception) {
                    copied.forEach { it.delete() }
                    throw failure
                }
                if (newDownloadInfo.id != oldDownloadInfo.id) {
                    // A new url gives a new id, and slice and staged files are named after the id. Nothing
                    // would ever read or delete the old ones.
                    fetchDatabaseManagerWrapper.delegate?.deleteTempFilesForDownload(oldDownloadInfo)
                }
                listenerCoordinator.mainListener.onDeleted(oldDownloadInfo)
                startPriorityQueueIfNotStarted()
                return Pair(newDownloadInfo, true)
            } else {
                // Enqueue the new request first. Deleting first destroyed the old download (and its file) even
                // when the new request was then rejected, and the failure was reported as success.
                val enqueuePair = enqueue(newRequest)
                if (enqueuePair.second != Error.NONE) {
                    throw enqueuePair.second.throwable ?: FetchException(enqueuePair.second.name)
                }
                deleteDownloads(listOf(oldDownloadInfo))
                listenerCoordinator.mainListener.onDeleted(oldDownloadInfo)
                Pair(enqueuePair.first, true)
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
        // Rename first: for SAF documents (#591) only the provider knows the new uri, and the download's id
        // and file must be built from it.
        val newFile = storageResolver.renameFileAndGetNewPath(download.file, newFileName)
                ?: throw FetchException(FILE_CANNOT_BE_RENAMED)
        val copy = download.toDownloadInfo(fetchDatabaseManagerWrapper.getNewDownloadInfoInstance())
        copy.id = getUniqueId(download.url, newFile)
        copy.file = newFile
        val inserted = (newFile == newFileName || fetchDatabaseManagerWrapper.getByFile(newFile) == null)
                && fetchDatabaseManagerWrapper.insert(copy).second
        if (!inserted) {
            // Put the file back so it still matches the existing record.
            try {
                storageResolver.renameFileAndGetNewPath(newFile, download.file)
            } catch (e: Exception) {
                logger.e("Could not restore the name of ${download.file}", e)
            }
            throw FetchException(FILE_CANNOT_BE_RENAMED)
        }
        fetchDatabaseManagerWrapper.delete(download)
        return fetchDatabaseManagerWrapper.get(copy.id) ?: copy
    }

    override fun replaceExtras(id: Int, extras: Extras): Download {
        var downloadInfo = fetchDatabaseManagerWrapper.get(id)
        if (downloadInfo != null) {
            cancelDownloadsIfDownloading(listOf(downloadInfo))
            downloadInfo = fetchDatabaseManagerWrapper.get(id)
        }
        return if (downloadInfo != null) {
            val download = fetchDatabaseManagerWrapper.updateExtras(id, extras)
                    ?: throw FetchException(REQUEST_DOES_NOT_EXIST)
            if (download.status == Status.DOWNLOADING) {
                // The cancel above interrupted the worker, which won't write again. Re-queue so the download
                // continues instead of staying DOWNLOADING forever.
                download.status = Status.QUEUED
                download.error = defaultNoError
                fetchDatabaseManagerWrapper.update(download)
                listenerCoordinator.mainListener.onQueued(download, false)
                startPriorityQueueIfNotStarted()
            }
            download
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
        // Observers live in the coordinator shared by the namespace. Without this they kept receiving
        // updates through other instances, and could not be removed once this instance was closed.
        synchronized(attachedObservers) {
            attachedObservers.forEach { (downloadId, reference) ->
                reference.get()?.let { listenerCoordinator.removeFetchObserversForDownload(downloadId, it) }
            }
            attachedObservers.clear()
        }
        if (fetchNotificationManager != null && listenerCoordinator.removeNotificationManager(fetchNotificationManager)) {
            listenerCoordinator.cancelOnGoingNotifications(fetchNotificationManager)
            // It was registered when the manager was created and nothing ever unregistered it.
            fetchNotificationManager.unregisterBroadcastReceiver()
        }
        // The freeze flag is shared by the namespace. An instance that froze the queue and closed without
        // unfreezing would leave the other instances with a queue nothing they do can start.
        if (liveSettings.queueFreezeOwner === this) {
            unfreeze()
        }
        // The queue and download manager are shared by every instance on this namespace. They are stopped
        // (and interrupted downloads re-queued) when the last instance releases the namespace.
        FetchModulesBuilder.removeNamespaceInstanceReference(namespace)
    }

    override fun setGlobalNetworkType(networkType: NetworkType) {
        requeueActiveDownloadsAfter { priorityListProcessor.stop() }
        priorityListProcessor.globalNetworkType = networkType
        restartPriorityQueue()
    }

    override fun setDownloadConcurrentLimit(downloadConcurrentLimit: Int) {
        requeueActiveDownloadsAfter { priorityListProcessor.stop() }
        downloadManager.concurrentLimit = downloadConcurrentLimit
        priorityListProcessor.downloadConcurrentLimit = downloadConcurrentLimit
        restartPriorityQueue()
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
                    // The listener may have been removed before this runs. Callers usually tear down UI right
                    // after removeListener, so skip the replay like every other posted callback does.
                    if (!listenerCoordinator.isRegistered(listenerId, listener)) {
                        return@post
                    }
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

    /**
     * Interrupts the workers of [downloads] and returns rows that are safe to change and write back.
     * A worker can finish between the moment a row was read and the moment it is interrupted. Writing the
     * older row back then turned a COMPLETED download into PAUSED or CANCELLED, so rows that had a worker
     * are read again once it can no longer write.
     */
    private fun cancelDownloadsAndRefresh(downloads: List<DownloadInfo>): List<DownloadInfo> {
        cancelDownloadsIfDownloading(downloads)
        if (downloads.none { it.status == Status.DOWNLOADING }) {
            return downloads
        }
        val refreshed = fetchDatabaseManagerWrapper.get(downloads.map { it.id }).filterNotNull().associateBy { it.id }
        return downloads.mapNotNull { if (it.status == Status.DOWNLOADING) refreshed[it.id] else it }
    }

    /** Starts the queue again after a settings change stopped it, unless the app froze it. */
    private fun restartPriorityQueue() {
        if (liveSettings.isQueueFrozen) {
            priorityListProcessor.pause()
        } else {
            priorityListProcessor.start()
        }
    }

    private fun startPriorityQueueIfNotStarted() {
        // freeze() holds the queue until unfreeze(). Enqueue, resume, retry and the like used to restart it.
        if (liveSettings.isQueueFrozen) {
            return
        }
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
        synchronized(attachedObservers) {
            attachedObservers.removeAll { it.second.get() == null }
            fetchObservers.forEach { attachedObservers.add(Pair(downloadId, WeakReference(it))) }
        }
        listenerCoordinator.addFetchObserversForDownload(downloadId, *fetchObservers)
    }

    override fun removeFetchObserversForDownload(downloadId: Int, vararg fetchObservers: FetchObserver<Download>) {
        synchronized(attachedObservers) {
            attachedObservers.removeAll { entry ->
                val observer = entry.second.get()
                observer == null || (entry.first == downloadId && fetchObservers.any { it === observer })
            }
        }
        listenerCoordinator.removeFetchObserversForDownload(downloadId, *fetchObservers)
    }

}

private const val MAX_INCREMENT_ATTEMPTS = 1000
