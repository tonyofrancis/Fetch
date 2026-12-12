package com.tonyodev.fetch2.fetch

import android.os.Handler
import android.os.Looper
import com.tonyodev.fetch2.Download
import com.tonyodev.fetch2.FetchConfiguration
import com.tonyodev.fetch2.Status
import com.tonyodev.fetch2.util.defaultNoError
import com.tonyodev.fetch2.database.*
import com.tonyodev.fetch2.downloader.DownloadManager
import com.tonyodev.fetch2.downloader.DownloadManagerCoordinator
import com.tonyodev.fetch2.downloader.DownloadManagerImpl
import com.tonyodev.fetch2.helper.DownloadInfoUpdater
import com.tonyodev.fetch2.helper.PriorityBackoffResetCallback
import com.tonyodev.fetch2.helper.PriorityListProcessor
import com.tonyodev.fetch2.helper.PriorityListProcessorImpl
import com.tonyodev.fetch2.provider.DownloadProvider
import com.tonyodev.fetch2.provider.GroupInfoProvider
import com.tonyodev.fetch2.provider.NetworkInfoProvider
import com.tonyodev.fetch2.util.deleteAllInFolderForId
import com.tonyodev.fetch2.util.getRequestForDownload
import com.tonyodev.fetch2core.HandlerWrapper

object FetchModulesBuilder {

    private val lock = Any()
    private val holderMap = mutableMapOf<String, Holder>()
    val mainUIHandler = Handler(Looper.getMainLooper())

    fun buildModulesFromPrefs(fetchConfiguration: FetchConfiguration): Modules {
        return synchronized(lock) {
            val holder = holderMap[fetchConfiguration.namespace] ?: createHolder(fetchConfiguration).also {
                holderMap[fetchConfiguration.namespace] = it
            }
            val modules = Modules(fetchConfiguration, holder)
            modules.handlerWrapper.incrementUsageCounter()
            modules
        }
    }

    private fun createHolder(fetchConfiguration: FetchConfiguration): Holder {
        val newHandlerWrapper = HandlerWrapper(fetchConfiguration.namespace, fetchConfiguration.backgroundHandler)
        val liveSettings = LiveSettings(fetchConfiguration.namespace)
        val newDatabaseManager = fetchConfiguration.fetchDatabaseManager
                ?: FetchDatabaseManagerImpl(
                        context = fetchConfiguration.appContext,
                        namespace = fetchConfiguration.namespace,
                        logger = fetchConfiguration.logger,
                        migrations = DownloadDatabase.getMigrations(),
                        liveSettings = liveSettings,
                        fileExistChecksEnabled = fetchConfiguration.fileExistChecksEnabled,
                        // The app's resolver, not a fresh DefaultStorageResolver: with a custom resolver the
                        // default one couldn't see the files, so every paused download was reset to 0 bytes.
                        defaultStorageResolver = fetchConfiguration.storageResolver)
        val databaseManagerWrapper = FetchDatabaseManagerWrapper(newDatabaseManager)
        val downloadProvider = DownloadProvider(databaseManagerWrapper)
        val downloadManagerCoordinator = DownloadManagerCoordinator(fetchConfiguration.namespace)
        val groupInfoProvider = GroupInfoProvider(fetchConfiguration.namespace, downloadProvider)
        val listenerCoordinator = ListenerCoordinator(fetchConfiguration.namespace, groupInfoProvider, downloadProvider, mainUIHandler)
        // One provider per namespace: each one registers a ConnectivityManager callback, and only the
        // holder's is unregistered at teardown. Creating one per instance leaked callbacks until
        // registerNetworkCallback threw TooManyRequestsException.
        val networkInfoProvider = NetworkInfoProvider(fetchConfiguration.appContext, fetchConfiguration.internetCheckUrl, fetchConfiguration.logger)
        // The download manager and queue are per namespace too. Per instance, N instances on a namespace
        // ran up to N x the concurrent limit from the shared database, and closing one instance interrupted
        // downloads that belonged to the others and left them stuck in DOWNLOADING.
        val downloadInfoUpdater = DownloadInfoUpdater(databaseManagerWrapper)
        val downloadManager = DownloadManagerImpl(
                httpDownloader = fetchConfiguration.httpDownloader,
                concurrentLimit = fetchConfiguration.concurrentLimit,
                progressReportingIntervalMillis = fetchConfiguration.progressReportingIntervalMillis,
                logger = fetchConfiguration.logger,
                networkInfoProvider = networkInfoProvider,
                retryOnNetworkGain = fetchConfiguration.retryOnNetworkGain,
                downloadInfoUpdater = downloadInfoUpdater,
                downloadManagerCoordinator = downloadManagerCoordinator,
                listenerCoordinator = listenerCoordinator,
                fileServerDownloader = fetchConfiguration.fileServerDownloader,
                hashCheckingEnabled = fetchConfiguration.hashCheckingEnabled,
                storageResolver = fetchConfiguration.storageResolver,
                namespace = fetchConfiguration.namespace,
                groupInfoProvider = groupInfoProvider,
                globalAutoRetryMaxAttempts = fetchConfiguration.maxAutoRetryAttempts,
                preAllocateFileOnCreation = fetchConfiguration.preAllocateFileOnCreation
        )
        val priorityListProcessor = PriorityListProcessorImpl(
                handlerWrapper = newHandlerWrapper,
                downloadProvider = downloadProvider,
                downloadManager = downloadManager,
                networkInfoProvider = networkInfoProvider,
                logger = fetchConfiguration.logger,
                listenerCoordinator = listenerCoordinator,
                downloadConcurrentLimit = fetchConfiguration.concurrentLimit,
                namespace = fetchConfiguration.namespace,
                prioritySort = fetchConfiguration.prioritySort)
        downloadManager.priorityBackoffResetCallback = priorityListProcessor
        priorityListProcessor.globalNetworkType = fetchConfiguration.globalNetworkType
        databaseManagerWrapper.delegate = object : FetchDatabaseManager.Delegate<DownloadInfo> {
            override fun deleteTempFilesForDownload(downloadInfo: DownloadInfo) {
                val tempDir = fetchConfiguration.storageResolver
                        .getDirectoryForFileDownloaderTypeParallel(getRequestForDownload(downloadInfo))
                deleteAllInFolderForId(downloadInfo.id, tempDir)
            }
        }
        return Holder(newHandlerWrapper, databaseManagerWrapper, downloadProvider, groupInfoProvider, mainUIHandler,
                downloadManagerCoordinator, listenerCoordinator, networkInfoProvider, downloadManager, priorityListProcessor,
                liveSettings, fetchConfiguration.fetchDatabaseManager == null)
    }

    fun removeNamespaceInstanceReference(namespace: String) {
        synchronized(lock) {
            val holder = holderMap[namespace]
            if (holder != null) {
                holder.handlerWrapper.decrementUsageCounter()
                if (holder.handlerWrapper.usageCount() == 0) {
                    stopDownloadsAndRequeue(holder)
                    holder.handlerWrapper.close()
                    holder.listenerCoordinator.clearAll()
                    holder.listenerCoordinator.close()
                    holder.groupInfoProvider.clear()
                    // A manager the app supplied belongs to the app, like a background handler it supplied.
                    // Closing it made the configuration unusable: the next instance built from it got a
                    // closed database and every call failed.
                    if (holder.ownsDatabaseManager) {
                        holder.fetchDatabaseManagerWrapper.close()
                    }
                    holder.downloadManagerCoordinator.clearAll()
                    holder.networkInfoProvider.unregisterAllNetworkChangeListeners()
                    holderMap.remove(namespace)
                }
            }
        }
    }

    /**
     * Stops the namespace's queue and downloads when its last instance closes, and puts interrupted downloads
     * back to QUEUED so they continue the next time the namespace is opened.
     */
    private fun stopDownloadsAndRequeue(holder: Holder) {
        try {
            val activeIds = holder.downloadManager.getActiveDownloadsIds()
            holder.priorityListProcessor.stop()
            holder.priorityListProcessor.close()
            holder.downloadManager.close()
            if (activeIds.isNotEmpty()) {
                val downloads = holder.fetchDatabaseManagerWrapper.get(activeIds).filterNotNull()
                        .filter { it.status == Status.DOWNLOADING }
                downloads.forEach {
                    it.status = Status.QUEUED
                    it.error = defaultNoError
                }
                holder.fetchDatabaseManagerWrapper.update(downloads)
            }
        } catch (e: Exception) {
            holder.fetchDatabaseManagerWrapper.logger.e("Failed to stop downloads for ${holder.handlerWrapper.namespace}", e)
        }
    }

    data class Holder(val handlerWrapper: HandlerWrapper,
                      val fetchDatabaseManagerWrapper: FetchDatabaseManagerWrapper,
                      val downloadProvider: DownloadProvider,
                      val groupInfoProvider: GroupInfoProvider,
                      val uiHandler: Handler,
                      val downloadManagerCoordinator: DownloadManagerCoordinator,
                      val listenerCoordinator: ListenerCoordinator,
                      val networkInfoProvider: NetworkInfoProvider,
                      val downloadManager: DownloadManager,
                      val priorityListProcessor: PriorityListProcessor<Download>,
                      val liveSettings: LiveSettings = LiveSettings(handlerWrapper.namespace),
                      val ownsDatabaseManager: Boolean = true)

    /** What one Fetch instance needs. Everything except the FetchHandler is shared by the namespace. */
    class Modules(val fetchConfiguration: FetchConfiguration, holder: Holder) {

        val handlerWrapper: HandlerWrapper = holder.handlerWrapper
        val fetchDatabaseManagerWrapper: FetchDatabaseManagerWrapper = holder.fetchDatabaseManagerWrapper
        val uiHandler: Handler = holder.uiHandler
        val listenerCoordinator: ListenerCoordinator = holder.listenerCoordinator
        val networkInfoProvider: NetworkInfoProvider = holder.networkInfoProvider
        /**
         * This instance's id in the shared ListenerCoordinator, or null with a custom FetchHandler. FetchImpl uses
         * it to unregister a listener at once from any thread without touching the FetchHandler.
         */
        val listenerId: Int?
        private val handlerListenerId = java.util.UUID.randomUUID().hashCode()
        val fetchHandler: FetchHandler = fetchConfiguration.fetchHandler ?: FetchHandlerImpl(
                namespace = fetchConfiguration.namespace,
                fetchDatabaseManagerWrapper = holder.fetchDatabaseManagerWrapper,
                downloadManager = holder.downloadManager,
                priorityListProcessor = holder.priorityListProcessor,
                logger = fetchConfiguration.logger,
                autoStart = fetchConfiguration.autoStart,
                httpDownloader = fetchConfiguration.httpDownloader,
                fileServerDownloader = fetchConfiguration.fileServerDownloader,
                listenerCoordinator = holder.listenerCoordinator,
                uiHandler = holder.uiHandler,
                storageResolver = fetchConfiguration.storageResolver,
                fetchNotificationManager = fetchConfiguration.fetchNotificationManager,
                groupInfoProvider = holder.groupInfoProvider,
                prioritySort = fetchConfiguration.prioritySort,
                createFileOnEnqueue = fetchConfiguration.createFileOnEnqueue,
                listenerId = handlerListenerId,
                liveSettings = holder.liveSettings,
                context = fetchConfiguration.appContext)

        init {
            listenerId = if (fetchConfiguration.fetchHandler == null) handlerListenerId else null
        }

    }

}
