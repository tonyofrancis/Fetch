@file:JvmName("FetchUtils")

package com.tonyodev.fetch2.util

import android.content.Context
import android.os.Looper
import com.tonyodev.fetch2.database.DownloadInfo
import com.tonyodev.fetch2.Download
import com.tonyodev.fetch2.Request
import com.tonyodev.fetch2.Status
import com.tonyodev.fetch2.exception.FetchException
import com.tonyodev.fetch2.fetch.FetchHandler
import com.tonyodev.fetch2core.*
import com.tonyodev.fetch2core.server.FileRequest
import java.io.RandomAccessFile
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
    headers.keys.removeAll { it.equals("Range", true) }
    headers["Range"] = "bytes=$start-$end"
    (download as? DownloadInfo)?.entityTag?.let { tag ->
        headers.keys.removeAll { it.equals("If-Range", true) }
        headers["If-Range"] = tag
    }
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

internal fun Downloader.Response.strongEntityTag(): String? =
        getHeaderValue(responseHeaders, "ETag")?.takeIf { it.length >= 2 && it.first() == '"' && it.last() == '"' }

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

/** 3.4.1 saved only the count and used Float arithmetic for its boundaries. */
internal fun savedSliceLayout(id: Int, dir: String, total: Long): FileSliceInfo? {
    val file = File(getMetaFilePath(id, dir))
    if (!file.isFile || total <= 0) return null
    return try {
        RandomAccessFile(file, "r").use {
            val count = it.readLong()
            if (count !in 1..Int.MAX_VALUE.toLong()) return null
            val width = if (it.length() == 8L) {
                ceil(total.toFloat() / count.toFloat()).toLong()
            } else {
                val savedWidth = it.readLong()
                if (it.readLong() != total) return null
                savedWidth
            }
            if (width <= 0) null else FileSliceInfo(count.toInt(), width)
        }
    } catch (_: java.io.IOException) {
        null
    }
}

internal fun saveSliceLayout(id: Int, dir: String, total: Long, layout: FileSliceInfo) {
    RandomAccessFile(getFile(getMetaFilePath(id, dir)), "rw").use {
        it.writeLong(layout.slicingCount.toLong())
        it.writeLong(layout.bytesPerFileSlice)
        it.writeLong(total)
    }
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

internal fun stagedOutput(resolver: StorageResolver, download: Download): File =
        File(resolver.getDirectoryForFileDownloaderTypeParallel(getRequestForDownload(download)), "${download.id}.output.data")

internal fun hasDownloadBytes(resolver: StorageResolver, download: Download): Boolean =
        resolver.fileExists(download.file) || download.downloaded > 0 && stagedOutput(resolver, download).isFile

/**
 * True when the file of [download] is known to hold no bytes. A file that cannot be read counts as not
 * empty, so the caller keeps treating it as it did before.
 */
internal fun isStoredFileEmpty(context: Context?, resolver: StorageResolver, download: Download): Boolean {
    return try {
        val uri = download.fileUri
        val input = when {
            resolver is ReadableStorageResolver -> resolver.openInputStream(download.file)
            uri.scheme == "content" -> context?.contentResolver?.openInputStream(uri)
            else -> {
                val file = File(download.file)
                return file.isFile && file.length() == 0L
            }
        }
        input?.use { it.read() == -1 } ?: false
    } catch (_: Exception) {
        false
    }
}

internal fun clearSavedSlices(id: Int, dir: String) {
    File(dir).listFiles()?.forEach { file ->
        val part = file.name.removePrefix("$id.").removeSuffix(".data")
        if (file.name == "$id.$part.data" && (part == "meta" || part.toIntOrNull() != null)) {
            if (!file.delete()) throw java.io.IOException("Cannot reset slice progress")
        }
    }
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

@JvmOverloads
fun awaitFinishOrTimeout(allowTimeInMilliseconds: Long, fetchHandler: FetchHandler, handler: HandlerWrapper? = null) {
    if (Thread.currentThread() == Looper.getMainLooper().thread) {
        throw FetchException(AWAIT_CALL_ON_UI_THREAD)
    }
    val start = android.os.SystemClock.elapsedRealtime()
    try {
        if (handler != null && !handler.awaitPendingPosts(allowTimeInMilliseconds)) return
        while (fetchHandler.getPendingCount() > 0) {
            val interval = if (allowTimeInMilliseconds <= 0) 1000L else {
                val remaining = allowTimeInMilliseconds - (android.os.SystemClock.elapsedRealtime() - start)
                if (remaining <= 0) return
                minOf(remaining, 1000L)
            }
            Thread.sleep(interval)
        }
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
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
