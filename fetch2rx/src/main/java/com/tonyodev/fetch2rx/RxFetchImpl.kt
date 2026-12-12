package com.tonyodev.fetch2rx

import android.os.Handler
import com.tonyodev.fetch2.*
import com.tonyodev.fetch2.database.DownloadInfo
import com.tonyodev.fetch2.exception.FetchException
import com.tonyodev.fetch2.fetch.FetchHandler
import com.tonyodev.fetch2.fetch.FetchModulesBuilder.Modules
import com.tonyodev.fetch2.fetch.ListenerCoordinator
import com.tonyodev.fetch2.Status
import com.tonyodev.fetch2.database.FetchDatabaseManagerWrapper
import com.tonyodev.fetch2.util.ActiveDownloadInfo
import com.tonyodev.fetch2.util.DEFAULT_ENABLE_LISTENER_AUTOSTART_ON_ATTACHED
import com.tonyodev.fetch2.util.DEFAULT_ENABLE_LISTENER_NOTIFY_ON_ATTACHED
import com.tonyodev.fetch2.util.toDownloadInfo
import com.tonyodev.fetch2core.*
import com.tonyodev.fetch2rx.util.toConvertible
import io.reactivex.Flowable
import io.reactivex.android.schedulers.AndroidSchedulers

open class RxFetchImpl @JvmOverloads constructor(override val namespace: String,
                       override val fetchConfiguration: FetchConfiguration,
                       private val handlerWrapper: HandlerWrapper,
                       private val uiHandler: Handler,
                       private val fetchHandler: FetchHandler,
                       private val logger: Logger,
                       private val listenerCoordinator: ListenerCoordinator,
                       private val fetchDatabaseManagerWrapper: FetchDatabaseManagerWrapper,
                       /** This instance's id in the shared ListenerCoordinator, or null with a custom FetchHandler. */
                       private val listenerId: Int? = null) : RxFetch {

    // Listener adds that were requested but have not run on the namespace thread yet. Guarded by lock.
    private val pendingListenerAdds = java.util.IdentityHashMap<FetchListener, Any>()

    private val scheduler = AndroidSchedulers.from(handlerWrapper.getLooper())
    private val uiScheduler = AndroidSchedulers.mainThread()
    private val lock = Object()
    @Volatile
    private var closed = false
    override val isClosed: Boolean
        get() {
            synchronized(lock) {
                return closed
            }
        }
    // Mutated on the namespace thread and iterated on the main thread, so it must be safe to read while
    // it changes (a plain set threw ConcurrentModificationException).
    private val activeDownloadsSet = java.util.concurrent.CopyOnWriteArraySet<ActiveDownloadInfo>()
    private val activeDownloadsRunnable = Runnable {
        if (!isClosed) {
            val hasActiveDownloadsAdded = fetchHandler.hasActiveDownloads(true)
            val hasActiveDownloads = fetchHandler.hasActiveDownloads(false)
            uiHandler.post {
                if (!isClosed) {
                    val snapshot = synchronized(activeDownloadsSet) {
                        activeDownloadsSet.toList()
                    }
                    for (activeDownloadInfo in snapshot) {
                        val hasActive = if (activeDownloadInfo.includeAddedDownloads) hasActiveDownloadsAdded else hasActiveDownloads
                        activeDownloadInfo.fetchObserver.onChanged(hasActive, Reason.REPORTING)
                    }
                }
                if (!isClosed) {
                    registerActiveDownloadsRunnable()
                }
            }
        }
    }

    init {
        handlerWrapper.post {
            fetchHandler.init()
        }
        registerActiveDownloadsRunnable()
    }

    private fun registerActiveDownloadsRunnable() {
        handlerWrapper.postDelayed(activeDownloadsRunnable, fetchConfiguration.activeDownloadsCheckInterval)
    }

    private fun <T : Any> executeOnScheduler(useWorkerScheduler: Boolean = false, action: () -> T): Convertible<T> {
        return synchronized(lock) {
            throwExceptionIfClosed()
            Flowable.defer {
                synchronized(lock) {
                    throwExceptionIfClosed()
                }
                val targetScheduler = if (useWorkerScheduler) {
                    AndroidSchedulers.from(handlerWrapper.getWorkTaskLooper())
                } else {
                    scheduler
                }
                Flowable.fromCallable {
                    throwExceptionIfClosed()
                    action()
                }.subscribeOn(targetScheduler)
            }.observeOn(uiScheduler).toConvertible()
        }
    }

    override fun enqueue(request: Request): Convertible<Request> {
        return enqueue(listOf(request))
                .flowable
                .map {
                    if (it.isNotEmpty()) {
                        val enqueuedPair = it.first()
                        if (enqueuedPair.second != Error.NONE) {
                            val throwable = enqueuedPair.second.throwable
                            if (throwable != null) {
                                throw throwable
                            } else {
                                throw FetchException(ENQUEUE_NOT_SUCCESSFUL)
                            }
                        } else {
                            enqueuedPair.first
                        }
                    } else {
                        throw FetchException(ENQUEUE_NOT_SUCCESSFUL)
                    }
                }
                .toConvertible()
    }

    override fun enqueueBatch(requests: List<Request>): Convertible<List<Pair<DownloadInfo, Boolean>>> {
        return executeOnScheduler {
            val enqueueBatch = fetchHandler.enqueueBatch(requests)
            enqueueBatch.forEach { notifyEnqueued(it.first) }
            enqueueBatch
        }
    }

    private fun notifyEnqueued(download: Download) {
        when (download.status) {
            Status.ADDED -> {
                listenerCoordinator.mainListener.onAdded(download)
            }
            Status.QUEUED -> {
                val downloadCopy = download.toDownloadInfo(fetchDatabaseManagerWrapper.getNewDownloadInfoInstance())
                downloadCopy.status = Status.ADDED
                listenerCoordinator.mainListener.onAdded(downloadCopy)
                listenerCoordinator.mainListener.onQueued(download, false)
            }
            Status.COMPLETED -> {
                listenerCoordinator.mainListener.onCompleted(download)
            }
            else -> {
            }
        }
    }

    override fun enqueue(requests: List<Request>): Convertible<List<Pair<Request, Error>>> {
        return executeOnScheduler {
            val distinctCount = requests.distinctBy { it.file }.count()
            if (distinctCount != requests.size) {
                throw FetchException(ENQUEUED_REQUESTS_ARE_NOT_DISTINCT)
            }
            val downloadPairs = fetchHandler.enqueue(requests)
            downloadPairs.forEach { downloadPair ->
                if (downloadPair.second == Error.NONE) {
                    val download = downloadPair.first
                    when (download.status) {
                        Status.ADDED -> {
                            listenerCoordinator.mainListener.onAdded(download)
                            logger.d("Added $download")
                        }
                        Status.QUEUED -> {
                            val downloadCopy = download.toDownloadInfo(fetchDatabaseManagerWrapper.getNewDownloadInfoInstance())
                            downloadCopy.status = Status.ADDED
                            listenerCoordinator.mainListener.onAdded(downloadCopy)
                            logger.d("Added $download")
                            listenerCoordinator.mainListener.onQueued(download, false)
                            logger.d("Queued $download for download")
                        }
                        Status.COMPLETED -> {
                            listenerCoordinator.mainListener.onCompleted(download)
                            logger.d("Completed download $download")
                        }
                        else -> {
                        }
                    }
                }
            }
            downloadPairs.map { Pair(it.first.request, it.second) }
        }
    }

    override fun pause(ids: List<Int>): Convertible<List<Download>> {
        return executeOnScheduler {
            val downloads = fetchHandler.pause(ids)
            downloads.forEach {
                logger.d("Paused download $it")
                listenerCoordinator.mainListener.onPaused(it)
            }
            downloads
        }
    }

    override fun pauseAll(): Convertible<List<Download>> {
        return executeOnScheduler {
            val downloads = fetchHandler.pauseAll()
            downloads.forEach {
                logger.d("Paused download $it")
                listenerCoordinator.mainListener.onPaused(it)
            }
            downloads
        }
    }

    override fun resumeAll(): Convertible<List<Download>> {
        return executeOnScheduler {
            val downloads = fetchHandler.resumeAll()
            downloads.forEach {
                logger.d("Queued download $it")
                listenerCoordinator.mainListener.onQueued(it, false)
                logger.d("Resumed download $it")
                listenerCoordinator.mainListener.onResumed(it)
            }
            downloads
        }
    }

    override fun pause(id: Int): Convertible<Download> {
        return pause(listOf(id))
                .flowable
                .map {
                    if (it.isNotEmpty()) {
                        it.first()
                    } else {
                        throw FetchException(REQUEST_DOES_NOT_EXIST)
                    }
                }
                .toConvertible()
    }

    override fun pauseGroup(id: Int): Convertible<List<Download>> {
        return executeOnScheduler {
            val downloads = fetchHandler.pausedGroup(id)
            downloads.forEach { download ->
                logger.d("Paused download $download")
                listenerCoordinator.mainListener.onPaused(download)
            }
            downloads
        }
    }

    override fun freeze(): Convertible<Boolean> {
        return executeOnScheduler {
            fetchHandler.freeze()
            true
        }
    }

    override fun unfreeze(): Convertible<Boolean> {
        return executeOnScheduler {
            fetchHandler.unfreeze()
            true
        }
    }

    override fun resume(ids: List<Int>): Convertible<List<Download>> {
        return executeOnScheduler {
            val downloads = fetchHandler.resume(ids)
            downloads.forEach {
                logger.d("Queued download $it")
                listenerCoordinator.mainListener.onQueued(it, false)
                logger.d("Resumed download $it")
                listenerCoordinator.mainListener.onResumed(it)
            }
            downloads
        }
    }

    override fun resume(id: Int): Convertible<Download> {
        return resume(listOf(id))
                .flowable
                .map {
                    if (it.isNotEmpty()) {
                        it.first()
                    } else {
                        throw FetchException(REQUEST_DOES_NOT_EXIST)
                    }
                }
                .toConvertible()
    }

    override fun resumeGroup(id: Int): Convertible<List<Download>> {
        return executeOnScheduler {
            val downloads = fetchHandler.resumeGroup(id)
            downloads.forEach { download ->
                logger.d("Queued download $download")
                listenerCoordinator.mainListener.onQueued(download, false)
                logger.d("Resumed download $download")
                listenerCoordinator.mainListener.onResumed(download)
            }
            downloads
        }
    }

    override fun remove(ids: List<Int>): Convertible<List<Download>> {
        return executeOnScheduler {
            val downloads = fetchHandler.remove(ids)
            downloads.forEach { download ->
                logger.d("Removed download $download")
                listenerCoordinator.mainListener.onRemoved(download)
            }
            downloads
        }
    }

    override fun remove(id: Int): Convertible<Download> {
        return remove(listOf(id))
                .flowable
                .map {
                    if (it.isNotEmpty()) {
                        it.first()
                    } else {
                        throw FetchException(REQUEST_DOES_NOT_EXIST)
                    }
                }
                .toConvertible()
    }

    override fun removeGroup(id: Int): Convertible<List<Download>> {
        return executeOnScheduler {
            val downloads = fetchHandler.removeGroup(id)
            downloads.forEach { download ->
                logger.d("Removed download $download")
                listenerCoordinator.mainListener.onRemoved(download)
            }
            downloads
        }
    }

    override fun removeAll(): Convertible<List<Download>> {
        return executeOnScheduler {
            val downloads = fetchHandler.removeAll()
            downloads.forEach { download ->
                logger.d("Removed download $download")
                listenerCoordinator.mainListener.onRemoved(download)
            }
            downloads
        }
    }

    override fun removeAllWithStatus(status: Status): Convertible<List<Download>> {
        return executeOnScheduler {
            val downloads = fetchHandler.removeAllWithStatus(status)
            downloads.forEach { download ->
                logger.d("Removed download $download")
                listenerCoordinator.mainListener.onRemoved(download)
            }
            downloads
        }
    }

    override fun removeAllInGroupWithStatus(id: Int, statuses: List<Status>): Convertible<List<Download>> {
        return executeOnScheduler {
            val downloads = fetchHandler.removeAllInGroupWithStatus(id, statuses)
            downloads.forEach { download ->
                logger.d("Removed download $download")
                listenerCoordinator.mainListener.onRemoved(download)
            }
            downloads
        }
    }

    override fun delete(ids: List<Int>): Convertible<List<Download>> {
        return executeOnScheduler {
            val downloads = fetchHandler.delete(ids)
            downloads.forEach {
                logger.d("Deleted download $it")
                listenerCoordinator.mainListener.onDeleted(it)
            }
            downloads
        }
    }

    override fun delete(id: Int): Convertible<Download> {
        return delete(listOf(id))
                .flowable
                .map {
                    if (it.isNotEmpty()) {
                        it.first()
                    } else {
                        throw FetchException(REQUEST_DOES_NOT_EXIST)
                    }
                }
                .toConvertible()
    }

    override fun deleteGroup(id: Int): Convertible<List<Download>> {
        return executeOnScheduler {
            val downloads = fetchHandler.deleteGroup(id)
            downloads.forEach {
                logger.d("Deleted download $it")
                listenerCoordinator.mainListener.onDeleted(it)
            }
            downloads
        }
    }

    override fun deleteAll(): Convertible<List<Download>> {
        return executeOnScheduler {
            val downloads = fetchHandler.deleteAll()
            downloads.forEach { download ->
                logger.d("Deleted download $download")
                listenerCoordinator.mainListener.onDeleted(download)
            }
            downloads
        }
    }

    override fun deleteAllWithStatus(status: Status): Convertible<List<Download>> {
        return executeOnScheduler {
            val downloads = fetchHandler.deleteAllWithStatus(status)
            downloads.forEach { download ->
                logger.d("Deleted download $download")
                listenerCoordinator.mainListener.onDeleted(download)
            }
            downloads
        }
    }

    override fun deleteAllInGroupWithStatus(id: Int, statuses: List<Status>): Convertible<List<Download>> {
        return executeOnScheduler {
            val downloads = fetchHandler.deleteAllInGroupWithStatus(id, statuses)
            downloads.forEach { download ->
                logger.d("Deleted download $download")
                listenerCoordinator.mainListener.onDeleted(download)
            }
            downloads
        }
    }

    override fun cancel(ids: List<Int>): Convertible<List<Download>> {
        return executeOnScheduler {
            val downloads = fetchHandler.cancel(ids)
            downloads.forEach {
                logger.d("Cancelled download $it")
                listenerCoordinator.mainListener.onCancelled(it)
            }
            downloads
        }
    }

    override fun cancel(id: Int): Convertible<Download> {
        return cancel(listOf(id))
                .flowable
                .map {
                    if (it.isNotEmpty()) {
                        it.first()
                    } else {
                        throw FetchException(REQUEST_DOES_NOT_EXIST)
                    }
                }
                .toConvertible()
    }

    override fun cancelGroup(id: Int): Convertible<List<Download>> {
        return executeOnScheduler {
            val downloads = fetchHandler.cancelGroup(id)
            downloads.forEach {
                logger.d("Cancelled download $it")
                listenerCoordinator.mainListener.onCancelled(it)
            }
            downloads
        }
    }

    override fun cancelAll(): Convertible<List<Download>> {
        return executeOnScheduler {
            val downloads = fetchHandler.cancelAll()
            downloads.forEach { download ->
                logger.d("Cancelled download $download")
                listenerCoordinator.mainListener.onCancelled(download)
            }
            downloads
        }
    }

    override fun retry(ids: List<Int>): Convertible<List<Download>> {
        return executeOnScheduler {
            val downloads = fetchHandler.retry(ids)
            downloads.forEach {
                logger.d("Queued $it for download")
                listenerCoordinator.mainListener.onQueued(it, false)
            }
            downloads
        }
    }

    override fun retry(id: Int): Convertible<Download> {
        return retry(listOf(id))
                .flowable
                .map {
                    if (it.isNotEmpty()) {
                        it.first()
                    } else {
                        throw FetchException(REQUEST_DOES_NOT_EXIST)
                    }
                }
                .toConvertible()
    }

    @Suppress("UNCHECKED_CAST")
    override fun resetAutoRetryAttempts(downloadId: Int, retryDownload: Boolean): Convertible<Download?> {
        return executeOnScheduler<Download> {
            val download = fetchHandler.resetAutoRetryAttempts(downloadId, retryDownload)
            if (download != null && download.status == Status.QUEUED) {
                logger.d("Queued $download for download")
                listenerCoordinator.mainListener.onQueued(download, false)
            }
            download ?: throw FetchException(REQUEST_DOES_NOT_EXIST)
        } as Convertible<Download?>
    }

    override fun addListener(listener: FetchListener): RxFetch {
        return addListener(listener, DEFAULT_ENABLE_LISTENER_NOTIFY_ON_ATTACHED)
    }

    override fun addListener(listener: FetchListener, notify: Boolean): RxFetch {
        return addListener(listener, notify, DEFAULT_ENABLE_LISTENER_AUTOSTART_ON_ATTACHED)
    }

    override fun addListener(listener: FetchListener, notify: Boolean, autoStart: Boolean): RxFetch {
        synchronized(lock) {
            throwExceptionIfClosed()
            val token = Any()
            pendingListenerAdds[listener] = token
            handlerWrapper.post {
                val stillWanted = synchronized(lock) {
                    if (pendingListenerAdds[listener] === token) {
                        pendingListenerAdds.remove(listener)
                        true
                    } else {
                        false
                    }
                }
                if (stillWanted) {
                    fetchHandler.addListener(listener, notify, autoStart)
                }
            }
            return this
        }
    }

    override fun removeListener(listener: FetchListener): RxFetch {
        synchronized(lock) {
            // Same as FetchImpl. close() already released every listener, and throwing here crashed apps
            // that clean up in onPause/onDestroy after another screen closed the shared instance.
            if (closed) {
                return this
            }
            // Stop callbacks right away, since callers usually tear down UI next.
            pendingListenerAdds.remove(listener)
            if (listenerId != null) {
                listenerCoordinator.removeListener(listenerId, listener)
            }
            handlerWrapper.post {
                fetchHandler.removeListener(listener)
            }
            return this
        }
    }

    override fun getListenerSet(): Set<FetchListener> {
        return synchronized(lock) {
            throwExceptionIfClosed()
            fetchHandler.getListenerSet()
        }
    }

    override fun updateRequest(requestId: Int, updatedRequest: Request, notifyListeners: Boolean): Convertible<Download> {
        return executeOnScheduler {
            val downloadPair = fetchHandler.updateRequest(requestId, updatedRequest)
            val download = downloadPair.first
            if (notifyListeners) {
                when (download.status) {
                    Status.COMPLETED -> {
                        listenerCoordinator.mainListener.onCompleted(download)
                    }
                    Status.FAILED -> {
                        listenerCoordinator.mainListener.onError(download, download.error, null)
                    }
                    Status.CANCELLED -> {
                        listenerCoordinator.mainListener.onCancelled(download)
                    }
                    Status.DELETED -> {
                        listenerCoordinator.mainListener.onDeleted(download)
                    }
                    Status.PAUSED -> {
                        listenerCoordinator.mainListener.onPaused(download)
                    }
                    Status.QUEUED -> {
                        if (!downloadPair.second) {
                            val downloadCopy = download.toDownloadInfo(fetchDatabaseManagerWrapper.getNewDownloadInfoInstance())
                            downloadCopy.status = Status.ADDED
                            listenerCoordinator.mainListener.onAdded(downloadCopy)
                            logger.d("Added $download")
                        }
                        listenerCoordinator.mainListener.onQueued(download, false)
                    }
                    Status.REMOVED -> {
                        listenerCoordinator.mainListener.onRemoved(download)
                    }
                    Status.DOWNLOADING -> {
                    }
                    Status.ADDED -> {
                        listenerCoordinator.mainListener.onAdded(download)
                    }
                    Status.NONE -> {
                    }
                }
            }
            download
        }
    }

    override fun renameCompletedDownloadFile(id: Int, newFileName: String): Convertible<Download> {
        return executeOnScheduler {
            fetchHandler.renameCompletedDownloadFile(id, newFileName)
        }
    }

    override fun replaceExtras(id: Int, extras: Extras): Convertible<Download> {
        return executeOnScheduler {
            fetchHandler.replaceExtras(id, extras)
        }
    }

    override fun getDownloads(): Convertible<List<Download>> {
        return executeOnScheduler {
            fetchHandler.getDownloads()
        }
    }

    override fun getDownloads(idList: List<Int>): Convertible<List<Download>> {
        return executeOnScheduler {
            fetchHandler.getDownloads(idList)
        }
    }

    @Suppress("UNCHECKED_CAST")
    override fun getDownload(id: Int): Convertible<Download?> {
        return executeOnScheduler<Download> {
            fetchHandler.getDownload(id) ?: throw FetchException(REQUEST_DOES_NOT_EXIST)
        } as Convertible<Download?>
    }

    override fun getDownloadsInGroup(groupId: Int): Convertible<List<Download>> {
        return executeOnScheduler {
            fetchHandler.getDownloadsInGroup(groupId)
        }
    }

    override fun getDownloadsWithStatus(status: Status): Convertible<List<Download>> {
        return executeOnScheduler {
            fetchHandler.getDownloadsWithStatus(status)
        }
    }

    override fun getDownloadsWithStatus(statuses: List<Status>): Convertible<List<Download>> {
        return executeOnScheduler {
            fetchHandler.getDownloadsWithStatus(statuses)
        }
    }

    override fun getDownloadsInGroupWithStatus(groupId: Int, status: List<Status>): Convertible<List<Download>> {
        return executeOnScheduler {
            fetchHandler.getDownloadsInGroupWithStatus(groupId, status)
        }
    }

    override fun getDownloadsByRequestIdentifier(identifier: Long): Convertible<List<Download>> {
        return executeOnScheduler {
            fetchHandler.getDownloadsByRequestIdentifier(identifier)
        }
    }

    override fun getFetchGroup(group: Int): Convertible<FetchGroup> {
        return executeOnScheduler {
            fetchHandler.getFetchGroup(group)
        }
    }

    override fun getAllGroupIds(): Convertible<List<Int>> {
        return executeOnScheduler {
            fetchHandler.getAllGroupIds()
        }
    }

    override fun getDownloadsByTag(tag: String): Convertible<List<Download>> {
        return executeOnScheduler {
            fetchHandler.getDownloadsByTag(tag)
        }
    }

    override fun addCompletedDownload(completedDownload: CompletedDownload, alertListeners: Boolean): Convertible<Download> {
        return addCompletedDownloads(listOf(completedDownload), alertListeners)
                .flowable
                .map {
                    if (it.isNotEmpty()) {
                        it.first()
                    } else {
                        throw FetchException(FAILED_TO_ADD_COMPLETED_DOWNLOAD)
                    }
                }
                .toConvertible()
    }

    override fun addCompletedDownloads(completedDownloads: List<CompletedDownload>, alertListeners: Boolean): Convertible<List<Download>> {
        return executeOnScheduler {
            val downloads = fetchHandler.enqueueCompletedDownloads(completedDownloads)
            downloads.forEach { download ->
                if (alertListeners) {
                    listenerCoordinator.mainListener.onCompleted(download)
                }
                logger.d("Added CompletedDownload $download")
            }
            downloads
        }
    }

    override fun getDownloadBlocks(downloadId: Int): Convertible<List<DownloadBlock>> {
        return executeOnScheduler {
            fetchHandler.getDownloadBlocks(downloadId)
        }
    }

    override fun hasActiveDownloads(includeAddedDownloads: Boolean): Convertible<Boolean> {
        return executeOnScheduler {
            fetchHandler.hasActiveDownloads(includeAddedDownloads)
        }
    }

    override fun getContentLengthForRequest(request: Request, fromServer: Boolean): Convertible<Long> {
        return executeOnScheduler(useWorkerScheduler = true) {
            fetchHandler.getContentLengthForRequest(request, fromServer)
        }
    }

    override fun getContentLengthForRequests(requests: List<Request>, fromServer: Boolean): Convertible<Pair<List<Pair<Request, Long>>, List<Pair<Request, Error>>>> {
        return executeOnScheduler(useWorkerScheduler = true) {
            val results = mutableListOf<Pair<Request, Long>>()
            val results2 = mutableListOf<Pair<Request, Error>>()
            for (request in requests) {
                try {
                    results.add(Pair(request, fetchHandler.getContentLengthForRequest(request, fromServer)))
                } catch (e: Exception) {
                    logger.e("RxFetch with namespace $namespace error", e)
                    val error = getErrorFromMessage(e.message)
                    error.throwable = e
                    results2.add(Pair(request, error))
                }
            }
            Pair(results as List<Pair<Request, Long>>, results2 as List<Pair<Request, Error>>)
        }
    }

    override fun getServerResponse(url: String, headers: Map<String, String>?): Convertible<Downloader.Response> {
        return executeOnScheduler(useWorkerScheduler = true) {
            fetchHandler.getServerResponse(url, headers)
        }
    }

    override fun getFetchFileServerCatalog(request: Request): Convertible<List<FileResource>> {
        return executeOnScheduler(useWorkerScheduler = true) {
            fetchHandler.getFetchFileServerCatalog(request)
        }
    }

    override fun enableLogging(enabled: Boolean): RxFetch {
        synchronized(lock) {
            throwExceptionIfClosed()
            handlerWrapper.post {
                fetchHandler.enableLogging(enabled)
            }
            return this
        }
    }

    override fun setGlobalNetworkType(networkType: NetworkType): RxFetch {
        synchronized(lock) {
            throwExceptionIfClosed()
            handlerWrapper.post {
                fetchHandler.setGlobalNetworkType(networkType)
            }
            return this
        }
    }

    override fun setDownloadConcurrentLimit(downloadConcurrentLimit: Int): RxFetch {
        synchronized(lock) {
            throwExceptionIfClosed()
            if (downloadConcurrentLimit < 0) {
                throw FetchException("Concurrent limit cannot be less than 0")
            }
            handlerWrapper.post {
                fetchHandler.setDownloadConcurrentLimit(downloadConcurrentLimit)
            }
            return this
        }
    }

    override fun close() {
        synchronized(lock) {
            if (closed) {
                return
            }
            closed = true
            logger.d("$namespace closing/shutting down")
            synchronized(activeDownloadsSet) {
                activeDownloadsSet.clear()
            }
            handlerWrapper.removeCallbacks(activeDownloadsRunnable)
            handlerWrapper.post {
                try {
                    fetchHandler.close()
                } catch (e: Exception) {
                    logger.e("exception occurred whiles shutting down RxFetch with namespace:$namespace", e)
                }
            }
        }
    }

    private fun throwExceptionIfClosed() {
        if (closed) {
            throw FetchException("This rxFetch instance has been closed. Create a new " +
                    "instance using the builder.")
        }
    }

    override fun awaitFinishOrTimeout(allowTimeInMilliseconds: Long) {
        com.tonyodev.fetch2.util.awaitFinishOrTimeout(allowTimeInMilliseconds, fetchHandler, handlerWrapper)
    }

    override fun awaitFinish() {
        awaitFinishOrTimeout(-1)
    }

    override fun attachFetchObserversForDownload(downloadId: Int, vararg fetchObservers: FetchObserver<Download>): RxFetch {
        synchronized(lock) {
            throwExceptionIfClosed()
            handlerWrapper.post {
                fetchHandler.addFetchObserversForDownload(downloadId, *fetchObservers)
            }
            return this
        }
    }

    override fun removeFetchObserversForDownload(downloadId: Int, vararg fetchObservers: FetchObserver<Download>): RxFetch {
        synchronized(lock) {
            if (closed) {
                return this
            }
            handlerWrapper.post {
                fetchHandler.removeFetchObserversForDownload(downloadId, *fetchObservers)
            }
            return this
        }
    }

    override fun addActiveDownloadsObserver(includeAddedDownloads: Boolean, fetchObserver: FetchObserver<Boolean>): RxFetch {
        synchronized(lock) {
            throwExceptionIfClosed()
            handlerWrapper.post {
                synchronized(activeDownloadsSet) {
                    activeDownloadsSet.add(ActiveDownloadInfo(fetchObserver, includeAddedDownloads))
                }
            }
            return this
        }
    }

    override fun removeActiveDownloadsObserver(fetchObserver: FetchObserver<Boolean>): RxFetch {
        synchronized(lock) {
            if (closed) {
                return this
            }
            handlerWrapper.post {
                // CopyOnWriteArraySet iterators don't support remove().
                if (activeDownloadsSet.removeAll { it.fetchObserver == fetchObserver }) {
                    logger.d("Removed ActiveDownload FetchObserver $fetchObserver")
                }
            }
            return this
        }
    }

    companion object {

        @JvmStatic
        fun newInstance(modules: Modules): RxFetchImpl {
            return RxFetchImpl(
                    namespace = modules.fetchConfiguration.namespace,
                    fetchConfiguration = modules.fetchConfiguration,
                    handlerWrapper = modules.handlerWrapper,
                    uiHandler = modules.uiHandler,
                    fetchHandler = modules.fetchHandler,
                    logger = modules.fetchConfiguration.logger,
                    listenerCoordinator = modules.listenerCoordinator,
                    fetchDatabaseManagerWrapper = modules.fetchDatabaseManagerWrapper,
                    listenerId = modules.listenerId)
        }

    }

}
