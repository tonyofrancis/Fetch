package com.tonyodev.fetch2.downloader

import android.content.Context
import com.tonyodev.fetch2.helper.FileDownloaderDelegate
import com.tonyodev.fetch2.EnqueueAction
import com.tonyodev.fetch2.database.DownloadInfo
import com.tonyodev.fetch2.util.stagedOutput
import com.tonyodev.fetch2.util.getRequestForDownload
import com.tonyodev.fetch2core.*
import java.io.*

/** Keeps the saved offsets and the bytes they refer to on the same seekable destination. */
internal class DownloadDestination(
        private val info: DownloadInfo,
        private val resolver: StorageResolver,
        private val context: Context
) : Closeable {
    private var target: OutputResourceWrapper? = null
    private var stage: File? = null
    private var writerClosed = false
    lateinit var writer: OutputResourceWrapper
        private set
    val length get() = writer.length

    private fun claimPath(path: String, delegate: FileDownloader.Delegate?) {
        if (delegate !is FileDownloaderDelegate) {
            info.file = path
        } else if (!delegate.claimDestination(info, path)) {
            // The download was paused or removed before the new name was recorded. Nothing would ever
            // own the file just created under it.
            resolver.deleteFile(path)
            throw IOException("Download was interrupted before its file was created")
        }
    }

    fun open(checkHash: Boolean, delegate: FileDownloader.Delegate?): Boolean {
        val existed = resolver.fileExists(info.file)
        if (!existed) {
            val path = resolver.createFile(info.file, info.enqueueAction == EnqueueAction.INCREMENT_FILE_NAME)
            if (path != info.file) claimPath(path, delegate)
        }
        val request = getRequestForDownload(info, rangeStart = info.downloaded)
        val output = resolver.getRequestOutputResourceWrapper(request)
        target = output
        val opaque = request.fileUri.scheme != "content" && !File(request.fileUri.path.orEmpty()).isFile
        val saved = stagedOutput(resolver, info)
        var reusable = info.downloaded > 0 && saved.isFile
        // A writer that keeps existing bytes is written directly, as before 3.5.1, whether or not it can
        // shorten its file: staging it would store every download twice. Only bytes Fetch could not read
        // back for a hash check are staged.
        if (!reusable && output.preservesExistingBytes &&
                !(checkHash && opaque && resolver !is ReadableStorageResolver)) {
            if (saved.exists() && !saved.delete()) throw IOException("Cannot clear old staged bytes")
            writer = output
            return existed
        }

        if (!existed && !reusable && info.downloaded == 0L && !output.preservesExistingBytes
                && request.fileUri.scheme == "content") {
            // The document can be neither read nor opened for update, so it is write-only or missing.
            // Nothing is saved yet, so opening it for writing loses nothing, and a missing document fails
            // the download here instead of after every byte has been staged.
            (context.contentResolver.openFileDescriptor(request.fileUri, "w")
                    ?: throw FileNotFoundException("${request.fileUri} $FILE_NOT_FOUND")).close()
        }
        // "w" descriptors can erase the document on open, and unreadable destinations cannot be verified.
        // Keep resumable bytes until the whole file is ready for publication.
        val dir = saved.absoluteFile.parentFile!!
        stage = saved
        dir.mkdirs()
        if (!reusable && info.downloaded > 0 && existed) {
            val source = when {
                resolver is ReadableStorageResolver -> resolver.openInputStream(info.file)
                request.fileUri.scheme == "content" -> try {
                    context.contentResolver.openInputStream(request.fileUri)
                } catch (_: FileNotFoundException) { null } catch (_: SecurityException) { null }
                !opaque -> File(request.fileUri.path!!).inputStream()
                else -> null
            }
            if (source != null) {
                val temp = File(dir, "${info.id}.copy.data")
                source.use { input -> temp.outputStream().use { input.copyTo(it) } }
                if (!temp.renameTo(saved)) throw IOException("Cannot save resumable bytes")
                reusable = true
            }
        }
        writer = getOutputResourceWrapper(RandomAccessFile(saved, "rw"))
        if (!reusable) writer.truncate(0)
        return reusable
    }

    fun preAllocate(total: Long) {
        val file = stage
        if (file == null) resolver.preAllocateFile(info.file, total) else allocateFile(file, total)
    }

    fun finish(size: Long, delegate: FileDownloader.Delegate?) {
        writer.truncate(size)
        writer.flush()
        writer.close()
        writerClosed = true
        if (target === writer) target = null
        val file = stage ?: return
        var output = requireNotNull(target)
        if (!output.supportsTruncation) {
            output.close()
            target = null
            if (resolver.fileExists(info.file) && !resolver.deleteFile(info.file)) {
                throw IOException("Cannot replace existing destination")
            }
            val path = resolver.createFile(info.file, false)
            if (path != info.file) claimPath(path, delegate)
            output = resolver.getRequestOutputResourceWrapper(getRequestForDownload(info))
            target = output
        }
        output.setWriteOffset(0)
        file.inputStream().use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                output.write(buffer, 0, count)
            }
        }
        if (output.supportsTruncation) output.truncate(size)
        output.flush()
        output.close()
        target = null
    }

    fun prepareVerification(request: Downloader.ServerRequest) {
        request.verificationContext = context
        val file = stage
        request.verificationInput = when {
            resolver is ReadableStorageResolver -> ({ resolver.openInputStream(info.file) })
            file != null -> ({
                val uri = info.fileUri
                when {
                    uri.scheme == "content" -> try {
                        context.contentResolver.openInputStream(uri) ?: file.inputStream()
                    } catch (_: SecurityException) {
                        file.inputStream()
                    } catch (_: FileNotFoundException) {
                        // A successfully published document may grant only write permission.
                        file.inputStream()
                    }
                    uri.path?.let { File(it).isFile } == true -> File(uri.path!!).inputStream()
                    else -> file.inputStream()
                }
            })
            else -> null
        }
    }

    fun discardStage() { stage?.delete() }

    override fun close() {
        if (::writer.isInitialized && !writerClosed && stage != null) writer.close()
        target?.close()
    }
}
