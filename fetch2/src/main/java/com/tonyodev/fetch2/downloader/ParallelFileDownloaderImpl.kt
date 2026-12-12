package com.tonyodev.fetch2.downloader

import com.tonyodev.fetch2.Download
import com.tonyodev.fetch2.EnqueueAction
import com.tonyodev.fetch2core.Downloader
import com.tonyodev.fetch2.Error
import com.tonyodev.fetch2core.Logger
import com.tonyodev.fetch2.exception.FetchException
import com.tonyodev.fetch2.getErrorFromThrowable
import com.tonyodev.fetch2.helper.FileDownloaderDelegate
import com.tonyodev.fetch2.provider.NetworkInfoProvider
import com.tonyodev.fetch2.util.*
import com.tonyodev.fetch2core.*
import java.io.*
import java.net.HttpURLConnection
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.ceil

class ParallelFileDownloaderImpl(private val initialDownload: Download,
                                 private val downloader: Downloader<*, *>,
                                 private val progressReportingIntervalMillis: Long,
                                 private val logger: Logger,
                                 private val networkInfoProvider: NetworkInfoProvider,
                                 private val retryOnNetworkGain: Boolean,
                                 private var fileTempDir: String,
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

    private val downloadInfo by lazy { initialDownload.toDownloadInfo(delegate!!.getNewDownloadInfoInstance()) }

    override val download: Download
        get () {
            downloadInfo.downloaded = downloaded
            downloadInfo.total = total
            return downloadInfo
        }

    @Volatile
    private var downloaded = 0L

    @Volatile
    private var total = -1L

    @Volatile
    private var totalUnknown = false

    @Volatile
    private var responseSuccessful = false

    private var averageDownloadedBytesPerSecond = 0.0

    private val movingAverageCalculator = AverageCalculator(5)

    private var estimatedTimeRemainingInMilliseconds: Long = -1

    private var executorService: ExecutorService? = null

    @Volatile
    private var actionsCounter = 0

    private var actionsTotal = 0

    private val lock = Object()

    @Volatile
    private var throwable: Throwable? = null

    private var fileSlices = emptyList<FileSlice>()

    private var outputResourceWrapper: OutputResourceWrapper? = null

    private var totalDownloadBlocks = 0

    private val destination by lazy { DownloadDestination(downloadInfo, storageResolver, networkInfoProvider.context) }
    private var canResume = false

    override fun run() {
        var openingResponse: Downloader.Response? = null
        var openingResponseClosed = false
        try {
            downloaded = initialDownload.downloaded
            total = initialDownload.total
            downloadInfo.downloaded = downloaded
            downloadInfo.total = total
            canResume = destination.open(hashCheckingEnabled, delegate) && downloaded > 0
            if (initialDownload.file != downloadInfo.file) {
                fileTempDir = storageResolver.getDirectoryForFileDownloaderTypeParallel(getRequestForDownload(downloadInfo))
            }
            // Without HEAD, ask an HTTP server for one byte: a range-capable server answers 206 with the full size
            // in Content-Range, instead of sending the whole body just so its headers can be read.
            // FetchFileServer treats the range end as exclusive and reports only the bytes it sends, so it still
            // gets the open-ended request (it is a local transfer, and the response is disconnected right away).
            val headSupported = downloader.getHeadRequestMethodSupported(getRequestForDownload(downloadInfo))
            val probeOneByte = !headSupported && downloader !is FileServerDownloader
            var openingRequest = when {
                headSupported -> openingRequest(HEAD_REQUEST_METHOD)
                probeOneByte -> openingRequest(rangeEnd = 0)
                else -> openingRequest()
            }
            openingResponse = downloader.execute(openingRequest, interruptMonitor)
            if (probeOneByte && openingResponse != null && openingResponse.code == HttpURLConnection.HTTP_PARTIAL
                    && !hasContentRangeTotal(openingResponse.responseHeaders) && !interrupted && !terminated) {
                // "Content-Range: bytes 0-0/*" gives no file size, and Content-Length is just the 1 byte sent.
                // Ask for the whole file to learn its size, as before.
                downloader.disconnect(openingResponse)
                openingRequest = openingRequest()
                openingResponse = downloader.execute(openingRequest, interruptMonitor)
            }
            if (openingResponse != null) {
                setIsTotalUnknown(openingResponse)
            }
            if (!interrupted && !terminated && openingResponse?.isSuccessful == true) {
                responseSuccessful = true
                val tag = openingResponse.strongEntityTag()
                // A saved tag came from an earlier opening response. If this one has another tag, or none, the
                // saved bytes cannot be validated, so they are not resumed. Keeping the old tag instead made
                // every retry send an If-Range the server would reject.
                if (downloadInfo.entityTag != null && tag != downloadInfo.entityTag) canResume = false
                downloadInfo.entityTag = tag
                total = openingResponse.contentLength
                if (initialDownload.total > 0 && total > 0 && initialDownload.total != total) {
                    // The remote file changed size since the saved progress was made. Resuming would stitch
                    // two different files together, so start over.
                    logger.d("FileDownloader remote size changed from ${initialDownload.total} to $total, restarting $downloadInfo")
                    // The slice bookkeeping is cleared when the new slice list is built. The staged output
                    // file lives in the same folder and is open, so the folder must not be emptied here.
                    canResume = false
                }
                if (totalUnknown || total > 0) {
                    downloaded = 0
                    downloadInfo.downloaded = downloaded
                    downloadInfo.total = total
                    fileSlices = getFileSliceList(openingResponse.acceptsRanges, openingRequest)
                    totalDownloadBlocks = fileSlices.size
                    try {
                        downloader.disconnect(openingResponse)
                        openingResponseClosed = true
                    } catch (e: Exception) {
                        logger.e("FileDownloader", e)
                    }
                    val sliceFileDownloadsList = fileSlices.filter { !it.isDownloaded }
                    if (!interrupted && !terminated) {
                        downloadInfo.downloaded = downloaded
                        downloadInfo.total = total
                        val downloadBlocks = fileSlices.map {
                            val downloadBlock = DownloadBlockInfo()
                            downloadBlock.downloadId = it.id
                            downloadBlock.blockPosition = it.position
                            downloadBlock.downloadedBytes = it.downloaded
                            downloadBlock.startByte = it.startBytes
                            downloadBlock.endByte = it.endBytes
                            downloadBlock
                        }
                        if (!interrupted && !terminated) {
                            downloadInfo.etaInMilliSeconds = -1
                            downloadInfo.downloadedBytesPerSecond = -1
                            delegate?.onStarted(
                                    download = downloadInfo,
                                    downloadBlocks = downloadBlocks,
                                    totalBlocks = totalDownloadBlocks)
                            downloadBlocks.forEach { downloadBlock ->
                                delegate?.onDownloadBlockUpdated(downloadInfo, downloadBlock, totalDownloadBlocks)
                            }
                        }
                        if (sliceFileDownloadsList.isNotEmpty()) {
                            executorService = Executors.newFixedThreadPool(sliceFileDownloadsList.size)
                        }
                        downloadSliceFiles(openingRequest, sliceFileDownloadsList)
                        waitAndPerformProgressReporting()
                        downloadInfo.downloaded = downloaded
                        downloadInfo.total = total
                    }
                } else if (total == 0L) {
                    downloaded = 0L
                    downloadInfo.downloaded = 0L
                    downloadInfo.total = 0L
                    fileSlices = emptyList()
                    totalDownloadBlocks = 0
                    try {
                        downloader.disconnect(openingResponse)
                        openingResponseClosed = true
                    } catch (e: Exception) {
                        logger.e("FileDownloader", e)
                    }
                    // The completion step below trims an older, longer file at this path to 0 bytes.
                    synchronized(lock) {
                        outputResourceWrapper = destination.writer
                    }
                    if (!interrupted && !terminated) {
                        downloadInfo.etaInMilliSeconds = -1
                        downloadInfo.downloadedBytesPerSecond = -1
                        delegate?.onStarted(
                                download = downloadInfo,
                                downloadBlocks = emptyList(),
                                totalBlocks = 0)
                    }
                } else {
                    throw FetchException(EMPTY_RESPONSE_BODY)
                }
            } else if (openingResponse == null && !interrupted && !terminated && !isDownloadComplete()) {
                throw FetchException(EMPTY_RESPONSE_BODY)
            } else if (openingResponse?.isSuccessful == false && !interrupted && !terminated && !isDownloadComplete()) {
                throw FetchException(RESPONSE_NOT_SUCCESSFUL)
            } else if (!interrupted && !terminated && !isDownloadComplete()) {
                throw FetchException(UNKNOWN_ERROR)
            }
            downloadInfo.downloaded = downloaded
            downloadInfo.total = total
            throwExceptionIfFound()
            if (!isDownloadComplete() && !terminated && !interrupted) {
                delegate?.saveDownloadProgress(downloadInfo)
                // All slices returned without error but bytes are missing (a slice stream ended early).
                // Report it instead of leaving the download DOWNLOADING with no worker.
                throw FetchException(DOWNLOAD_INCOMPLETE)
            } else if (!interrupted && !terminated && isDownloadComplete()) {
                if (!totalUnknown) {
                    var fileSlicesTotal = 0L
                    fileSlices.forEach {
                        fileSlicesTotal += it.downloaded
                    }
                    if (fileSlicesTotal != total) {
                        throwable = FetchException(DOWNLOAD_INCOMPLETE)
                        throwExceptionIfFound()
                    }
                } else {
                    total = downloaded
                    downloadInfo.downloaded = downloaded
                    downloadInfo.total = total
                }
                destination.finish(downloaded, delegate)
                if (hashCheckingEnabled) {
                    openingResponse?.request?.let { destination.prepareVerification(it) }
                    if (openingResponse != null && downloader.verifyContentHash(openingResponse.request, openingResponse.hash)) {
                        deleteAllInFolderForId(downloadInfo.id, fileTempDir)
                        if (!interrupted && !terminated) {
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
                        deleteAllInFolderForId(downloadInfo.id, fileTempDir)
                        downloaded = 0
                        downloadInfo.downloaded = 0
                        throw FetchException(INVALID_CONTENT_HASH)
                    }
                } else {
                    deleteAllInFolderForId(downloadInfo.id, fileTempDir)
                    if (!interrupted && !terminated) {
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
        } catch (e: Exception) {
            if (!interrupted && !terminated) {
                logger.e("FileDownloader download:$download", e)
                var error = getErrorFromThrowable(e)
                error.throwable = e
                if (openingResponse != null) {
                    error.httpResponse = copyDownloadResponseNoStream(openingResponse)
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
                if (!terminated && !interrupted) {
                    downloadInfo.etaInMilliSeconds = -1
                    downloadInfo.downloadedBytesPerSecond = -1
                    delegate?.onError(download = downloadInfo, error = error, throwable = e)
                }
            }
        } finally {
            terminated = true
            try {
                executorService?.shutdownNow()
                executorService?.awaitTermination(5, TimeUnit.SECONDS)
            } catch (e: Exception) {
                logger.e("FileDownloader", e)
            }
            try {
                synchronized(lock) {
                    destination.close()
                }
            } catch (e: Exception) {
                logger.e("FileDownloader", e)
            }
            if (openingResponse != null && !openingResponseClosed) {
                try {
                    downloader.disconnect(openingResponse)
                } catch (e: Exception) {
                    logger.e("FileDownloader", e)
                }
            }
        }
    }

    /**
     * The request that learns the file's size and ETag. It carries no If-Range: with a stale tag a server
     * answers the one-byte probe with the whole file, which reads as a server that does not support ranges.
     * The tag it returns is compared with the saved one instead.
     */
    private fun openingRequest(requestMethod: String = GET_REQUEST_METHOD, rangeEnd: Long = -1): Downloader.ServerRequest {
        val saved = downloadInfo.entityTag
        downloadInfo.entityTag = null
        try {
            return getRequestForDownload(downloadInfo, if (rangeEnd == -1L) -1 else 0, rangeEnd, requestMethod)
        } finally {
            downloadInfo.entityTag = saved
        }
    }

    private fun getFileSliceList(acceptsRanges: Boolean, request: Downloader.ServerRequest): List<FileSlice> {
        val previous = if (canResume && initialDownload.total == total) {
            savedSliceLayout(downloadInfo.id, fileTempDir, total)
        } else null
        return if (acceptsRanges && !totalUnknown) {
            var fileSliceInfo = previous ?: getChuckInfo(request)
            if (previous == null) clearSavedSlices(downloadInfo.id, fileTempDir)
            // Count-only records also exist from versions using Double. Save only the
            // intersection of the two possible prefixes, before recording the new layout.
            val meta = File(getMetaFilePath(downloadInfo.id, fileTempDir))
            if (previous != null && meta.length() == 8L) {
                val modern = getFileSliceInfo(previous.slicingCount, total)
                val width = maxOf(previous.bytesPerFileSlice, modern.bytesPerFileSlice)
                val difference = kotlin.math.abs(previous.bytesPerFileSlice - modern.bytesPerFileSlice)
                if (difference != 0L) {
                    fileSliceInfo = FileSliceInfo(previous.slicingCount, width)
                    for (position in 1..previous.slicingCount) {
                        val progress = File(getDownloadedInfoFilePath(downloadInfo.id, position, fileTempDir))
                        if (!progress.exists()) continue
                        val saved = getSavedDownloadedInfo(downloadInfo.id, position, fileTempDir)
                        val shared = (saved - difference * (position - 1)).coerceAtLeast(0L)
                        RandomAccessFile(progress, "rw").use {
                            it.writeLong(if (position == previous.slicingCount) shared else minOf(shared, width - difference * position))
                        }
                    }
                }
            }
            saveSliceLayout(downloadInfo.id, fileTempDir, total, fileSliceInfo)
            var counterBytes = 0L
            val fileSlices = mutableListOf<FileSlice>()
            for (position in 1..fileSliceInfo.slicingCount) {
                if (!interrupted && !terminated && counterBytes < total) {
                    val startBytes = counterBytes
                    val endBytes = if (fileSliceInfo.slicingCount == position) {
                        total
                    } else {
                        minOf(counterBytes + fileSliceInfo.bytesPerFileSlice, total)
                    }
                    counterBytes = endBytes
                    val fileSlice = FileSlice(
                            id = downloadInfo.id,
                            position = position,
                            startBytes = startBytes,
                            endBytes = endBytes,
                            downloaded = getSavedDownloadedInfo(downloadInfo.id, position, fileTempDir).coerceIn(0L,
                                    minOf(endBytes - startBytes, (destination.length - startBytes).coerceAtLeast(0L)))
                    )
                    downloaded += fileSlice.downloaded
                    fileSlices.add(fileSlice)
                } else {
                    break
                }
            }
            fileSlices
        } else {
            clearSavedSlices(downloadInfo.id, fileTempDir)
            saveCurrentSliceCount(downloadInfo.id, 1, fileTempDir)
            val fileSlice = FileSlice(
                    id = downloadInfo.id,
                    position = 1,
                    startBytes = 0,
                    endBytes = total,
                    downloaded = 0L)
            listOf(fileSlice)
        }
    }

    private fun getChuckInfo(request: Downloader.ServerRequest): FileSliceInfo {
        val fileSliceSize = downloader.getFileSlicingCount(request, total)
                ?: DEFAULT_FILE_SLICE_NO_LIMIT_SET
        return getFileSliceInfo(fileSliceSize, total)
    }

    private fun getAverageDownloadedBytesPerSecond(): Long {
        if (averageDownloadedBytesPerSecond < 1) {
            return 0L
        }
        return ceil(averageDownloadedBytesPerSecond).toLong()
    }

    private fun waitAndPerformProgressReporting() {
        var reportingStopTime: Long
        var downloadSpeedStopTime: Long
        var downloadedBytesPerSecond = downloaded
        var reportingStartTime = System.nanoTime()
        var downloadSpeedStartTime = System.nanoTime()
        while (actionsCounter != actionsTotal && !interrupted && !terminated) {
            downloadInfo.downloaded = downloaded
            downloadInfo.total = total
            downloadSpeedStopTime = System.nanoTime()
            val downloadSpeedCheckTimeElapsed = hasIntervalTimeElapsed(downloadSpeedStartTime,
                    downloadSpeedStopTime, DEFAULT_DOWNLOAD_SPEED_REPORTING_INTERVAL_IN_MILLISECONDS)

            if (downloadSpeedCheckTimeElapsed) {
                // This loop sleeps for the progress interval (2 seconds by default), so a sample covers more
                // than one second. Unscaled, the speed read double and the ETA half with the default interval.
                val elapsedMillis = TimeUnit.NANOSECONDS.toMillis(downloadSpeedStopTime - downloadSpeedStartTime)
                        .coerceAtLeast(1L)
                downloadedBytesPerSecond = (downloaded - downloadedBytesPerSecond) * 1000L / elapsedMillis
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
                synchronized(lock) {
                    if (!interrupted && !terminated) {
                        downloadInfo.downloaded = downloaded
                        downloadInfo.total = total
                        delegate?.saveDownloadProgress(downloadInfo)
                        downloadInfo.etaInMilliSeconds = estimatedTimeRemainingInMilliseconds
                        downloadInfo.downloadedBytesPerSecond = getAverageDownloadedBytesPerSecond()
                        delegate?.onProgress(
                                download = downloadInfo,
                                etaInMilliSeconds = downloadInfo.etaInMilliSeconds,
                                downloadedBytesPerSecond = downloadInfo.downloadedBytesPerSecond)
                    }
                }
                reportingStartTime = System.nanoTime()
            }
            if (downloadSpeedCheckTimeElapsed) {
                downloadSpeedStartTime = System.nanoTime()
            }
            try {
                Thread.sleep(progressReportingIntervalMillis)
            } catch (e: InterruptedException) {
                logger.e("FileDownloader", e)
            }
        }
    }

    private fun downloadSliceFiles(request: Downloader.ServerRequest, fileSlicesDownloadsList: List<FileSlice>) {
        actionsCounter = 0
        actionsTotal = fileSlicesDownloadsList.size
        if (preAllocateFileOnCreation && downloaded == 0L) destination.preAllocate(downloadInfo.total)
        outputResourceWrapper = destination.writer
        outputResourceWrapper?.setWriteOffset(0)
        for (fileSlice in fileSlicesDownloadsList) {
            if (!interrupted && !terminated) {
                executorService?.execute {
                    try {
                        Thread.currentThread().name = "${downloadInfo.namespace}-${downloadInfo.id}-Slice-${fileSlice.position}"
                    } catch (_: Exception) {

                    }
                    val downloadBlock = DownloadBlockInfo()
                    downloadBlock.downloadId = fileSlice.id
                    downloadBlock.blockPosition = fileSlice.position
                    downloadBlock.downloadedBytes = fileSlice.downloaded
                    downloadBlock.startByte = fileSlice.startBytes
                    downloadBlock.endByte = fileSlice.endBytes
                    val rangeEnd = if (fileSlice.endBytes > 0L) fileSlice.endBytes - 1L else -1L
                    val downloadRequest = getRequestForDownload(download = downloadInfo, rangeStart = fileSlice.startBytes + fileSlice.downloaded, rangeEnd = rangeEnd, segment = fileSlice.position + 1)
                    var downloadResponse: Downloader.Response? = null
                    var saveRandomAccessFile: RandomAccessFile? = null
                    try {
                        val file = getFile(getDownloadedInfoFilePath(fileSlice.id, fileSlice.position, fileTempDir))
                        saveRandomAccessFile = RandomAccessFile(file, "rw")
                        downloadResponse = downloader.execute(downloadRequest, interruptMonitor)
                        val requestedStart = fileSlice.startBytes + fileSlice.downloaded
                        if (!terminated && !interrupted && downloadResponse?.isSuccessful == true
                                && requestedStart > 0 && downloadResponse.code != HttpURLConnection.HTTP_PARTIAL) {
                            // The server ignored the Range header and is sending the body from byte 0.
                            if (fileSlices.size == 1) {
                                // Single slice: restart it from the beginning so bytes land at the right offset.
                                synchronized(lock) {
                                    downloaded -= fileSlice.downloaded
                                    fileSlice.downloaded = 0
                                }
                            } else {
                                throw FetchException(RESPONSE_NOT_SUCCESSFUL)
                            }
                        }
                        if (!terminated && !interrupted && downloadResponse?.isSuccessful == true) {
                            val tag = downloadResponse.strongEntityTag()
                            if (tag != null && downloadInfo.entityTag != null && tag != downloadInfo.entityTag) {
                                throw FetchException(RESPONSE_NOT_SUCCESSFUL)
                            }
                            val requestedOffset = fileSlice.startBytes + fileSlice.downloaded
                            if (requestedOffset > 0L && downloadResponse.code != HttpURLConnection.HTTP_PARTIAL) {
                                if (fileSlices.size == 1 && fileSlice.startBytes == 0L) {
                                    synchronized(lock) {
                                        downloaded = maxOf(0L, downloaded - fileSlice.downloaded)
                                        fileSlice.downloaded = 0L
                                        saveRandomAccessFile.seek(0)
                                        saveRandomAccessFile.setLength(0)
                                        saveRandomAccessFile.writeLong(0L)
                                    }
                                } else {
                                    throw FetchException(RESPONSE_NOT_SUCCESSFUL)
                                }
                            }
                            var reportingStopTime: Long
                            val bufferSize = downloader.getRequestBufferSize(downloadRequest)
                            val buffer = ByteArray(bufferSize)
                            var read: Int = downloadResponse.byteStream?.read(buffer, 0, bufferSize)
                                    ?: -1
                            val naturalEnd = if (fileSlice.endBytes < 1) 0 else fileSlice.endBytes
                            var remainderBytes: Long = naturalEnd - (fileSlice.startBytes + fileSlice.downloaded)
                            var reportingStartTime = System.nanoTime()
                            var streamBytes: Int
                            var seekPosition: Long
                            while ((totalUnknown || remainderBytes > 0L) && read != -1 && !interrupted && !terminated) {
                                streamBytes = if (totalUnknown || read <= remainderBytes) {
                                    read
                                } else {
                                    read = -1
                                    remainderBytes.toInt()
                                }
                                seekPosition = fileSlice.startBytes + fileSlice.downloaded
                                synchronized(lock) {
                                    if (!interrupted && !terminated) {
                                        outputResourceWrapper?.setWriteOffset(seekPosition)
                                        outputResourceWrapper?.write(buffer, 0, streamBytes)
                                        if (!interrupted && !terminated) {
                                            fileSlice.downloaded += streamBytes
                                            saveRandomAccessFile.seek(0)
                                            saveRandomAccessFile.setLength(0)
                                            saveRandomAccessFile.writeLong(fileSlice.downloaded)
                                            downloaded += streamBytes
                                        }
                                        reportingStopTime = System.nanoTime()
                                        val hasReportingTimeElapsed = hasIntervalTimeElapsed(reportingStartTime,
                                                reportingStopTime, progressReportingIntervalMillis)
                                        if (hasReportingTimeElapsed) {
                                            if (!interrupted && !terminated) {
                                                downloadBlock.downloadedBytes = fileSlice.downloaded
                                                delegate?.onDownloadBlockUpdated(downloadInfo, downloadBlock, totalDownloadBlocks)
                                            }
                                            reportingStartTime = System.nanoTime()
                                        }
                                    }
                                }
                                if (!interrupted && !terminated && read != -1) {
                                    read = downloadResponse.byteStream?.read(buffer, 0, bufferSize) ?: -1
                                    if (!totalUnknown) {
                                        remainderBytes = naturalEnd - (fileSlice.startBytes + fileSlice.downloaded)
                                    }
                                }
                            }
                        } else if (downloadResponse == null && !interrupted && !terminated) {
                            throw FetchException(EMPTY_RESPONSE_BODY)
                        } else if (downloadResponse?.isSuccessful == false && !interrupted && !terminated) {
                            throw FetchException(RESPONSE_NOT_SUCCESSFUL)
                        } else if (!interrupted && !terminated) {
                            throw FetchException(UNKNOWN_ERROR)
                        }
                    } catch (e: Exception) {
                        logger.e("FileDownloader downloads slice $fileSlice", e)
                        throwable = e
                    } finally {
                        try {
                            if (downloadResponse != null) {
                                downloader.disconnect(downloadResponse)
                            }
                        } catch (e: Exception) {
                            logger.e("FileDownloader", e)
                        }
                        try {
                            saveRandomAccessFile?.close()
                        } catch (e: Exception) {
                            logger.e("FileDownloader", e)
                        }
                        incrementActionCompletedCount()
                    }
                }
            } else {
                break
            }
        }
    }

    private fun incrementActionCompletedCount() {
        synchronized(lock) {
            actionsCounter += 1
        }
    }

    private fun isDownloadComplete(): Boolean {
        return responseSuccessful && (totalUnknown || downloaded == total)
    }

    private fun setIsTotalUnknown(response: Downloader.Response) {
        if (response.isSuccessful && response.contentLength == -1L) {
            totalUnknown = true
        }
    }

    private val interruptMonitor = object : InterruptMonitor {
        override val isInterrupted: Boolean
            get() {
                return interrupted || terminated
            }
    }

    private fun throwExceptionIfFound() {
        val exception = throwable
        if (exception != null) {
            throw exception
        }
    }

}