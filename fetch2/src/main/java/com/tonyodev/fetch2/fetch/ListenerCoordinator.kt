package com.tonyodev.fetch2.fetch

import android.os.Handler
import android.os.HandlerThread
import com.tonyodev.fetch2.*
import com.tonyodev.fetch2.provider.DownloadProvider
import com.tonyodev.fetch2.provider.GroupInfoProvider
import com.tonyodev.fetch2core.DownloadBlock
import com.tonyodev.fetch2core.FetchObserver
import com.tonyodev.fetch2core.Reason
import java.lang.ref.WeakReference

class ListenerCoordinator(val namespace: String,
                          private val groupInfoProvider: GroupInfoProvider,
                          private val downloadProvider: DownloadProvider,
                          private val uiHandler: Handler) {

    private val lock = Any()
    private val fetchListenerMap = mutableMapOf<Int, MutableSet<WeakReference<FetchListener>>>()
    private val fetchGroupListenerMap = mutableMapOf<Int, MutableSet<WeakReference<FetchGroupListener>>>()
    private val fetchNotificationManagerList = mutableListOf<FetchNotificationManager>()
    private val notificationManagerUsers = mutableMapOf<FetchNotificationManager, Int>()
    // Downloads whose notification is on screen (they started or resumed and haven't ended or paused). Re-queues
    // update only these: forwarding every onQueued posted a notification per enqueued download, and Android drops
    // an app's notifications past about 50.
    private val shownNotificationIds = mutableSetOf<Int>()
    private val fetchNotificationHandler = run {
        val handlerThread = HandlerThread("FetchNotificationsIO")
        handlerThread.start()
        Handler(handlerThread.looper)
    }
    private val downloadsObserverMap = mutableMapOf<Int, MutableList<WeakReference<FetchObserver<Download>>>>()

    fun addListener(id: Int, fetchListener: FetchListener) {
        synchronized(lock) {
            // WeakReference compares by identity, so the set never deduplicated: adding the same listener
            // twice (e.g. in onResume) delivered every callback twice.
            val set = fetchListenerMap[id] ?: mutableSetOf()
            if (set.none { it.get() === fetchListener }) {
                set.add(WeakReference(fetchListener))
            }
            fetchListenerMap[id] = set
            if (fetchListener is FetchGroupListener) {
                val groupSet = fetchGroupListenerMap[id] ?: mutableSetOf()
                if (groupSet.none { it.get() === fetchListener }) {
                    groupSet.add(WeakReference(fetchListener))
                }
                fetchGroupListenerMap[id] = groupSet
            }
        }
    }

    /**
     * Callbacks are posted to the main thread. A listener removed after a callback was posted but before it ran
     * must not receive it (callers tear down UI right after removeListener), so each posted call re-checks.
     */
    private fun isRegistered(fetchListener: Any): Boolean {
        return synchronized(lock) {
            fetchListenerMap.values.any { set -> set.any { it.get() === fetchListener } }
        }
    }

    /** True while [fetchListener] is registered for the instance with listener id [id]. */
    fun isRegistered(id: Int, fetchListener: FetchListener): Boolean {
        return synchronized(lock) {
            fetchListenerMap[id]?.any { it.get() === fetchListener } == true
        }
    }

    fun removeListener(id: Int, fetchListener: FetchListener) {
        synchronized(lock) {
            val iterator = fetchListenerMap[id]?.iterator()
            if (iterator != null) {
                while (iterator.hasNext()) {
                    val reference = iterator.next()
                    if (reference.get() == fetchListener) {
                        iterator.remove()
                    }
                }
            }
            if (fetchListener is FetchGroupListener) {
                val groupIterator = fetchGroupListenerMap[id]?.iterator()
                if (groupIterator != null) {
                    while (groupIterator.hasNext()) {
                        val reference = groupIterator.next()
                        if (reference.get() == fetchListener) {
                            groupIterator.remove()
                        }
                    }
                }
            }
        }
    }

    /** Returns true when this is the first instance using [fetchNotificationManager]. */
    fun addNotificationManager(fetchNotificationManager: FetchNotificationManager): Boolean {
        synchronized(lock) {
            if (!fetchNotificationManagerList.contains(fetchNotificationManager)) {
                fetchNotificationManagerList.add(fetchNotificationManager)
            }
            val users = (notificationManagerUsers[fetchNotificationManager] ?: 0) + 1
            notificationManagerUsers[fetchNotificationManager] = users
            return users == 1
        }
    }

    /**
     * Releases one instance's use of [fetchNotificationManager]. Returns true when no instance uses it any more,
     * which is when its notifications may be cancelled. Instances on a namespace can share one manager (they
     * often share a FetchConfiguration), so closing one must not switch notifications off for the others.
     */
    fun removeNotificationManager(fetchNotificationManager: FetchNotificationManager): Boolean {
        synchronized(lock) {
            val users = (notificationManagerUsers[fetchNotificationManager] ?: 1) - 1
            if (users > 0) {
                notificationManagerUsers[fetchNotificationManager] = users
                return false
            }
            notificationManagerUsers.remove(fetchNotificationManager)
            fetchNotificationManagerList.remove(fetchNotificationManager)
            return true
        }
    }

    fun cancelOnGoingNotifications(fetchNotificationManager: FetchNotificationManager) {
        synchronized(lock) {
            fetchNotificationHandler.post {
                synchronized(lock) {
                    fetchNotificationManager.cancelOngoingNotifications()
                }
            }
        }
    }

    val mainListener: FetchListener = object : FetchListener {

        override fun onAdded(download: Download) {
            synchronized(lock) {
                fetchListenerMap.values.forEach {
                    val iterator = it.iterator()
                    while (iterator.hasNext()) {
                        val fetchListener = iterator.next().get()
                        if (fetchListener == null) {
                            iterator.remove()
                        } else {
                            uiHandler.post {
                                if (isRegistered(fetchListener)) {
                                    fetchListener.onAdded(download)
                                }
                            }
                        }
                    }
                }
                if (fetchGroupListenerMap.isNotEmpty()) {
                    val groupId = download.group
                    val fetchGroup = groupInfoProvider.getGroupReplace(groupId, download, Reason.DOWNLOAD_ADDED)
                    fetchGroupListenerMap.values.forEach {
                        val iterator = it.iterator()
                        while (iterator.hasNext()) {
                            val fetchListener = iterator.next().get()
                            if (fetchListener == null) {
                                iterator.remove()
                            } else {
                                uiHandler.post {
                                    if (isRegistered(fetchListener)) {
                                        fetchListener.onAdded(groupId, download, fetchGroup)
                                    }
                                }
                            }
                        }
                    }
                } else {
                    groupInfoProvider.postGroupReplace(download.group, download, Reason.DOWNLOAD_ADDED)
                }
                val downloadObserverSet = downloadsObserverMap[download.id]
                downloadObserverSet?.forEach {
                    val observer = it.get()
                    if (observer != null) {
                        uiHandler.post {
                            observer.onChanged(download, Reason.DOWNLOAD_ADDED)
                        }
                    }
                }
            }
        }

        override fun onQueued(download: Download, waitingOnNetwork: Boolean) {
            synchronized(lock) {
                // Re-queues (auto-retry, freeze, concurrency or network-type changes) must reach a notification
                // that is showing, or it keeps showing "Downloading". Downloads that never started get none.
                if (shownNotificationIds.contains(download.id)) {
                    fetchNotificationHandler.post {
                        synchronized(lock) {
                            for (fetchNotificationManager in fetchNotificationManagerList) {
                                if (fetchNotificationManager.postDownloadUpdate(download)) break
                            }
                        }
                    }
                }
                fetchListenerMap.values.forEach {
                    val iterator = it.iterator()
                    while (iterator.hasNext()) {
                        val fetchListener = iterator.next().get()
                        if (fetchListener == null) {
                            iterator.remove()
                        } else {
                            uiHandler.post {
                                if (isRegistered(fetchListener)) {
                                    fetchListener.onQueued(download, waitingOnNetwork)
                                }
                            }
                        }
                    }
                }
                if (fetchGroupListenerMap.isNotEmpty()) {
                    val groupId = download.group
                    val fetchGroup = groupInfoProvider.getGroupReplace(groupId, download, Reason.DOWNLOAD_QUEUED)
                    fetchGroupListenerMap.values.forEach {
                        val iterator = it.iterator()
                        while (iterator.hasNext()) {
                            val fetchListener = iterator.next().get()
                            if (fetchListener == null) {
                                iterator.remove()
                            } else {
                                uiHandler.post {
                                    if (isRegistered(fetchListener)) {
                                        fetchListener.onQueued(groupId, download, waitingOnNetwork, fetchGroup)
                                    }
                                }
                            }
                        }
                    }
                } else {
                    groupInfoProvider.postGroupReplace(download.group, download, Reason.DOWNLOAD_QUEUED)
                }
                val downloadObserverSet = downloadsObserverMap[download.id]
                downloadObserverSet?.forEach {
                    val observer = it.get()
                    if (observer != null) {
                        uiHandler.post {
                            observer.onChanged(download, Reason.DOWNLOAD_QUEUED)
                        }
                    }
                }
            }
        }

        override fun onWaitingNetwork(download: Download) {
            synchronized(lock) {
                // Re-queues (auto-retry, freeze, concurrency or network-type changes) must reach a notification
                // that is showing, or it keeps showing "Downloading". Downloads that never started get none.
                if (shownNotificationIds.contains(download.id)) {
                    fetchNotificationHandler.post {
                        synchronized(lock) {
                            for (fetchNotificationManager in fetchNotificationManagerList) {
                                if (fetchNotificationManager.postDownloadUpdate(download)) break
                            }
                        }
                    }
                }
                fetchListenerMap.values.forEach {
                    val iterator = it.iterator()
                    while (iterator.hasNext()) {
                        val fetchListener = iterator.next().get()
                        if (fetchListener == null) {
                            iterator.remove()
                        } else {
                            uiHandler.post {
                                if (isRegistered(fetchListener)) {
                                    fetchListener.onWaitingNetwork(download)
                                }
                            }
                        }
                    }
                }
                if (fetchGroupListenerMap.isNotEmpty()) {
                    val groupId = download.group
                    val fetchGroup = groupInfoProvider.getGroupReplace(groupId, download, Reason.DOWNLOAD_WAITING_ON_NETWORK)
                    fetchGroupListenerMap.values.forEach {
                        val iterator = it.iterator()
                        while (iterator.hasNext()) {
                            val fetchListener = iterator.next().get()
                            if (fetchListener == null) {
                                iterator.remove()
                            } else {
                                uiHandler.post {
                                    if (isRegistered(fetchListener)) {
                                        fetchListener.onWaitingNetwork(groupId, download, fetchGroup)
                                    }
                                }
                            }
                        }
                    }
                } else {
                    groupInfoProvider.postGroupReplace(download.group, download, Reason.DOWNLOAD_WAITING_ON_NETWORK)
                }
                val downloadObserverSet = downloadsObserverMap[download.id]
                downloadObserverSet?.forEach {
                    val observer = it.get()
                    if (observer != null) {
                        uiHandler.post {
                            observer.onChanged(download, Reason.DOWNLOAD_WAITING_ON_NETWORK)
                        }
                    }
                }
            }
        }

        override fun onCompleted(download: Download) {
            synchronized(lock) {
                shownNotificationIds.remove(download.id)
                fetchNotificationHandler.post {
                    synchronized(lock) {
                        for (fetchNotificationManager in fetchNotificationManagerList) {
                            if (fetchNotificationManager.postDownloadUpdate(download)) break
                        }
                    }
                }
                fetchListenerMap.values.forEach {
                    val iterator = it.iterator()
                    while (iterator.hasNext()) {
                        val fetchListener = iterator.next().get()
                        if (fetchListener == null) {
                            iterator.remove()
                        } else {
                            uiHandler.post {
                                if (isRegistered(fetchListener)) {
                                    fetchListener.onCompleted(download)
                                }
                            }
                        }
                    }
                }
                if (fetchGroupListenerMap.isNotEmpty()) {
                    val groupId = download.group
                    val fetchGroup = groupInfoProvider.getGroupReplace(groupId, download, Reason.DOWNLOAD_COMPLETED)
                    fetchGroupListenerMap.values.forEach {
                        val iterator = it.iterator()
                        while (iterator.hasNext()) {
                            val fetchListener = iterator.next().get()
                            if (fetchListener == null) {
                                iterator.remove()
                            } else {
                                uiHandler.post {
                                    if (isRegistered(fetchListener)) {
                                        fetchListener.onCompleted(groupId, download, fetchGroup)
                                    }
                                }
                            }
                        }
                    }
                } else {
                    groupInfoProvider.postGroupReplace(download.group, download, Reason.DOWNLOAD_COMPLETED)
                }
                val downloadObserverSet = downloadsObserverMap[download.id]
                downloadObserverSet?.forEach {
                    val observer = it.get()
                    if (observer != null) {
                        uiHandler.post {
                            observer.onChanged(download, Reason.DOWNLOAD_COMPLETED)
                        }
                    }
                }
            }
        }

        override fun onError(download: Download, error: Error, throwable: Throwable?) {
            synchronized(lock) {
                shownNotificationIds.remove(download.id)
                fetchNotificationHandler.post {
                    synchronized(lock) {
                        for (fetchNotificationManager in fetchNotificationManagerList) {
                            if (fetchNotificationManager.postDownloadUpdate(download)) break
                        }
                    }
                }
                fetchListenerMap.values.forEach {
                    val iterator = it.iterator()
                    while (iterator.hasNext()) {
                        val fetchListener = iterator.next().get()
                        if (fetchListener == null) {
                            iterator.remove()
                        } else {
                            uiHandler.post {
                                if (isRegistered(fetchListener)) {
                                    fetchListener.onError(download, error, throwable)
                                }
                            }
                        }
                    }
                }
                if (fetchGroupListenerMap.isNotEmpty()) {
                    val groupId = download.group
                    val fetchGroup = groupInfoProvider.getGroupReplace(groupId, download, Reason.DOWNLOAD_ERROR)
                    fetchGroupListenerMap.values.forEach {
                        val iterator = it.iterator()
                        while (iterator.hasNext()) {
                            val fetchListener = iterator.next().get()
                            if (fetchListener == null) {
                                iterator.remove()
                            } else {
                                uiHandler.post {
                                    if (isRegistered(fetchListener)) {
                                        fetchListener.onError(groupId, download, error, throwable, fetchGroup)
                                    }
                                }
                            }
                        }
                    }
                } else {
                    groupInfoProvider.postGroupReplace(download.group, download, Reason.DOWNLOAD_ERROR)
                }
                val downloadObserverSet = downloadsObserverMap[download.id]
                downloadObserverSet?.forEach {
                    val observer = it.get()
                    if (observer != null) {
                        uiHandler.post {
                            observer.onChanged(download, Reason.DOWNLOAD_ERROR)
                        }
                    }
                }
            }
        }

        override fun onDownloadBlockUpdated(download: Download, downloadBlock: DownloadBlock, totalBlocks: Int) {
            synchronized(lock) {
                fetchListenerMap.values.forEach {
                    val iterator = it.iterator()
                    while (iterator.hasNext()) {
                        val fetchListener = iterator.next().get()
                        if (fetchListener == null) {
                            iterator.remove()
                        } else {
                            uiHandler.post {
                                if (isRegistered(fetchListener)) {
                                    fetchListener.onDownloadBlockUpdated(download, downloadBlock, totalBlocks)
                                }
                            }
                        }
                    }
                }
                if (fetchGroupListenerMap.isNotEmpty()) {
                    val groupId = download.group
                    val fetchGroup = groupInfoProvider.getGroupReplace(groupId, download, Reason.DOWNLOAD_BLOCK_UPDATED)
                    fetchGroupListenerMap.values.forEach {
                        val iterator = it.iterator()
                        while (iterator.hasNext()) {
                            val fetchListener = iterator.next().get()
                            if (fetchListener == null) {
                                iterator.remove()
                            } else {
                                uiHandler.post {
                                    if (isRegistered(fetchListener)) {
                                        fetchListener.onDownloadBlockUpdated(groupId, download, downloadBlock, totalBlocks, fetchGroup)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        override fun onStarted(download: Download, downloadBlocks: List<DownloadBlock>, totalBlocks: Int) {
            synchronized(lock) {
                shownNotificationIds.add(download.id)
                fetchNotificationHandler.post {
                    synchronized(lock) {
                        for (fetchNotificationManager in fetchNotificationManagerList) {
                            if (fetchNotificationManager.postDownloadUpdate(download)) break
                        }
                    }
                }
                fetchListenerMap.values.forEach {
                    val iterator = it.iterator()
                    while (iterator.hasNext()) {
                        val fetchListener = iterator.next().get()
                        if (fetchListener == null) {
                            iterator.remove()
                        } else {
                            uiHandler.post {
                                if (isRegistered(fetchListener)) {
                                    fetchListener.onStarted(download, downloadBlocks, totalBlocks)
                                }
                            }
                        }
                    }
                }
                if (fetchGroupListenerMap.isNotEmpty()) {
                    val groupId = download.group
                    val fetchGroup = groupInfoProvider.getGroupReplace(groupId, download, Reason.DOWNLOAD_STARTED)
                    fetchGroupListenerMap.values.forEach {
                        val iterator = it.iterator()
                        while (iterator.hasNext()) {
                            val fetchListener = iterator.next().get()
                            if (fetchListener == null) {
                                iterator.remove()
                            } else {
                                uiHandler.post {
                                    if (isRegistered(fetchListener)) {
                                        fetchListener.onStarted(groupId, download, downloadBlocks, totalBlocks, fetchGroup)
                                    }
                                }
                            }
                        }
                    }
                } else {
                    groupInfoProvider.postGroupReplace(download.group, download, Reason.DOWNLOAD_STARTED)
                }
                val downloadObserverSet = downloadsObserverMap[download.id]
                downloadObserverSet?.forEach {
                    val observer = it.get()
                    if (observer != null) {
                        uiHandler.post {
                            observer.onChanged(download, Reason.DOWNLOAD_STARTED)
                        }
                    }
                }
            }
        }

        override fun onProgress(download: Download, etaInMilliSeconds: Long, downloadedBytesPerSecond: Long) {
            synchronized(lock) {
                shownNotificationIds.add(download.id)
                fetchNotificationHandler.post {
                    synchronized(lock) {
                        for (fetchNotificationManager in fetchNotificationManagerList) {
                            if (fetchNotificationManager.postDownloadUpdate(download)) break
                        }
                    }
                }
                fetchListenerMap.values.forEach {
                    val iterator = it.iterator()
                    while (iterator.hasNext()) {
                        val fetchListener = iterator.next().get()
                        if (fetchListener == null) {
                            iterator.remove()
                        } else {
                            uiHandler.post {
                                if (isRegistered(fetchListener)) {
                                    fetchListener.onProgress(download, etaInMilliSeconds, downloadedBytesPerSecond)
                                }
                            }
                        }
                    }
                }
                if (fetchGroupListenerMap.isNotEmpty()) {
                    val groupId = download.group
                    val fetchGroup = groupInfoProvider.getGroupReplace(groupId, download, Reason.DOWNLOAD_PROGRESS_CHANGED)
                    fetchGroupListenerMap.values.forEach {
                        val iterator = it.iterator()
                        while (iterator.hasNext()) {
                            val fetchListener = iterator.next().get()
                            if (fetchListener == null) {
                                iterator.remove()
                            } else {
                                uiHandler.post {
                                    if (isRegistered(fetchListener)) {
                                        fetchListener.onProgress(groupId, download, etaInMilliSeconds, downloadedBytesPerSecond, fetchGroup)
                                    }
                                }
                            }
                        }
                    }
                } else {
                    groupInfoProvider.postGroupReplace(download.group, download, Reason.DOWNLOAD_PROGRESS_CHANGED)
                }
                val downloadObserverSet = downloadsObserverMap[download.id]
                downloadObserverSet?.forEach {
                    val observer = it.get()
                    if (observer != null) {
                        uiHandler.post {
                            observer.onChanged(download, Reason.DOWNLOAD_PROGRESS_CHANGED)
                        }
                    }
                }
            }
        }

        override fun onPaused(download: Download) {
            synchronized(lock) {
                shownNotificationIds.remove(download.id)
                fetchNotificationHandler.post {
                    synchronized(lock) {
                        for (fetchNotificationManager in fetchNotificationManagerList) {
                            if (fetchNotificationManager.postDownloadUpdate(download)) break
                        }
                    }
                }
                fetchListenerMap.values.forEach {
                    val iterator = it.iterator()
                    while (iterator.hasNext()) {
                        val fetchListener = iterator.next().get()
                        if (fetchListener == null) {
                            iterator.remove()
                        } else {
                            uiHandler.post {
                                if (isRegistered(fetchListener)) {
                                    fetchListener.onPaused(download)
                                }
                            }
                        }
                    }
                }
                if (fetchGroupListenerMap.isNotEmpty()) {
                    val groupId = download.group
                    val fetchGroup = groupInfoProvider.getGroupReplace(groupId, download,  Reason.DOWNLOAD_PAUSED)
                    fetchGroupListenerMap.values.forEach {
                        val iterator = it.iterator()
                        while (iterator.hasNext()) {
                            val fetchListener = iterator.next().get()
                            if (fetchListener == null) {
                                iterator.remove()
                            } else {
                                uiHandler.post {
                                    if (isRegistered(fetchListener)) {
                                        fetchListener.onPaused(groupId, download, fetchGroup)
                                    }
                                }
                            }
                        }
                    }
                } else {
                    groupInfoProvider.postGroupReplace(download.group, download, Reason.DOWNLOAD_PAUSED)
                }
                val downloadObserverSet = downloadsObserverMap[download.id]
                downloadObserverSet?.forEach {
                    val observer = it.get()
                    if (observer != null) {
                        uiHandler.post {
                            observer.onChanged(download, Reason.DOWNLOAD_PAUSED)
                        }
                    }
                }
            }
        }

        override fun onResumed(download: Download) {
            synchronized(lock) {
                shownNotificationIds.add(download.id)
                fetchNotificationHandler.post {
                    synchronized(lock) {
                        for (fetchNotificationManager in fetchNotificationManagerList) {
                            if (fetchNotificationManager.postDownloadUpdate(download)) break
                        }
                    }
                }
                fetchListenerMap.values.forEach {
                    val iterator = it.iterator()
                    while (iterator.hasNext()) {
                        val fetchListener = iterator.next().get()
                        if (fetchListener == null) {
                            iterator.remove()
                        } else {
                            uiHandler.post {
                                if (isRegistered(fetchListener)) {
                                    fetchListener.onResumed(download)
                                }
                            }
                        }
                    }
                }
                if (fetchGroupListenerMap.isNotEmpty()) {
                    val groupId = download.group
                    val fetchGroup = groupInfoProvider.getGroupReplace(groupId, download, Reason.DOWNLOAD_RESUMED)
                    fetchGroupListenerMap.values.forEach {
                        val iterator = it.iterator()
                        while (iterator.hasNext()) {
                            val fetchListener = iterator.next().get()
                            if (fetchListener == null) {
                                iterator.remove()
                            } else {
                                uiHandler.post {
                                    if (isRegistered(fetchListener)) {
                                        fetchListener.onResumed(groupId, download, fetchGroup)
                                    }
                                }
                            }
                        }
                    }
                } else {
                    groupInfoProvider.postGroupReplace(download.group, download, Reason.DOWNLOAD_RESUMED)
                }
                val downloadObserverSet = downloadsObserverMap[download.id]
                downloadObserverSet?.forEach {
                    val observer = it.get()
                    if (observer != null) {
                        uiHandler.post {
                            observer.onChanged(download, Reason.DOWNLOAD_RESUMED)
                        }
                    }
                }
            }
        }

        override fun onCancelled(download: Download) {
            synchronized(lock) {
                shownNotificationIds.remove(download.id)
                fetchNotificationHandler.post {
                    synchronized(lock) {
                        for (fetchNotificationManager in fetchNotificationManagerList) {
                            if (fetchNotificationManager.postDownloadUpdate(download)) break
                        }
                    }
                }
                fetchListenerMap.values.forEach {
                    val iterator = it.iterator()
                    while (iterator.hasNext()) {
                        val fetchListener = iterator.next().get()
                        if (fetchListener == null) {
                            iterator.remove()
                        } else {
                            uiHandler.post {
                                if (isRegistered(fetchListener)) {
                                    fetchListener.onCancelled(download)
                                }
                            }
                        }
                    }
                }
                if (fetchGroupListenerMap.isNotEmpty()) {
                    val groupId = download.group
                    val fetchGroup = groupInfoProvider.getGroupReplace(groupId, download, Reason.DOWNLOAD_CANCELLED)
                    fetchGroupListenerMap.values.forEach {
                        val iterator = it.iterator()
                        while (iterator.hasNext()) {
                            val fetchListener = iterator.next().get()
                            if (fetchListener == null) {
                                iterator.remove()
                            } else {
                                uiHandler.post {
                                    if (isRegistered(fetchListener)) {
                                        fetchListener.onCancelled(groupId, download, fetchGroup)
                                    }
                                }
                            }
                        }
                    }
                } else {
                    groupInfoProvider.postGroupReplace(download.group, download, Reason.DOWNLOAD_CANCELLED)
                }
                val downloadObserverSet = downloadsObserverMap[download.id]
                downloadObserverSet?.forEach {
                    val observer = it.get()
                    if (observer != null) {
                        uiHandler.post {
                            observer.onChanged(download, Reason.DOWNLOAD_CANCELLED)
                        }
                    }
                }
            }
        }

        override fun onRemoved(download: Download) {
            synchronized(lock) {
                shownNotificationIds.remove(download.id)
                fetchNotificationHandler.post {
                    synchronized(lock) {
                        for (fetchNotificationManager in fetchNotificationManagerList) {
                            if (fetchNotificationManager.postDownloadUpdate(download)) break
                        }
                    }
                }
                fetchListenerMap.values.forEach {
                    val iterator = it.iterator()
                    while (iterator.hasNext()) {
                        val fetchListener = iterator.next().get()
                        if (fetchListener == null) {
                            iterator.remove()
                        } else {
                            uiHandler.post {
                                if (isRegistered(fetchListener)) {
                                    fetchListener.onRemoved(download)
                                }
                            }
                        }
                    }
                }
                if (fetchGroupListenerMap.isNotEmpty()) {
                    val groupId = download.group
                    val fetchGroup = groupInfoProvider.getGroupReplace(groupId, download, Reason.DOWNLOAD_REMOVED)
                    fetchGroupListenerMap.values.forEach {
                        val iterator = it.iterator()
                        while (iterator.hasNext()) {
                            val fetchListener = iterator.next().get()
                            if (fetchListener == null) {
                                iterator.remove()
                            } else {
                                uiHandler.post {
                                    if (isRegistered(fetchListener)) {
                                        fetchListener.onRemoved(groupId, download, fetchGroup)
                                    }
                                }
                            }
                        }
                    }
                } else {
                    groupInfoProvider.postGroupReplace(download.group, download, Reason.DOWNLOAD_REMOVED)
                }
                val downloadObserverSet = downloadsObserverMap[download.id]
                downloadObserverSet?.forEach {
                    val observer = it.get()
                    if (observer != null) {
                        uiHandler.post {
                            observer.onChanged(download, Reason.DOWNLOAD_REMOVED)
                        }
                    }
                }
            }
        }

        override fun onDeleted(download: Download) {
            synchronized(lock) {
                shownNotificationIds.remove(download.id)
                fetchNotificationHandler.post {
                    synchronized(lock) {
                        for (fetchNotificationManager in fetchNotificationManagerList) {
                            if (fetchNotificationManager.postDownloadUpdate(download)) break
                        }
                    }
                }
                fetchListenerMap.values.forEach {
                    val iterator = it.iterator()
                    while (iterator.hasNext()) {
                        val fetchListener = iterator.next().get()
                        if (fetchListener == null) {
                            iterator.remove()
                        } else {
                            uiHandler.post {
                                if (isRegistered(fetchListener)) {
                                    fetchListener.onDeleted(download)
                                }
                            }
                        }
                    }
                }
                if (fetchGroupListenerMap.isNotEmpty()) {
                    val groupId = download.group
                    val fetchGroup = groupInfoProvider.getGroupReplace(groupId, download, Reason.DOWNLOAD_DELETED)
                    fetchGroupListenerMap.values.forEach {
                        val iterator = it.iterator()
                        while (iterator.hasNext()) {
                            val fetchListener = iterator.next().get()
                            if (fetchListener == null) {
                                iterator.remove()
                            } else {
                                uiHandler.post {
                                    if (isRegistered(fetchListener)) {
                                        fetchListener.onDeleted(groupId, download, fetchGroup)
                                    }
                                }
                            }
                        }
                    }
                } else {
                    groupInfoProvider.postGroupReplace(download.group, download, Reason.DOWNLOAD_DELETED)
                }
                val downloadObserverSet = downloadsObserverMap[download.id]
                downloadObserverSet?.forEach {
                    val observer = it.get()
                    if (observer != null) {
                        uiHandler.post {
                            observer.onChanged(download, Reason.DOWNLOAD_DELETED)
                        }
                    }
                }
            }
        }
    }

    fun clearAll() {
        synchronized(lock) {
            fetchListenerMap.clear()
            fetchGroupListenerMap.clear()
            fetchNotificationManagerList.clear()
            notificationManagerUsers.clear()
            shownNotificationIds.clear()
            downloadsObserverMap.clear()
            // clearAll() runs when the namespace is torn down. Quit the notification thread too, or every
            // getInstance()/close() cycle leaks one live "FetchNotificationsIO" thread. quitSafely() still runs
            // work already queued, such as cancelling ongoing notifications during close; removing pending
            // messages first dropped that and left notifications with dead buttons.
            fetchNotificationHandler.looper.quitSafely()
        }
    }

    fun close() {
        synchronized(lock) {
            try {
                fetchNotificationHandler.looper.quitSafely()
            } catch (_: Exception) {
            }
        }
    }

    fun addFetchObserversForDownload(downloadId: Int, vararg fetchObservers: FetchObserver<Download>) {
        synchronized(lock) {
            val newFetchObservers = fetchObservers.distinct()
            val set = downloadsObserverMap[downloadId] ?: mutableListOf()
            val attachedObservers = set.mapNotNull { it.get() }
            val addedObservers = mutableListOf<FetchObserver<Download>>()
            for (fetchObserver in newFetchObservers) {
                if (!attachedObservers.contains(fetchObserver)) {
                    set.add(WeakReference(fetchObserver))
                    addedObservers.add(fetchObserver)
                }
            }
            val download = downloadProvider.getDownload(downloadId)
            if (download != null) {
                uiHandler.post {
                    for (addedObserver in addedObservers) {
                        addedObserver.onChanged(download, Reason.OBSERVER_ATTACHED)
                    }
                }
            }
            downloadsObserverMap[downloadId] = set
        }
    }

    fun removeFetchObserversForDownload(downloadId: Int, vararg fetchObservers: FetchObserver<Download>) {
        synchronized(lock) {
            for (fetchObserver in fetchObservers) {
                val iterator = downloadsObserverMap[downloadId]?.iterator()
                if (iterator != null) {
                    while (iterator.hasNext()) {
                        val reference = iterator.next()
                        if (reference.get() == fetchObserver) {
                            iterator.remove()
                            break
                        }
                    }
                }
            }
        }
    }

}