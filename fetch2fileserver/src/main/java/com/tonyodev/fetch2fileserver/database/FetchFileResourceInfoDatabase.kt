package com.tonyodev.fetch2fileserver.database

import androidx.room.*
import android.content.Context
import java.io.Closeable

class FetchFileResourceInfoDatabase(context: Context,
                                    databaseName: String) : Closeable {

    private val lock = Any()

    @Volatile
    private var closed = false

    val isClosed: Boolean
        get() {
            return closed
        }

    private val fileResourceInfoDatabase = Room.databaseBuilder(context,
            FileResourceInfoDatabase::class.java, databaseName)
            .build()
    private val fileResourceInfoDao = fileResourceInfoDatabase.fileResourceInfoDao()

    fun insert(fileResourceInfo: FileResourceInfo): Long {
        synchronized(lock) {
            throwExceptionIfClosed()
            return fileResourceInfoDao.insert(fileResourceInfo)
        }
    }

    fun insert(fileResourceInfoList: List<FileResourceInfo>): List<Long> {
        synchronized(lock) {
            throwExceptionIfClosed()
            return fileResourceInfoDao.insert(fileResourceInfoList)
        }
    }

    fun delete(fileResourceInfo: FileResourceInfo) {
        synchronized(lock) {
            throwExceptionIfClosed()
            fileResourceInfoDao.delete(fileResourceInfo)
        }
    }

    fun delete(fileResourceInfoList: List<FileResourceInfo>) {
        synchronized(lock) {
            throwExceptionIfClosed()
            fileResourceInfoDao.delete(fileResourceInfoList)
        }
    }

    fun deleteAll() {
        synchronized(lock) {
            throwExceptionIfClosed()
            fileResourceInfoDao.deleteAll()
        }
    }

    fun get(): List<FileResourceInfo> {
        synchronized(lock) {
            throwExceptionIfClosed()
            return fileResourceInfoDao.get()
        }
    }

    fun get(id: Long): FileResourceInfo? {
        synchronized(lock) {
            throwExceptionIfClosed()
            return fileResourceInfoDao.get(id)
        }
    }

    fun get(ids: List<Long>): List<FileResourceInfo> {
        synchronized(lock) {
            throwExceptionIfClosed()
            return fileResourceInfoDao.get(ids)
        }
    }

    fun get(fileName: String): FileResourceInfo? {
        synchronized(lock) {
            throwExceptionIfClosed()
            return fileResourceInfoDao.get(fileName)
        }
    }

    private fun getAll(page: Int, size: Int): List<FileResourceInfo> {
        synchronized(lock) {
            throwExceptionIfClosed()
            return if (page == -1 && size == -1) {
                fileResourceInfoDao.get()
            } else {
                // The offset must use the page size actually requested. Using MAX_PAGE_SIZE skipped items
                // whenever a client asked for smaller pages.
                val pageSize = if (size <= 0) FileResourceInfoDatabase.MAX_PAGE_SIZE else minOf(size, FileResourceInfoDatabase.MAX_PAGE_SIZE)
                val offset = maxOf(page, 0) * pageSize
                fileResourceInfoDao.getPage(pageSize, offset)
            }
        }
    }

    fun getRequestedCatalog(page: Int = -1, size: Int = -1): String {
        synchronized(lock) {
            throwExceptionIfClosed()
            val fileResources = getAll(page, size)
            // Built with org.json so names with quotes or backslashes don't break the catalog for every client.
            val catalog = org.json.JSONArray()
            fileResources.forEach { fileResource ->
                val extras = try {
                    org.json.JSONObject(fileResource.extras)
                } catch (e: Exception) {
                    org.json.JSONObject()
                }
                catalog.put(org.json.JSONObject()
                        .put("id", fileResource.id)
                        .put("name", fileResource.name)
                        .put("length", fileResource.length)
                        .put("extras", extras)
                        .put("md5", fileResource.md5))
            }
            return org.json.JSONObject()
                    .put("catalog", catalog)
                    .put("size", fileResources.size)
                    .toString()
        }
    }

    override fun close() {
        synchronized(lock) {
            if (closed) {
                return
            }
            closed = true
            fileResourceInfoDatabase.close()
        }
    }

    private fun throwExceptionIfClosed() {
        if (closed) {
            throw Exception("FetchFileResourceInfoServerDatabase is closed")
        }
    }

}