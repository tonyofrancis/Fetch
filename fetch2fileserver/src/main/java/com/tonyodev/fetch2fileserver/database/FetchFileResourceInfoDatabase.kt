package com.tonyodev.fetch2fileserver.database

import androidx.room.*
import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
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
                // whenever a client asked for smaller pages. Size 0 (the client default) means a full page.
                val pageSize = if (size <= 0) FileResourceInfoDatabase.MAX_PAGE_SIZE else minOf(size, FileResourceInfoDatabase.MAX_PAGE_SIZE)
                val offset = maxOf(page, 0).toLong() * pageSize
                if (offset > Int.MAX_VALUE) {
                    emptyList()
                } else {
                    fileResourceInfoDao.getPage(pageSize, offset.toInt())
                }
            }
        }
    }

    fun getRequestedCatalog(page: Int = -1, size: Int = -1): String {
        synchronized(lock) {
            throwExceptionIfClosed()
            val fileResources = getAll(page, size)
            val catalogArray = JSONArray()
            fileResources.forEach { fileResource ->
                val item = JSONObject()
                item.put("id", fileResource.id)
                item.put("name", fileResource.name)
                item.put("length", fileResource.length)
                item.put("extras", try {
                    JSONObject(fileResource.extras)
                } catch (_: Exception) {
                    JSONObject()
                })
                item.put("md5", fileResource.md5)
                catalogArray.put(item)
            }
            val root = JSONObject()
            root.put("catalog", catalogArray)
            root.put("size", fileResources.size)
            return root.toString()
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