package com.tonyodev.fetch2.fetch

import android.os.Handler
import android.os.Looper
import com.tonyodev.fetch2.Download
import com.tonyodev.fetch2.FetchConfiguration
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
import java.lang.ref.WeakReference

object FetchModulesBuilder {

    private val lock = Any()
    private val holderMap = mutableMapOf<String, Holder>()
    val mainUIHandler = Handler(Looper.getMainLooper())

    fun buildModulesFromPrefs(fetchConfiguration: FetchConfiguration): Modules {
        return synchronized(lock) {
            val existingHolder = holderMap[fetchConfiguration.namespace]
            val holder = existingHolder ?: run {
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
                                defaultStorageResolver = fetchConfiguration.storageResolver)
                val databaseManagerWrapper = FetchDatabaseManagerWrapper(newDatabaseManager)
                val downloadProvider = DownloadProvider(databaseManagerWrapper)
                val downloadManagerCoordinator = DownloadManagerCoordinator(fetchConfiguration.namespace)
                val groupInfoProvider = GroupInfoProvider(fetchConfiguration.namespace, downloadProvider)
                val listenerCoordinator = ListenerCoordinator(fetchConfiguration.namespace, groupInfoProvider, downloadProvider, mainUIHandler)
                val networkInfoProvider = NetworkInfoProvider(fetchConfiguration.appContext, fetchConfiguration.internetCheckUrl)
                val createdHolder = Holder(
                        handlerWrapper = newHandlerWrapper,
                        fetchDatabaseManagerWrapper = databaseManagerWrapper,
                        downloadProvider = downloadProvider,
                        groupInfoProvider = groupInfoProvider,
                        uiHandler = mainUIHandler,
                        downloadManagerCoordinator = downloadManagerCoordinator,
                        listenerCoordinator = listenerCoordinator,
                        networkInfoProvider = networkInfoProvider)
                holderMap[fetchConfiguration.namespace] = createdHolder
                createdHolder
            }
            val modules = Modules(
                    fetchConfiguration = fetchConfiguration,
                    handlerWrapper = holder.handlerWrapper,
                    fetchDatabaseManagerWrapper = holder.fetchDatabaseManagerWrapper,
                    downloadProvider = holder.downloadProvider,
                    groupInfoProvider = holder.groupInfoProvider,
                    uiHandler = holder.uiHandler,
                    downloadManagerCoordinator = holder.downloadManagerCoordinator,
                    listenerCoordinator = holder.listenerCoordinator,
                    networkInfoProvider = holder.networkInfoProvider,
                    backoffResetCallbacks = holder.backoffResetCallbacks)
            modules.handlerWrapper.incrementUsageCounter()
            modules
        }
    }

    fun removeNamespaceInstanceReference(namespace: String) {
        synchronized(lock) {
            val holder = holderMap[namespace]
            if (holder != null) {
                holder.handlerWrapper.decrementUsageCounter()
                if (holder.handlerWrapper.usageCount() == 0) {
                    holder.handlerWrapper.close()
                    holder.listenerCoordinator.clearAll()
                    holder.listenerCoordinator.close()
                    holder.groupInfoProvider.clear()
                    holder.fetchDatabaseManagerWrapper.close()
                    holder.downloadManagerCoordinator.clearAll()
                    holder.networkInfoProvider.unregisterAllNetworkChangeListeners()
                    synchronized(holder.backoffResetCallbacks) {
                        holder.backoffResetCallbacks.clear()
                    }
                    holderMap.remove(namespace)
                }
            }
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
                      val backoffResetCallbacks: MutableList<WeakReference<PriorityBackoffResetCallback>> = mutableListOf())

    class Modules @JvmOverloads constructor(val fetchConfiguration: FetchConfiguration,
                  val handlerWrapper: HandlerWrapper,
                  val fetchDatabaseManagerWrapper: FetchDatabaseManagerWrapper,
                  downloadProvider: DownloadProvider,
                  groupInfoProvider: GroupInfoProvider,
                  val uiHandler: Handler,
                  downloadManagerCoordinator: DownloadManagerCoordinator,
                  val listenerCoordinator: ListenerCoordinator,
                  val networkInfoProvider: NetworkInfoProvider = NetworkInfoProvider(fetchConfiguration.appContext, fetchConfiguration.internetCheckUrl),
                  backoffResetCallbacks: MutableList<WeakReference<PriorityBackoffResetCallback>> = mutableListOf()) {

        private val downloadManager: DownloadManager
        private val priorityListProcessor: PriorityListProcessor<Download>
        private val downloadInfoUpdater = DownloadInfoUpdater(fetchDatabaseManagerWrapper)
        val fetchHandler: FetchHandler

        init {
            val namespaceBackoffDispatcher = object : PriorityBackoffResetCallback {
                override fun onResetBackoffTime(namespace: String?) {
                    val liveCallbacks = synchronized(backoffResetCallbacks) {
                        val iterator = backoffResetCallbacks.iterator()
                        val list = mutableListOf<PriorityBackoffResetCallback>()
                        while (iterator.hasNext()) {
                            val callback = iterator.next().get()
                            if (callback == null) {
                                iterator.remove()
                            } else {
                                list.add(callback)
                            }
                        }
                        list
                    }
                    liveCallbacks.forEach { it.onResetBackoffTime(namespace) }
                }
            }
            downloadManager = DownloadManagerImpl(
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
            priorityListProcessor = PriorityListProcessorImpl(
                    handlerWrapper = handlerWrapper,
                    downloadProvider = downloadProvider,
                    downloadManager = downloadManager,
                    networkInfoProvider = networkInfoProvider,
                    logger = fetchConfiguration.logger,
                    listenerCoordinator = listenerCoordinator,
                    downloadConcurrentLimit = fetchConfiguration.concurrentLimit,
                    namespace = fetchConfiguration.namespace,
                    prioritySort = fetchConfiguration.prioritySort)
            synchronized(backoffResetCallbacks) {
                backoffResetCallbacks.add(WeakReference(priorityListProcessor))
            }
            priorityListProcessor.namespaceBackoffResetCallback = namespaceBackoffDispatcher
            downloadManager.priorityBackoffResetCallback = namespaceBackoffDispatcher
            priorityListProcessor.globalNetworkType = fetchConfiguration.globalNetworkType
            fetchHandler = fetchConfiguration.fetchHandler ?: FetchHandlerImpl(
                    namespace = fetchConfiguration.namespace,
                    fetchDatabaseManagerWrapper = fetchDatabaseManagerWrapper,
                    downloadManager = downloadManager,
                    priorityListProcessor = priorityListProcessor,
                    logger = fetchConfiguration.logger,
                    autoStart = fetchConfiguration.autoStart,
                    httpDownloader = fetchConfiguration.httpDownloader,
                    fileServerDownloader = fetchConfiguration.fileServerDownloader,
                    listenerCoordinator = listenerCoordinator,
                    uiHandler = uiHandler,
                    storageResolver = fetchConfiguration.storageResolver,
                    fetchNotificationManager = fetchConfiguration.fetchNotificationManager,
                    groupInfoProvider = groupInfoProvider,
                    prioritySort = fetchConfiguration.prioritySort,
                    createFileOnEnqueue = fetchConfiguration.createFileOnEnqueue)
            fetchDatabaseManagerWrapper.delegate = object : FetchDatabaseManager.Delegate<DownloadInfo> {
                override fun deleteTempFilesForDownload(downloadInfo: DownloadInfo) {
                    val tempDir = fetchConfiguration.storageResolver
                            .getDirectoryForFileDownloaderTypeParallel(getRequestForDownload(downloadInfo))
                    deleteAllInFolderForId(downloadInfo.id, tempDir)
                }
            }
        }

    }

}