package com.tonyodev.fetch2.downloader

import com.tonyodev.fetch2.*
import com.tonyodev.fetch2.exception.FetchException
import com.tonyodev.fetch2.helper.FileDownloaderDelegate
import com.tonyodev.fetch2.provider.NetworkInfoProvider
import com.tonyodev.fetch2.util.*
import com.tonyodev.fetch2core.*
import java.io.*
import java.net.HttpURLConnection
import kotlin.math.ceil

class SequentialFileDownloaderImpl(private val initialDownload: Download,
                                   private val downloader: Downloader<*, *>,
                                   private val progressReportingIntervalMillis: Long,
                                   private val logger: Logger,
                                   private val networkInfoProvider: NetworkInfoProvider,
                                   private val retryOnNetworkGain: Boolean,
                                   private val hashCheckingEnabled: Boolean,
                                   private val storageResolver: StorageResolver,
                                   private val preAllocateFileOnCreation: Boolean) : FileDownloader {

    @Volatile
    override var interrupted = false
        set(value) {
            (delegate as? FileDownloaderDelegate)?.interrupted = value
            field = value
        }
    @Volatile
    override var terminated = false
        set(value) {
            (delegate as? FileDownloaderDelegate)?.interrupted = value
            field = value
        }

    override val completedDownload: Boolean
        get() {
            return isDownloadComplete()
        }

    override var delegate: FileDownloader.Delegate? = null
    @Volatile
    private var total: Long = -1L
    @Volatile
    private var totalUnknown = false
    @Volatile
    private var downloaded: Long = 0
    @Volatile
    private var responseSuccessful = false
    private var estimatedTimeRemainingInMilliseconds: Long = -1
    private val downloadInfo by lazy { initialDownload.toDownloadInfo(delegate!!.getNewDownloadInfoInstance()) }
    private var averageDownloadedBytesPerSecond = 0.0
    private val movingAverageCalculator = AverageCalculator(5)
    private val downloadBlock = {
        val downloadBlock = DownloadBlockInfo()
        downloadBlock.blockPosition = 1
        downloadBlock.downloadId = initialDownload.id
        downloadBlock
    }()
    private val totalDownloadBlocks = 1

    override val download: Download
        get () {
            downloadInfo.downloaded = downloaded
            downloadInfo.total = total
            return downloadInfo
        }

    private val destination by lazy { DownloadDestination(downloadInfo, storageResolver, networkInfoProvider.context) }

    override fun run() {
        var input: BufferedInputStream? = null
        var response: Downloader.Response? = null
        try {
            total = initialDownload.total
            // Every byte was received but the download was never completed (the process died first). With
            // hash checking the bytes are downloaded again so they can be verified. Without it the resume
            // below asks for the bytes past the end, and the server's 416 completes the download.
            val fullyReceived = total > 0 && initialDownload.downloaded >= total
            downloaded = when {
                fullyReceived && hashCheckingEnabled -> 0
                fullyReceived -> total
                else -> initialDownload.downloaded
            }
            downloadInfo.downloaded = downloaded
            downloadInfo.total = total
            if (!interrupted && !terminated) {
                val canResume = destination.open(hashCheckingEnabled, delegate)
                val tempDir = storageResolver.getDirectoryForFileDownloaderTypeParallel(getRequestForDownload(downloadInfo))
                val previous = savedSliceLayout(downloadInfo.id, tempDir, total)
                if (previous != null) {
                    // A parallel byte count includes disjoint slices. Only slice one is contiguous.
                    downloaded = minOf(downloaded, previous.bytesPerFileSlice,
                            getSavedDownloadedInfo(downloadInfo.id, 1, tempDir))
                }
                if (!canResume) downloaded = 0 else downloaded = minOf(downloaded, destination.length)
                var request = getRequestForDownload(downloadInfo, rangeStart = downloaded)
                response = downloader.execute(request, interruptMonitor)
                if (response != null && downloaded > 0 && downloaded == total && !interrupted && !terminated
                        && response.code == HTTP_RANGE_NOT_SATISFIABLE
                        && getContentRangeTotal(response.responseHeaders).let { it < 0 || it == total }) {
                    // Nothing is left to send: the saved bytes are the whole file.
                    responseSuccessful = true
                } else if (response != null && downloaded > 0 && !interrupted && !terminated
                        && (remoteSizeChanged(response) || remoteEntityChanged(response)
                                || response.code == HTTP_RANGE_NOT_SATISFIABLE)) {
                    // The remote file is no longer the one the saved bytes came from: it changed size, its
                    // ETag changed (a server that ignores If-Range still answers 206), or the saved offset is
                    // past its end (every retry then got the same 416). Appending the rest of the new file to
                    // the start of the old one produced a corrupt file, so download it again.
                    logger.d("FileDownloader remote file changed, restarting $download")
                    downloader.disconnect(response)
                    downloaded = 0
                    downloadInfo.entityTag = null
                    request = getRequestForDownload(downloadInfo, rangeStart = 0)
                    response = downloader.execute(request, interruptMonitor)
                }
                val isResponseSuccessful = response?.isSuccessful ?: false
                if (!interrupted && !terminated && response != null && isResponseSuccessful) {
                    responseSuccessful = true
                    // Only a 206 continues from the saved offset. Any other success code sends the whole body
                    // from byte 0, so the counter must restart too or it won't match the bytes on disk.
                    if (response.code != HttpURLConnection.HTTP_PARTIAL) {
                        downloaded = 0L
                    }
                    val tag = response.strongEntityTag()
                    if (downloaded > 0 && downloadInfo.entityTag != null && tag != null && tag != downloadInfo.entityTag) {
                        throw FetchException(RESPONSE_NOT_SUCCESSFUL)
                    }
                    downloadInfo.entityTag = tag ?: downloadInfo.entityTag.takeIf { downloaded > 0 }
                    val rangeTotal = getContentRangeTotal(response.responseHeaders)
                    total = when {
                        response.code != HttpURLConnection.HTTP_PARTIAL -> response.contentLength
                        rangeTotal >= 0 -> rangeTotal
                        initialDownload.total > 0 && (response.contentLength == initialDownload.total ||
                                response.contentLength == initialDownload.total - downloaded) -> initialDownload.total
                        getHeaderValue(response.responseHeaders, "Content-Length") != null && response.contentLength >= 0 ->
                            downloaded + response.contentLength
                        else -> response.contentLength // 3.4.1 custom downloaders report the full resource size.
                    }
                    totalUnknown = total < 0
                    val seekPosition = if (response.code == HttpURLConnection.HTTP_PARTIAL) {
                        logger.d("FileDownloader resuming Download $download")
                        downloaded
                    } else {
                        logger.d("FileDownloader starting Download $download")
                        0L
                    }
                    downloadInfo.downloaded = downloaded
                    downloadInfo.total = total
                    if (preAllocateFileOnCreation && downloaded == 0L) destination.preAllocate(total)
                    val outputResourceWrapper = destination.writer
                    outputResourceWrapper.setWriteOffset(seekPosition)
                    if (!interrupted && !terminated) {
                        val bufferSize = downloader.getRequestBufferSize(request)
                        input = BufferedInputStream(response.byteStream, bufferSize)
                        downloadInfo.downloaded = downloaded
                        downloadInfo.total = total
                        downloadBlock.downloadedBytes = downloaded
                        downloadBlock.startByte = seekPosition
                        downloadBlock.endByte = total
                        if (!terminated && !interrupted) {
                            downloadInfo.etaInMilliSeconds = -1
                            downloadInfo.downloadedBytesPerSecond = -1
                            delegate?.onStarted(
                                    download = downloadInfo,
                                    downloadBlocks = listOf(downloadBlock),
                                    totalBlocks = totalDownloadBlocks)
                            if (previous != null) clearSavedSlices(downloadInfo.id, tempDir)
                            delegate?.onDownloadBlockUpdated(downloadInfo, downloadBlock, totalDownloadBlocks)
                        }
                        writeToOutput(input, outputResourceWrapper, bufferSize)
                    }
                } else if (response == null && !interrupted && !terminated && !isDownloadComplete()) {
                    throw FetchException(EMPTY_RESPONSE_BODY)
                } else if (!isResponseSuccessful && !interrupted && !isDownloadComplete()) {
                    throw FetchException(RESPONSE_NOT_SUCCESSFUL)
                } else if (!interrupted && !terminated && downloaded < total && !isDownloadComplete()) {
                    throw FetchException(UNKNOWN_ERROR)
                }
            }
            if (!isDownloadComplete() && !terminated && !interrupted) {
                downloadInfo.downloaded = downloaded
                downloadInfo.total = total
                downloadBlock.downloadedBytes = downloaded
                downloadBlock.endByte = total
                if (!terminated && !interrupted) {
                    delegate?.saveDownloadProgress(downloadInfo)
                    delegate?.onDownloadBlockUpdated(downloadInfo, downloadBlock, totalDownloadBlocks)
                    // The stream ended before all bytes arrived and nobody interrupted us. Report it so the
                    // download fails (or auto-retries) instead of staying DOWNLOADING with no worker.
                    throw FetchException(DOWNLOAD_INCOMPLETE)
                }
            } else if (!interrupted && !terminated && isDownloadComplete() && response != null) {
                destination.finish(downloaded, delegate)
                verifyDownloadCompletion(response)
                if (!interrupted && !terminated) destination.discardStage()
            }
        } catch (e: Exception) {
            if (!interrupted && !terminated) {
                logger.e("FileDownloader download:$download", e)
                var error = getErrorFromThrowable(e)
                error.throwable = e
                if (response != null) {
                    error.httpResponse = copyDownloadResponseNoStream(response)
                }
                if (retryOnNetworkGain && mayBeCausedByNetworkLoss(e)) {
                    var disconnectDetected = !networkInfoProvider.isNetworkAvailable
                    for (i in 1..10) {
                        try {
                            Thread.sleep(500)
                        } catch (e: InterruptedException) {
                            logger.e("FileDownloader", e)
                            break
                        }
                        if (!networkInfoProvider.isNetworkAvailable) {
                            disconnectDetected = true
                            break
                        }
                    }
                    if (disconnectDetected) {
                        error = Error.NO_NETWORK_CONNECTION
                    }
                }
                downloadInfo.downloaded = downloaded
                downloadInfo.total = total
                downloadInfo.error = error
                downloadBlock.downloadedBytes = downloaded
                downloadBlock.endByte = total
                if (!terminated && !interrupted) {
                    downloadInfo.etaInMilliSeconds = -1
                    downloadInfo.downloadedBytesPerSecond = -1
                    delegate?.onError(download = downloadInfo, error = error, throwable = e)
                }
            }
        } finally {
            try {
                input?.close()
            } catch (e: Exception) {
                logger.e("FileDownloader", e)
            }
            if (response != null) {
                try {
                    downloader.disconnect(response)
                } catch (e: Exception) {
                    logger.e("FileDownloader", e)
                }
            }
            try {
                destination.close()
            } catch (e: Exception) {
                logger.e("FileDownloader", e)
            }
            terminated = true
        }
    }

    /**
     * True when a 206 answers a resume with a different file size than the saved progress was made against.
     * Without a Content-Range total, contentLength is the whole file for some downloaders and the bytes
     * still to come for others, so the size only counts as changed when it matches neither.
     */
    private fun remoteSizeChanged(response: Downloader.Response): Boolean {
        if (response.code != HttpURLConnection.HTTP_PARTIAL || initialDownload.total <= 0) {
            return false
        }
        val rangeTotal = getContentRangeTotal(response.responseHeaders)
        return if (rangeTotal >= 0) {
            rangeTotal != initialDownload.total
        } else {
            response.contentLength > 0 && response.contentLength != initialDownload.total
                    && response.contentLength != initialDownload.total - downloaded
        }
    }

    /** True when a 206 answers a resume with a different strong ETag than the one the saved bytes came from. */
    private fun remoteEntityChanged(response: Downloader.Response): Boolean {
        val saved = downloadInfo.entityTag ?: return false
        val tag = response.strongEntityTag() ?: return false
        return response.code == HttpURLConnection.HTTP_PARTIAL && tag != saved
    }

    private fun restartFromScratchOnNextAttempt() {
        downloaded = 0
        total = -1
        downloadInfo.downloaded = 0
        downloadInfo.total = -1
        downloadBlock.downloadedBytes = 0
    }

    private fun isDownloadComplete(): Boolean {
        return responseSuccessful && (totalUnknown || downloaded == total)
    }

    private fun writeToOutput(input: BufferedInputStream,
                              outputResourceWrapper: OutputResourceWrapper,
                              bufferSize: Int) {
        var reportingStopTime: Long
        var downloadSpeedStopTime: Long
        var downloadedBytesPerSecond = downloaded
        val buffer = ByteArray(bufferSize)
        var reportingStartTime = System.nanoTime()
        var downloadSpeedStartTime = System.nanoTime()
        var read = input.read(buffer, 0, bufferSize)
        while (!interrupted && !terminated && read != -1) {
            outputResourceWrapper.write(buffer, 0, read)
            if (!terminated && !interrupted) {
                downloaded += read
                downloadInfo.downloaded = downloaded
                downloadInfo.total = total
                downloadBlock.downloadedBytes = downloaded
                downloadBlock.endByte = total
                downloadSpeedStopTime = System.nanoTime()
                val downloadSpeedCheckTimeElapsed = hasIntervalTimeElapsed(downloadSpeedStartTime,
                        downloadSpeedStopTime, DEFAULT_DOWNLOAD_SPEED_REPORTING_INTERVAL_IN_MILLISECONDS)

                if (downloadSpeedCheckTimeElapsed) {
                    downloadedBytesPerSecond = downloaded - downloadedBytesPerSecond
                    movingAverageCalculator.add(downloadedBytesPerSecond.toDouble())
                    averageDownloadedBytesPerSecond =
                            movingAverageCalculator.getMovingAverageWithWeightOnRecentValues()
                    estimatedTimeRemainingInMilliseconds = calculateEstimatedTimeRemainingInMilliseconds(
                            downloadedBytes = downloaded,
                            totalBytes = total,
                            downloadedBytesPerSecond = getAverageDownloadedBytesPerSecond())
                    downloadedBytesPerSecond = downloaded
                }

                reportingStopTime = System.nanoTime()
                val hasReportingTimeElapsed = hasIntervalTimeElapsed(reportingStartTime,
                        reportingStopTime, progressReportingIntervalMillis)

                if (hasReportingTimeElapsed) {
                    downloadBlock.downloadedBytes = downloaded
                    if (!terminated && !interrupted) {
                        delegate?.saveDownloadProgress(downloadInfo)
                        delegate?.onDownloadBlockUpdated(downloadInfo, downloadBlock, totalDownloadBlocks)
                        downloadInfo.etaInMilliSeconds = estimatedTimeRemainingInMilliseconds
                        downloadInfo.downloadedBytesPerSecond = getAverageDownloadedBytesPerSecond()
                        delegate?.onProgress(
                                download = downloadInfo,
                                etaInMilliSeconds = downloadInfo.etaInMilliSeconds,
                                downloadedBytesPerSecond = downloadInfo.downloadedBytesPerSecond)
                    }
                    reportingStartTime = System.nanoTime()
                }
                if (downloadSpeedCheckTimeElapsed) {
                    downloadSpeedStartTime = System.nanoTime()
                }
                read = input.read(buffer, 0, bufferSize)
            }
        }
        outputResourceWrapper.flush()
    }

    private fun verifyDownloadCompletion(response: Downloader.Response) {
        if (!interrupted && !terminated && isDownloadComplete()) {
            total = downloaded
            downloadInfo.downloaded = downloaded
            downloadInfo.total = total
            downloadBlock.downloadedBytes = downloaded
            downloadBlock.endByte = total
            if (hashCheckingEnabled) {
                destination.prepareVerification(response.request)
                if (downloader.verifyContentHash(response.request, response.hash)) {
                    if (!terminated && !interrupted) {
                        delegate?.saveDownloadProgress(downloadInfo)
                        delegate?.onDownloadBlockUpdated(downloadInfo, downloadBlock, totalDownloadBlocks)
                        downloadInfo.etaInMilliSeconds = estimatedTimeRemainingInMilliseconds
                        downloadInfo.downloadedBytesPerSecond = getAverageDownloadedBytesPerSecond()
                        val completedDownload = downloadInfo.copy()
                        delegate?.onProgress(
                                download = downloadInfo,
                                etaInMilliSeconds = downloadInfo.etaInMilliSeconds,
                                downloadedBytesPerSecond = downloadInfo.downloadedBytesPerSecond)
                        downloadInfo.etaInMilliSeconds = -1
                        downloadInfo.downloadedBytesPerSecond = -1
                        delegate?.onComplete(
                                download = completedDownload)
                    }
                } else {
                    // Retry must download the file again, not resume past the end of a corrupt copy.
                    restartFromScratchOnNextAttempt()
                    throw FetchException(INVALID_CONTENT_HASH)
                }
            } else {
                if (!terminated && !interrupted) {
                    delegate?.saveDownloadProgress(downloadInfo)
                    delegate?.onDownloadBlockUpdated(downloadInfo, downloadBlock, totalDownloadBlocks)
                    downloadInfo.etaInMilliSeconds = estimatedTimeRemainingInMilliseconds
                    downloadInfo.downloadedBytesPerSecond = getAverageDownloadedBytesPerSecond()
                    val completedDownload = downloadInfo.copy()
                    delegate?.onProgress(
                            download = downloadInfo,
                            etaInMilliSeconds = downloadInfo.etaInMilliSeconds,
                            downloadedBytesPerSecond = downloadInfo.downloadedBytesPerSecond)
                    downloadInfo.etaInMilliSeconds = -1
                    downloadInfo.downloadedBytesPerSecond = -1
                    delegate?.onComplete(
                            download = completedDownload)
                }
            }
        }
    }

    private fun getAverageDownloadedBytesPerSecond(): Long {
        if (averageDownloadedBytesPerSecond < 1) {
            return 0L
        }
        return ceil(averageDownloadedBytesPerSecond).toLong()
    }

    private val interruptMonitor = object : InterruptMonitor {
        override val isInterrupted: Boolean
            get() {
                return interrupted || terminated
            }
    }

}

private const val HTTP_RANGE_NOT_SATISFIABLE = 416
