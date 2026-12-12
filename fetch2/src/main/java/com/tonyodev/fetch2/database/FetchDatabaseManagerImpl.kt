package com.tonyodev.fetch2.database


import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteException
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import com.tonyodev.fetch2.PrioritySort
import com.tonyodev.fetch2.Status
import com.tonyodev.fetch2.database.migration.Migration
import com.tonyodev.fetch2.exception.FetchException
import com.tonyodev.fetch2.fetch.LiveSettings
import com.tonyodev.fetch2.util.hasDownloadBytes
import com.tonyodev.fetch2.util.defaultNoError
import com.tonyodev.fetch2core.DefaultStorageResolver
import com.tonyodev.fetch2core.Extras
import com.tonyodev.fetch2core.Logger
import com.tonyodev.fetch2core.StorageResolver


class FetchDatabaseManagerImpl(context: Context,
                               private val namespace: String,
                               override val logger: Logger,
                               migrations: Array<Migration>,
                               private val liveSettings: LiveSettings,
                               private val fileExistChecksEnabled: Boolean,
                               private val defaultStorageResolver: StorageResolver) : FetchDatabaseManager<DownloadInfo> {

    constructor(context: Context,
                namespace: String,
                logger: Logger,
                migrations: Array<Migration>,
                liveSettings: LiveSettings,
                fileExistChecksEnabled: Boolean,
                defaultStorageResolver: DefaultStorageResolver) : this(
            context = context,
            namespace = namespace,
            logger = logger,
            migrations = migrations,
            liveSettings = liveSettings,
            fileExistChecksEnabled = fileExistChecksEnabled,
            defaultStorageResolver = defaultStorageResolver as StorageResolver
    )

    @Volatile
    private var closed = false
    override val isClosed: Boolean
        get() {
            return closed
        }
    override var delegate: FetchDatabaseManager.Delegate<DownloadInfo>? = null
    private val requestDatabase: DownloadDatabase
    private val database: SupportSQLiteDatabase

    init {
        val builder = Room.databaseBuilder(context, DownloadDatabase::class.java, "$namespace.db")
        builder.addMigrations(*migrations)
        requestDatabase = builder.build()
        database = requestDatabase.openHelper.writableDatabase
    }

    internal fun runInTransaction(action: () -> Unit) = requestDatabase.runInTransaction(Runnable(action))

    override fun insert(downloadInfo: DownloadInfo): Pair<DownloadInfo, Boolean> {
        throwExceptionIfClosed()
        val row = requestDatabase.requestDao().insert(downloadInfo)
        return Pair(downloadInfo, requestDatabase.wasRowInserted(row))
    }

    override fun insert(downloadInfoList: List<DownloadInfo>): List<Pair<DownloadInfo, Boolean>> {
        throwExceptionIfClosed()
        val rowsList = requestDatabase.requestDao().insert(downloadInfoList)
        return rowsList.indices.map {
            Pair(downloadInfoList[it], requestDatabase.wasRowInserted(rowsList[it]))
        }
    }

    override fun delete(downloadInfo: DownloadInfo) {
        throwExceptionIfClosed()
        requestDatabase.requestDao().delete(downloadInfo)
    }

    override fun delete(downloadInfoList: List<DownloadInfo>) {
        throwExceptionIfClosed()
        requestDatabase.requestDao().delete(downloadInfoList)
    }

    override fun deleteAll() {
        throwExceptionIfClosed()
        requestDatabase.requestDao().deleteAll()
        logger.d("Cleared Database $namespace")
    }

    override fun update(downloadInfo: DownloadInfo) {
        throwExceptionIfClosed()
        requestDatabase.requestDao().update(downloadInfo)
    }

    override fun update(downloadInfoList: List<DownloadInfo>) {
        throwExceptionIfClosed()
        requestDatabase.requestDao().update(downloadInfoList)
    }

    override fun updateFileBytesInfoAndStatusOnly(downloadInfo: DownloadInfo) {
        throwExceptionIfClosed()
        try {
            database.beginTransaction()
        } catch (e: SQLiteException) {
            // No transaction was opened, so there is none to end.
            logger.e("DatabaseManager exception", e)
            return
        }
        try {
            database.execSQL("UPDATE ${DownloadDatabase.TABLE_NAME} SET "
                    + "${DownloadDatabase.COLUMN_DOWNLOADED} = ?, "
                    + "${DownloadDatabase.COLUMN_TOTAL} = ?, "
                    + "${DownloadDatabase.COLUMN_STATUS} = ? "
                    + "WHERE ${DownloadDatabase.COLUMN_ID} = ?",
                    arrayOf<Any>(
                            downloadInfo.downloaded,
                            downloadInfo.total,
                            downloadInfo.status.value,
                            downloadInfo.id
                    )
            )
            database.setTransactionSuccessful()
        } catch (e: SQLiteException) {
            logger.e("DatabaseManager exception", e)
        } finally {
            try {
                database.endTransaction()
            } catch (e: SQLiteException) {
                logger.e("DatabaseManager exception", e)
            }
        }
    }

    override fun updateExtras(id: Int, extras: Extras): DownloadInfo? {
        throwExceptionIfClosed()
        database.beginTransaction()
        try {
            database.execSQL("UPDATE ${DownloadDatabase.TABLE_NAME} SET "
                    + "${DownloadDatabase.COLUMN_EXTRAS} = ? "
                    + "WHERE ${DownloadDatabase.COLUMN_ID} = ?",
                    arrayOf<Any>(extras.toJSONString(), id)
            )
            database.setTransactionSuccessful()
        } finally {
            database.endTransaction()
        }
        val download = requestDatabase.requestDao().get(id)
        sanitize(download)
        return download
    }

    override fun get(): List<DownloadInfo> {
        throwExceptionIfClosed()
        val downloads = requestDatabase.requestDao().get()
        sanitize(downloads)
        return downloads
    }

    override fun get(id: Int): DownloadInfo? {
        throwExceptionIfClosed()
        val download = requestDatabase.requestDao().get(id)
        sanitize(download)
        return download
    }

    override fun get(ids: List<Int>): List<DownloadInfo?> {
        throwExceptionIfClosed()
        // SQLite binds at most 999 variables per statement before 3.32 (Android 10 and older).
        val dao = requestDatabase.requestDao()
        val downloads = if (ids.size <= MAX_SQL_VARIABLES) {
            dao.get(ids)
        } else {
            ids.chunked(MAX_SQL_VARIABLES).flatMap { dao.get(it) }
        }
        sanitize(downloads)
        return downloads
    }

    override fun getByFile(file: String): DownloadInfo? {
        throwExceptionIfClosed()
        val download = requestDatabase.requestDao().getByFile(file)
        sanitize(download)
        return download
    }

    override fun getByStatus(status: Status): List<DownloadInfo> {
        throwExceptionIfClosed()
        var downloads = requestDatabase.requestDao().getByStatus(status)
        if (sanitize(downloads)) {
            downloads = downloads.filter { it.status == status }
        }
        return downloads
    }

    override fun getByStatus(statuses: List<Status>): List<DownloadInfo> {
        throwExceptionIfClosed()
        var downloads = requestDatabase.requestDao().getByStatus(statuses)
        if (sanitize(downloads)) {
            downloads = downloads.filter { statuses.contains(it.status) }
        }
        return downloads
    }

    override fun getByGroup(group: Int): List<DownloadInfo> {
        throwExceptionIfClosed()
        val downloads = requestDatabase.requestDao().getByGroup(group)
        sanitize(downloads)
        return downloads
    }

    override fun getDownloadsInGroupWithStatus(groupId: Int, statuses: List<Status>): List<DownloadInfo> {
        throwExceptionIfClosed()
        var downloads = requestDatabase.requestDao().getByGroupWithStatus(groupId, statuses)
        if (sanitize(downloads)) {
            downloads = downloads.filter { download ->
                statuses.any { it == download.status }
            }
        }
        return downloads
    }

    override fun getDownloadsByRequestIdentifier(identifier: Long): List<DownloadInfo> {
        throwExceptionIfClosed()
        val downloads = requestDatabase.requestDao().getDownloadsByRequestIdentifier(identifier)
        sanitize(downloads)
        return downloads
    }

    override fun getPendingDownloadsSorted(prioritySort: PrioritySort): List<DownloadInfo> {
        throwExceptionIfClosed()
        var downloads = if (prioritySort == PrioritySort.ASC) {
            requestDatabase.requestDao().getPendingDownloadsSorted(Status.QUEUED)
        } else {
            requestDatabase.requestDao().getPendingDownloadsSortedDesc(Status.QUEUED)
        }
        if (sanitize(downloads)) {
            downloads = downloads.filter { it.status == Status.QUEUED }
        }
        return downloads
    }

    override fun getAllGroupIds(): List<Int> {
        throwExceptionIfClosed()
        return requestDatabase.requestDao().getAllGroupIds()
    }

    override fun getDownloadsByTag(tag: String): List<DownloadInfo> {
        throwExceptionIfClosed()
        val downloads = requestDatabase.requestDao().getDownloadsByTag(tag)
        sanitize(downloads)
        return downloads
    }

    private val pendingCountQuery = "SELECT ${DownloadDatabase.COLUMN_ID} FROM ${DownloadDatabase.TABLE_NAME}" +
            " WHERE ${DownloadDatabase.COLUMN_STATUS} = '${Status.QUEUED.value}'" +
            " OR ${DownloadDatabase.COLUMN_STATUS} = '${Status.DOWNLOADING.value}'"

    private val pendingCountIncludeAddedQuery = "SELECT ${DownloadDatabase.COLUMN_ID} FROM ${DownloadDatabase.TABLE_NAME}" +
            " WHERE ${DownloadDatabase.COLUMN_STATUS} = '${Status.QUEUED.value}'" +
            " OR ${DownloadDatabase.COLUMN_STATUS} = '${Status.DOWNLOADING.value}'" +
            " OR ${DownloadDatabase.COLUMN_STATUS} = '${Status.ADDED.value}'"

    override fun getPendingCount(includeAddedDownloads: Boolean): Long {
        return try {
            val query = if (includeAddedDownloads) pendingCountIncludeAddedQuery else pendingCountQuery
            val cursor: Cursor = database.query(query)
            val count = cursor.count.toLong()
            cursor.close()
            count
        } catch (e: Exception) {
            -1
        }
    }

    override fun sanitizeOnFirstEntry() {
        throwExceptionIfClosed()
        liveSettings.execute {
            if (!it.didSanitizeDatabaseOnFirstEntry) {
                sanitize(get(), true)
                it.didSanitizeDatabaseOnFirstEntry = true
            }
        }
    }

    private val updatedDownloadsList = mutableListOf<DownloadInfo>()

    private fun sanitize(downloads: List<DownloadInfo>, firstEntry: Boolean = false): Boolean {
        updatedDownloadsList.clear()
        var downloadInfo: DownloadInfo
        for (element in downloads) {
            downloadInfo = element
            when (downloadInfo.status) {
                Status.COMPLETED -> onCompleted(downloadInfo)
                Status.DOWNLOADING -> onDownloading(downloadInfo, firstEntry)
                Status.QUEUED,
                Status.PAUSED -> onPaused(downloadInfo)
                Status.CANCELLED,
                Status.FAILED,
                Status.ADDED,
                Status.NONE,
                Status.DELETED,
                Status.REMOVED -> {
                }
            }
        }
        val updatedCount = updatedDownloadsList.size
        if (updatedCount > 0) {
            try {
                update(updatedDownloadsList)
            } catch (e: Exception) {
                logger.e("Failed to update", e)
            }
        }
        updatedDownloadsList.clear()
        return updatedCount > 0
    }

    private fun onPaused(downloadInfo: DownloadInfo) {
        if (downloadInfo.downloaded > 0) {
            if (fileExistChecksEnabled) {
                if (!hasDownloadBytes(defaultStorageResolver, downloadInfo)) {
                    downloadInfo.downloaded = 0
                    downloadInfo.total = -1L
                    downloadInfo.error = defaultNoError
                    updatedDownloadsList.add(downloadInfo)
                    delegate?.deleteTempFilesForDownload(downloadInfo)
                }
            }
        }
    }

    private fun onDownloading(downloadInfo: DownloadInfo, firstEntry: Boolean) {
        if (firstEntry) {
            // Always re-queue, even when every byte looks downloaded: a full byte count can precede the
            // final flush and checksum verification. Marking it COMPLETED here skipped the hash check and
            // never sent onCompleted. Re-queued, the downloader completes it through the normal path.
            downloadInfo.status = Status.QUEUED
            downloadInfo.error = defaultNoError
            updatedDownloadsList.add(downloadInfo)
        }
    }

    private fun onCompleted(downloadInfo: DownloadInfo) {
        if (downloadInfo.total < 1 && downloadInfo.downloaded > 0) {
            downloadInfo.total = downloadInfo.downloaded
            downloadInfo.error = defaultNoError
            updatedDownloadsList.add(downloadInfo)
        }
    }

    private fun sanitize(downloadInfo: DownloadInfo?, initializing: Boolean = false): Boolean {
        return if (downloadInfo == null) {
            false
        } else {
            sanitize(listOf(downloadInfo), initializing)
        }
    }

    override fun close() {
        if (closed) {
            return
        }
        closed = true
        // Room coordinates closing the connection with its background invalidation work.
        try {
            requestDatabase.close()
        } catch (_: Exception) {

        }
        logger.d("Database closed")
    }

    override fun getNewDownloadInfoInstance(): DownloadInfo {
        return DownloadInfo()
    }

    private fun throwExceptionIfClosed() {
        if (closed) {
            throw FetchException("$namespace database is closed")
        }
    }

}

private const val MAX_SQL_VARIABLES = 900
