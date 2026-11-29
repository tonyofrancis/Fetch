@file:JvmName("StorageResolverHelper")

package com.tonyodev.fetch2core

import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import java.io.*

fun getOutputResourceWrapper(parcelFileDescriptor: ParcelFileDescriptor): OutputResourceWrapper {
    return getOutputResourceWrapper(parcelFileDescriptor.fileDescriptor, parcelFileDescriptor)
}

@JvmOverloads
fun getOutputResourceWrapper(fileDescriptor: FileDescriptor,
                             parcelFileDescriptor: ParcelFileDescriptor? = null): OutputResourceWrapper {
    return getOutputResourceWrapper(FileOutputStream(fileDescriptor), parcelFileDescriptor)
}

@JvmOverloads
fun getOutputResourceWrapper(fileOutputStream: FileOutputStream,
                             parcelFileDescriptor: ParcelFileDescriptor? = null): OutputResourceWrapper {
    return object : OutputResourceWrapper() {

        private val fileOutputStream = fileOutputStream
        private val parcelFileDescriptor = parcelFileDescriptor
        override val length get() = fileOutputStream.channel.size()

        init {
            this.fileOutputStream.channel.position(0)
        }

        override fun write(byteArray: ByteArray, offSet: Int, length: Int) {
            this.fileOutputStream.write(byteArray, offSet, length)
        }

        override fun setWriteOffset(offset: Long) {
            this.fileOutputStream.channel.position(offset)
        }

        override val supportsTruncation = true

        override fun truncate(length: Long) {
            fileOutputStream.channel.truncate(length)
        }

        override fun flush() {
            this.fileOutputStream.flush()
        }

        override fun close() {
            try {
                this.fileOutputStream.close()
            } finally {
                try {
                    this.parcelFileDescriptor?.close()
                } catch (_: Exception) {
                }
            }
        }

    }
}

fun getOutputResourceWrapper(filePath: String, contentResolver: ContentResolver): OutputResourceWrapper {
    return if (isUriPath(filePath)) {
        getOutputResourceWrapper(Uri.parse(filePath), contentResolver)
    } else {
        getOutputResourceWrapper(File(filePath))
    }
}

// Some providers grant only "w", which may truncate on open. Delay that open until
// Fetch can publish the entire completed document in one pass.
private class WriteOnlyDocument(val uri: Uri, val resolver: ContentResolver) : OutputResourceWrapper() {
    private var output: OutputResourceWrapper? = null
    private fun writer(): OutputResourceWrapper = output ?: run {
        val descriptor = resolver.openFileDescriptor(uri, "w") ?: throw FileNotFoundException(uri.toString())
        getOutputResourceWrapper(descriptor).also { output = it }
    }

    override val preservesExistingBytes = false
    override val supportsTruncation = true
    override fun setWriteOffset(offset: Long) = writer().setWriteOffset(offset)
    override fun write(byteArray: ByteArray, offSet: Int, length: Int) = writer().write(byteArray, offSet, length)
    override fun truncate(length: Long) = writer().truncate(length)
    override fun flush() = writer().flush()
    override fun close() { output?.close() }
}

fun getOutputResourceWrapper(fileUri: Uri, contentResolver: ContentResolver): OutputResourceWrapper {
    return when (fileUri.scheme) {
        "content" -> {
            val parcelFileDescriptor = try {
                contentResolver.openFileDescriptor(fileUri, "rw")
            } catch (_: FileNotFoundException) {
                return WriteOnlyDocument(fileUri, contentResolver)
            } catch (_: SecurityException) {
                return WriteOnlyDocument(fileUri, contentResolver)
            } catch (_: IllegalArgumentException) {
                return WriteOnlyDocument(fileUri, contentResolver)
            }
            if (parcelFileDescriptor == null) {
                throw FileNotFoundException("$fileUri $FILE_NOT_FOUND")
            } else {
                getOutputResourceWrapper(parcelFileDescriptor)
            }
        }
        "file" -> {
            val path = fileUri.path
            val file = if (path != null) File(path) else null
            if (file != null && file.exists() && file.canWrite()) {
                getOutputResourceWrapper(file)
            } else {
                val parcelFileDescriptor = contentResolver.openFileDescriptor(fileUri, "rw")
                if (parcelFileDescriptor == null) {
                    throw FileNotFoundException("$fileUri $FILE_NOT_FOUND")
                } else {
                    getOutputResourceWrapper(parcelFileDescriptor)
                }
            }
        }
        else -> {
            throw FileNotFoundException("$fileUri $FILE_NOT_FOUND")
        }
    }
}

fun getOutputResourceWrapper(filePath: String): OutputResourceWrapper {
    val file = File(filePath)
    return if (file.exists()) getOutputResourceWrapper(file) else throw FileNotFoundException("$file $FILE_NOT_FOUND")
}

fun getOutputResourceWrapper(file: File): OutputResourceWrapper {
    if (!file.exists()) {
        throw FileNotFoundException("${file.canonicalPath} $FILE_NOT_FOUND")
    }
    return getOutputResourceWrapper(RandomAccessFile(file, "rw"))
}

fun getOutputResourceWrapper(randomAccessFile: RandomAccessFile): OutputResourceWrapper {
    return object : OutputResourceWrapper() {

        private val randomAccessFile = randomAccessFile
        override val length get() = randomAccessFile.length()

        init {
            this.randomAccessFile.seek(0)
        }

        override fun write(byteArray: ByteArray, offSet: Int, length: Int) {
            this.randomAccessFile.write(byteArray, offSet, length)
        }

        override fun setWriteOffset(offset: Long) {
            this.randomAccessFile.seek(offset)
        }

        override val supportsTruncation = true

        override fun truncate(length: Long) {
            if (randomAccessFile.length() > length) randomAccessFile.setLength(length)
        }

        override fun flush() {

        }

        override fun close() {
            this.randomAccessFile.close()
        }
    }
}

fun deleteFile(filePath: String, context: Context): Boolean {
    return if (isUriPath(filePath)) {
        val uri = Uri.parse(filePath)
        when (uri.scheme) {
            "file" -> {
                val path = uri.path ?: return false
                val file = File(path)
                if (file.canWrite() && file.exists()) deleteFile(file) else false
            }
            "content" -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT
                    && DocumentsContract.isDocumentUri(context, uri)) {
                    DocumentsContract.deleteDocument(context.contentResolver, uri)
                } else {
                    context.contentResolver.delete(uri, null, null) > 0
                }
            }
            else -> false
        }
    } else {
        deleteFile(File(filePath))
    }
}

fun renameFile(oldFile: String, newFile: String, context: Context): Boolean {
    return if (isUriPath(oldFile)) {
        val uri = Uri.parse(oldFile)
        when (uri.scheme) {
            "file" -> {
                val path = uri.path ?: return false
                val file = File(path)
                val targetPath = if (isUriPath(newFile)) Uri.parse(newFile).path ?: newFile else newFile
                if (file.canWrite() && file.exists()) renameFile(file, File(targetPath)) else false
            }
            "content" -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP
                    && DocumentsContract.isDocumentUri(context, uri)) {
                    DocumentsContract.renameDocument(context.contentResolver, uri, newFile) != null
                } else {
                    val contentValue = ContentValues()
                    contentValue.put("uri", newFile)
                    context.contentResolver.update(uri, contentValue, null, null) > 0
                }
            }
            else -> false
        }
    } else {
        renameFile(File(oldFile), File(newFile))
    }
}

fun createFileAtPath(filePath: String, increment: Boolean, context: Context): String {
    return if (isUriPath(filePath)) {
        val uri = Uri.parse(filePath)
        when (uri.scheme) {
            "file" -> {
                val path = createLocalFile(uri.path ?: filePath, increment)
                if (path == uri.path) filePath else Uri.fromFile(File(path)).toString()
            }
            "content" -> {
                // The URI already identifies a provider-owned document.
                filePath
            }
            else -> throw IOException(FNC)
        }
    } else {
        createLocalFile(filePath, increment)
    }
}

fun createLocalFile(filePath: String, increment: Boolean): String {
    return if (!increment) {
        createFile(File(filePath))
        filePath
    } else {
        getIncrementedFileIfOriginalExists(filePath).absolutePath
    }
}

fun allocateFile(filePath: String, contentLength: Long, context: Context) {
    return if (isUriPath(filePath)) {
        val uri = Uri.parse(filePath)
        when (uri.scheme) {
            "file" -> {
                allocateFile(File(uri.path ?: filePath), contentLength)
            }
            "content" -> {
                val parcelFileDescriptor = context.contentResolver.openFileDescriptor(uri, "rw")
                if (parcelFileDescriptor == null) {
                    throw IOException(FILE_ALLOCATION_ERROR)
                } else {
                    parcelFileDescriptor.use { pfd ->
                        allocateParcelFileDescriptor(pfd, contentLength)
                    }
                }
            }
            else -> throw IOException(FILE_ALLOCATION_ERROR)
        }
    } else {
        allocateFile(File(filePath), contentLength)
    }
}

fun allocateParcelFileDescriptor(parcelFileDescriptor: ParcelFileDescriptor, contentLength: Long) {
    if (contentLength > 0) {
        try {
            val fileOutputStream = FileOutputStream(parcelFileDescriptor.fileDescriptor)
            try {
                if (fileOutputStream.channel.size() >= contentLength) {
                    return
                }
                fileOutputStream.channel.position(contentLength - 1L)
                fileOutputStream.write(1)
                fileOutputStream.flush()
            } finally {
                try {
                    fileOutputStream.close()
                } catch (_: Exception) {
                }
            }
        } catch (e: Exception) {
            throw IOException(FILE_ALLOCATION_ERROR)
        }
    }
}

fun allocateFile(file: File, contentLength: Long) {
    if (!file.exists()) {
        createFile(file)
    }
    if (file.length() >= contentLength) {
        return
    }
    if (contentLength > 0) {
        try {
            RandomAccessFile(file, "rw").use { randomAccessFile ->
                randomAccessFile.setLength(contentLength)
            }
        } catch (e: Exception) {
            throw IOException(FILE_ALLOCATION_ERROR)
        }
    }
}
