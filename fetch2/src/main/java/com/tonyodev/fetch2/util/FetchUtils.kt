@file:JvmName("FetchUtils")

package com.tonyodev.fetch2.util

import android.os.Looper
import com.tonyodev.fetch2.Download
import com.tonyodev.fetch2.Request
import com.tonyodev.fetch2.Status
import com.tonyodev.fetch2.exception.FetchException
import com.tonyodev.fetch2.fetch.FetchHandler
import com.tonyodev.fetch2core.*
import com.tonyodev.fetch2core.server.FileRequest
import java.io.File
import kotlin.math.ceil

fun canPauseDownload(download: Download): Boolean {
    return when (download.status) {
        Status.DOWNLOADING,
        Status.QUEUED -> true
        else -> false
    }
}

fun canResumeDownload(download: Download): Boolean {
    return when (download.status) {
        Status.ADDED,
        Status.QUEUED,
        Status.PAUSED -> true
        else -> false
    }
}

fun canRetryDownload(download: Download): Boolean {
    return when (download.status) {
        Status.ADDED,
        Status.FAILED,
        Status.CANCELLED -> true
        else -> false
    }
}

fun canCancelDownload(download: Download): Boolean {
    return when (download.status) {
        Status.COMPLETED,
        Status.NONE,
        Status.FAILED -> false
        else -> true
    }
}

fun getRequestForDownload(download: Download, requestMethod: String = GET_REQUEST_METHOD): Downloader.ServerRequest {
    return getRequestForDownload(download, -1, -1, requestMethod)
}

fun getRequestForDownload(download: Download,
                          rangeStart: Long = -1,
                          rangeEnd: Long = -1,
                          requestMethod: String = GET_REQUEST_METHOD,
                          segment: Int = 1): Downloader.ServerRequest {
    val start = if (rangeStart == -1L) 0 else rangeStart
    val end = if (rangeEnd == -1L) "" else rangeEnd.toString()
    val headers = download.headers.toMutableMap()
    headers["Range"] = "bytes=$start-$end"
    return Downloader.ServerRequest(
            id = download.id,
            url = download.url,
            headers = headers,
            file = download.file,
            fileUri = getFileUri(download.file),
            tag = download.tag,
            identifier = download.identifier,
            requestMethod = requestMethod,
            extras = download.extras,
            redirected = false,
            redirectUrl = "",
            segment = segment)
}

fun getServerRequestFromRequest(request: Request): Downloader.ServerRequest {
    return Downloader.ServerRequest(
            id = request.id,
            url = request.url,
            headers = request.headers,
            tag = request.tag,
            identifier = request.identifier,
            requestMethod = GET_REQUEST_METHOD,
            file = request.file,
            fileUri = getFileUri(request.file),
            extras = request.extras,
            redirected = false,
            redirectUrl = "",
            segment = 1)
}

fun getCatalogServerRequestFromRequest(request: Request): Downloader.ServerRequest {
    val headers = request.headers.toMutableMap()
    headers["Range"] = "bytes=0-"
    headers[FileRequest.FIELD_PAGE] = "-1"
    headers[FileRequest.FIELD_SIZE] = "-1"
    headers[FileRequest.FIELD_TYPE] = FileRequest.TYPE_FILE.toString()
    return Downloader.ServerRequest(
            id = request.id,
            url = request.url,
            headers = headers,
            tag = request.tag,
            identifier = request.identifier,
            requestMethod = GET_REQUEST_METHOD,
            file = request.file,
            fileUri = getFileUri(request.file),
            extras = request.extras,
            redirected = false,
            redirectUrl = "",
            segment = 1)
}

fun getPreviousSliceCount(id: Int, fileTempDir: String): Int {
    var sliceCount = -1
    try {
        sliceCount = getLongDataFromFile(getMetaFilePath(id, fileTempDir))?.toInt() ?: -1
    } catch (_: Exception) {

    }
    return sliceCount
}

fun getMetaFilePath(id: Int, fileTempDir: String): String {
    return "$fileTempDir/$id.meta.data"
}

fun saveCurrentSliceCount(id: Int, sliceCount: Int, fileTempDir: String) {
    try {
        writeLongToFile(getMetaFilePath(id, fileTempDir), sliceCount.toLong())
    } catch (_: Exception) {

    }
}

fun getDownloadedInfoFilePath(id: Int, position: Int, fileTempDir: String): String {
    return "$fileTempDir/$id.$position.data"
}

fun deleteAllInFolderForId(id: Int, fileTempDir: String) {
    try {
        val dir = File(fileTempDir)
        if (dir.exists()) {
            val files = dir.listFiles()
            if (files != null) {
                val filteredFilesList = files.filter { file ->
                    file.nameWithoutExtension.startsWith("$id.")
                }
                filteredFilesList.forEach { file ->
                    if (file.exists()) {
                        file.delete()
                    }
                }
            }
        }
    } catch (_: Exception) {

    }
}

fun getSavedDownloadedInfo(id: Int, position: Int, fileTempDir: String): Long {
    var downloaded = 0L
    try {
        downloaded = getLongDataFromFile(getDownloadedInfoFilePath(id, position, fileTempDir)) ?: 0L
    } catch (_: Exception) {

    }
    return downloaded
}

fun getFileSliceInfo(fileSliceSize: Int, totalBytes: Long): FileSliceInfo {
    val requestedSlices = if (fileSliceSize == DEFAULT_FILE_SLICE_NO_LIMIT_SET) {
        when {
            totalBytes >= 1024L * 1024L * 1024L -> 6
            totalBytes >= 1024L * 1024L -> 4
            else -> 2
        }
    } else {
        fileSliceSize
    }
    return evenFileSlices(requestedSlices, totalBytes)
}

/**
 * Splits [totalBytes] into at most [requestedSlices] contiguous slices, none of them empty.
 * Uses integer math: float division lost precision and could place later slices past the end of
 * the file, which servers answer with 416.
 */
private fun evenFileSlices(requestedSlices: Int, totalBytes: Long): FileSliceInfo {
    if (totalBytes <= 1L || requestedSlices <= 1) {
        return FileSliceInfo(1, maxOf(totalBytes, 0L))
    }
    val count = minOf(requestedSlices.toLong(), totalBytes)
    val bytesPerSlice = (totalBytes + count - 1) / count
    val nonEmptySlices = ((totalBytes + bytesPerSlice - 1) / bytesPerSlice).toInt()
    return FileSliceInfo(nonEmptySlices, bytesPerSlice)
}

fun awaitFinishOrTimeout(allowTimeInMilliseconds: Long, fetchHandler: FetchHandler) {
    if (Thread.currentThread() == Looper.getMainLooper().thread) {
        throw FetchException(AWAIT_CALL_ON_UI_THREAD)
    }
    // allowTimeInMilliseconds <= 0 means "no time limit" (awaitFinish() passes -1, the docs mention 0).
    // Before: -1 gave Thread.sleep(-1), which threw and was swallowed, so the loop spun at 100% CPU
    // querying the database; 0 never returned even after every download had finished.
    val noTimeLimit = allowTimeInMilliseconds <= 0L
    val sleepTime = if (noTimeLimit) 1000L else allowTimeInMilliseconds.coerceIn(1L, 1000L)
    val timeStarted = System.currentTimeMillis()
    var hasAllowedTimeExpired = false
    var pendingCount = fetchHandler.getPendingCount()
    while (pendingCount > 0 && !hasAllowedTimeExpired) {
        try {
            Thread.sleep(sleepTime)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return
        }
        hasAllowedTimeExpired = !noTimeLimit &&
                hasAllowedTimeExpired(timeStarted, System.currentTimeMillis(), allowTimeInMilliseconds)
        pendingCount = fetchHandler.getPendingCount()
    }
}

/**
 * False for failures the network can't explain: the server answered with an error, or the received file
 * failed its hash check. Downloaders skip their 5 second "did the network drop?" wait for these, which
 * otherwise delayed every such error by 5 seconds.
 */
fun mayBeCausedByNetworkLoss(throwable: Throwable): Boolean {
    val message = throwable.message ?: return true
    return !(message.equals(RESPONSE_NOT_SUCCESSFUL, ignoreCase = true)
            || message.equals(INVALID_CONTENT_HASH, ignoreCase = true)
            || message.equals(EMPTY_RESPONSE_BODY, ignoreCase = true))
}
