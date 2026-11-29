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

    private val lock = Any()

    @Volatile
    override var interrupted = false
        set(value) {
            synchronized(lock) {
                field = value
            }
        }

    internal fun claimDestination(info: DownloadInfo, path: String) = downloadInfoUpdater.claimDestination(info, path)

    override fun onStarted(download: Download, downloadBlocks: List<DownloadBlock>, totalBlocks: Int) {
        val shouldNotify = synchronized(lock) {
            if (!interrupted) {
                val downloadInfo = download as DownloadInfo
                downloadInfo.status = Status.DOWNLOADING
                downloadInfoUpdater.update(downloadInfo)
                true
            } else {
                false
            }
        }
        if (shouldNotify) {
            fetchListener.onStarted(download, downloadBlocks, totalBlocks)
        }
    }

    override fun onProgress(download: Download, etaInMilliSeconds: Long, downloadedBytesPerSecond: Long) {
        if (!interrupted) {
            fetchListener.onProgress(download, etaInMilliSeconds, downloadedBytesPerSecond)
        }
    }

    override fun onDownloadBlockUpdated(download: Download, downloadBlock: DownloadBlock, totalBlocks: Int) {
        if (!interrupted) {
            fetchListener.onDownloadBlockUpdated(download, downloadBlock, totalBlocks)
        }
    }

    override fun onError(download: Download, error: Error, throwable: Throwable?) {
        val outcome = synchronized(lock) {
            if (!interrupted) {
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
                    1
                } else if (download.autoRetryAttempts < maxAutoRetryAttempts) {
                    download.autoRetryAttempts += 1
                    downloadInfo.status = Status.QUEUED
                    downloadInfo.error = defaultNoError
                    downloadInfoUpdater.update(downloadInfo)
                    1
                } else {
                    downloadInfo.status = Status.FAILED
                    downloadInfoUpdater.update(downloadInfo)
                    2
                }
            } else {
                0
            }
        }
        when (outcome) {
            1 -> fetchListener.onQueued(download, true)
            2 -> fetchListener.onError(download, error, throwable)
        }
    }

    override fun onComplete(download: Download) {
        val shouldNotify = synchronized(lock) {
            if (!interrupted) {
                val downloadInfo = download as DownloadInfo
                downloadInfo.status = Status.COMPLETED
                downloadInfoUpdater.update(downloadInfo)
                true
            } else {
                false
            }
        }
        if (shouldNotify) {
            fetchListener.onCompleted(download)
        }
    }

    override fun saveDownloadProgress(download: Download) {
        synchronized(lock) {
            if (!interrupted) {
                val downloadInfo = download as DownloadInfo
                downloadInfo.status = Status.DOWNLOADING
                downloadInfoUpdater.updateFileBytesInfoAndStatusOnly(downloadInfo)
            }
        }
    }

    override fun getNewDownloadInfoInstance(): DownloadInfo {
        return downloadInfoUpdater.getNewDownloadInfoInstance()
    }

}