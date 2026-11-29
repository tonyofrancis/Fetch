package com.tonyodev.fetch2core

import android.content.Context
import android.net.Uri
import java.io.File
import java.io.FileNotFoundException

/** The default Storage Resolver used by Fetch. Extend this class if you want to provide your
 * own implementation.*/
open class DefaultStorageResolver(
        /* Context*/
        protected val context: Context,
        /**The default temp directory used by Fetch for Parallel Downloaders.*/
        protected val defaultTempDir: String) : StorageResolver {

    override fun createFile(file: String, increment: Boolean): String {
        return createFileAtPath(file, increment, context)
    }

    override fun deleteFile(file: String): Boolean {
        return deleteFile(file, context)
    }

    override fun getRequestOutputResourceWrapper(request: Downloader.ServerRequest): OutputResourceWrapper {
        return getOutputResourceWrapper(request.file, context.contentResolver)
    }

    override fun getDirectoryForFileDownloaderTypeParallel(request: Downloader.ServerRequest): String {
        return defaultTempDir
    }

    override fun fileExists(file: String): Boolean {
        if (file.isEmpty()) {
            return false
        }
        // Check without opening for writing. This runs often (every queue tick for partly downloaded
        // items), and a write open of a content:// file truncated it on Android 9 and below.
        return try {
            if (isUriPath(file)) {
                val uri = Uri.parse(file)
                when (uri.scheme) {
                    "file" -> {
                        val path = uri.path ?: return false
                        File(path).exists()
                    }
                    else -> context.contentResolver.openFileDescriptor(uri, "r")?.use { true } ?: false
                }
            } else {
                File(file).exists()
            }
        } catch (e: Exception) {
            false
        }
    }

    override fun renameFile(oldFile: String, newFile: String): Boolean {
        if (oldFile.isEmpty() || newFile.isEmpty()) {
            return false
        }
        return renameFile(oldFile, newFile, context)
    }

    override fun renameFileAndGetNewPath(oldFile: String, newFile: String): String? {
        if (oldFile.isEmpty() || newFile.isEmpty()) {
            return null
        }
        return renameFileAndGetNewPath(oldFile, newFile, context)
    }

    override fun preAllocateFile(file: String, contentLength: Long): Boolean {
        if (file.isEmpty()) {
            throw FileNotFoundException("$file $FILE_NOT_FOUND")
        }
        if (contentLength < 1) {
            return true
        }
        allocateFile(file, contentLength, context)
        return true
    }

}