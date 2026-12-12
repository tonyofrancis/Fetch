package com.tonyodev.fetch2.helper

import com.tonyodev.fetch2.*
import com.tonyodev.fetch2.database.DownloadInfo
import com.tonyodev.fetch2.downloader.FileDownloader
import com.tonyodev.fetch2.util.defaultNoError
import com.tonyodev.fetch2.Status
import com.tonyodev.fetch2.util.DEFAULT_GLOBAL_AUTO_RETRY_ATTEMPTS
import com.tonyodev.fetch2core.DownloadBlock


class FileDownloaderDelegate(private val downloadInfoUpdater: DownloadInfoUpdater,
                             private val fetchListener: FetchListener,
                             private val retryOnNetworkGain: Boolean,
                             private val globalAutoRetryMaxAttempts: Int) : FileDownloader.Delegate {

    /**
     * Guards each "not interrupted? then write" step. Setting [interrupted] waits for a write already in progress,
     * so once a pause or cancel has interrupted the worker, nothing it does can overwrite the status the caller
     * writes next. Without this a pause landing between the check and the write left the row DOWNLOADING with no
     * worker behind it.
     */
    private val lock = Any()

    @Volatile
    private var interruptedFlag = false

    override var interrupted: Boolean
        get() = interruptedFlag
        set(value) {
            synchronized(lock) {
                interruptedFlag = value
            }
        }

    /**
     * Records that the download now writes to [path] (the resolver picked another name for its file).
     * Returns false, recording nothing, when the download was interrupted first.
     */
    internal fun claimDestination(info: DownloadInfo, path: String): Boolean {
        var claimed = false
        ifNotInterrupted {
            downloadInfoUpdater.claimDestination(info, path)
            claimed = true
        }
        return claimed
    }

    private inline fun ifNotInterrupted(action: () -> Unit) {
        synchronized(lock) {
            if (!interruptedFlag) {
                action()
            }
        }
    }

    override fun onStarted(download: Download, downloadBlocks: List<DownloadBlock>, totalBlocks: Int) {
        ifNotInterrupted {
            val downloadInfo = download as DownloadInfo
            downloadInfo.status = Status.DOWNLOADING
            downloadInfoUpdater.update(downloadInfo)
            fetchListener.onStarted(download, downloadBlocks, totalBlocks)
        }
    }

    override fun onProgress(download: Download, etaInMilliSeconds: Long, downloadedBytesPerSecond: Long) {
        ifNotInterrupted {
            fetchListener.onProgress(download, etaInMilliSeconds, downloadedBytesPerSecond)
        }
    }

    override fun onDownloadBlockUpdated(download: Download, downloadBlock: DownloadBlock, totalBlocks: Int) {
        ifNotInterrupted {
            fetchListener.onDownloadBlockUpdated(download, downloadBlock, totalBlocks)
        }
    }

    override fun onError(download: Download, error: Error, throwable: Throwable?) {
        ifNotInterrupted {
            val maxAutoRetryAttempts = if (globalAutoRetryMaxAttempts != DEFAULT_GLOBAL_AUTO_RETRY_ATTEMPTS) {
                globalAutoRetryMaxAttempts
            } else {
                download.autoRetryMaxAttempts
            }
            val downloadInfo = download as DownloadInfo
            if (retryOnNetworkGain && downloadInfo.error == Error.NO_NETWORK_CONNECTION) {
                downloadInfo.status = Status.QUEUED
                downloadInfo.error = defaultNoError
                downloadInfoUpdater.update(downloadInfo)
                fetchListener.onQueued(download, true)
            } else if (download.autoRetryAttempts < maxAutoRetryAttempts) {
                download.autoRetryAttempts += 1
                downloadInfo.status = Status.QUEUED
                downloadInfo.error = defaultNoError
                downloadInfoUpdater.update(downloadInfo)
                fetchListener.onQueued(download, true)
            } else {
                downloadInfo.status = Status.FAILED
                downloadInfoUpdater.update(downloadInfo)
                fetchListener.onError(download, error, throwable)
            }
        }
    }

    override fun onComplete(download: Download) {
        ifNotInterrupted {
            val downloadInfo = download as DownloadInfo
            downloadInfo.status = Status.COMPLETED
            downloadInfoUpdater.update(downloadInfo)
            fetchListener.onCompleted(download)
        }
    }

    override fun saveDownloadProgress(download: Download) {
        ifNotInterrupted {
            val downloadInfo = download as DownloadInfo
            downloadInfo.status = Status.DOWNLOADING
            downloadInfoUpdater.updateFileBytesInfoAndStatusOnly(downloadInfo)
        }
    }

    override fun getNewDownloadInfoInstance(): DownloadInfo {
        return downloadInfoUpdater.getNewDownloadInfoInstance()
    }

}