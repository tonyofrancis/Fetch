package com.tonyodev.fetch2.database

import com.tonyodev.fetch2.PrioritySort
import com.tonyodev.fetch2.Status
import com.tonyodev.fetch2core.Extras
import com.tonyodev.fetch2core.Logger

class FetchDatabaseManagerWrapper(private val fetchDatabaseManager: FetchDatabaseManager<DownloadInfo>): FetchDatabaseManager<DownloadInfo> {

    override val logger: Logger = fetchDatabaseManager.logger
    private val lock = Any()

    override val isClosed: Boolean
        get() {
            return synchronized(lock) {
                fetchDatabaseManager.isClosed
            }
        }

    override var delegate: FetchDatabaseManager.Delegate<DownloadInfo>?
        get() {
            return synchronized(lock) {
                fetchDatabaseManager.delegate
            }
        }
        set(value) {
            synchronized(lock) {
                fetchDatabaseManager.delegate = value
            }
        }

    override fun insert(downloadInfo: DownloadInfo): Pair<DownloadInfo, Boolean> {
        return synchronized(lock) {
            fetchDatabaseManager.insert(downloadInfo)
        }
    }

    override fun insert(downloadInfoList: List<DownloadInfo>): List<Pair<DownloadInfo, Boolean>> {
        return synchronized(lock) {
            fetchDatabaseManager.insert(downloadInfoList)
        }
    }

    /** Replace rows by file, including requests whose refreshed URL gives them a new primary key. */
    internal fun storeEnqueued(previous: List<DownloadInfo>, downloads: List<DownloadInfo>) {
        synchronized(lock) {
            val previousIds = previous.mapTo(mutableSetOf()) { it.id }
            val (updated, inserted) = downloads.partition { it.id in previousIds }
            val updatedIds = updated.mapTo(mutableSetOf()) { it.id }
            val replaced = previous.filter { it.id !in updatedIds }
            val write = {
                if (replaced.isNotEmpty()) fetchDatabaseManager.delete(replaced)
                if (updated.isNotEmpty()) fetchDatabaseManager.update(updated)
                if (inserted.isNotEmpty()) {
                    val results = fetchDatabaseManager.insert(inserted)
                    check(results.size == inserted.size && results.all { it.second }) { "Batch insert failed" }
                }
            }
            if (fetchDatabaseManager is FetchDatabaseManagerImpl) {
                fetchDatabaseManager.runInTransaction(write)
            } else {
                // Older custom database managers expose only CRUD operations.
                try {
                    write()
                } catch (failure: Exception) {
                    try {
                        val added = inserted.filter { fetchDatabaseManager.get(it.id)?.file == it.file }
                        if (added.isNotEmpty()) fetchDatabaseManager.delete(added)
                        val (missing, present) = previous.partition { fetchDatabaseManager.get(it.id) == null }
                        if (present.isNotEmpty()) fetchDatabaseManager.update(present)
                        if (missing.isNotEmpty()) fetchDatabaseManager.insert(missing)
                    } catch (rollback: Exception) {
                        failure.addSuppressed(rollback)
                    }
                    throw failure
                }
            }
        }
    }

    internal fun claimDestination(info: DownloadInfo, path: String) {
        synchronized(lock) {
            val owner = fetchDatabaseManager.getByFile(path)
            check(owner == null || owner.id == info.id) { "Destination is already in use" }
            val row = checkNotNull(fetchDatabaseManager.get(info.id))
            row.file = path
            fetchDatabaseManager.update(row)
            info.file = path
        }
    }

    override fun delete(downloadInfo: DownloadInfo) {
        synchronized(lock) {
            fetchDatabaseManager.delete(downloadInfo)
        }
    }

    override fun delete(downloadInfoList: List<DownloadInfo>) {
        synchronized(lock) {
            fetchDatabaseManager.delete(downloadInfoList)
        }
    }

    override fun deleteAll() {
        synchronized(lock) {
            fetchDatabaseManager.deleteAll()
        }
    }

    override fun update(downloadInfo: DownloadInfo) {
        synchronized(lock) {
            fetchDatabaseManager.update(downloadInfo)
        }
    }

    override fun update(downloadInfoList: List<DownloadInfo>) {
        return synchronized(lock) {
            fetchDatabaseManager.update(downloadInfoList)
        }
    }

    override fun updateFileBytesInfoAndStatusOnly(downloadInfo: DownloadInfo) {
        return synchronized(lock) {
            fetchDatabaseManager.updateFileBytesInfoAndStatusOnly(downloadInfo)
        }
    }

    override fun get(): List<DownloadInfo> {
        return synchronized(lock) {
            fetchDatabaseManager.get()
        }
    }

    override fun get(id: Int): DownloadInfo? {
        return synchronized(lock) {
            fetchDatabaseManager.get(id)
        }
    }

    override fun get(ids: List<Int>): List<DownloadInfo?> {
        return synchronized(lock) {
            fetchDatabaseManager.get(ids)
        }
    }

    override fun getByFile(file: String): DownloadInfo? {
        return synchronized(lock) {
            fetchDatabaseManager.getByFile(file)
        }
    }

    override fun getByStatus(status: Status): List<DownloadInfo> {
        return synchronized(lock) {
            fetchDatabaseManager.getByStatus(status)
        }
    }

    override fun getByStatus(statuses: List<Status>): List<DownloadInfo> {
        return synchronized(lock) {
            fetchDatabaseManager.getByStatus(statuses)
        }
    }

    override fun getByGroup(group: Int): List<DownloadInfo> {
        return synchronized(lock) {
            fetchDatabaseManager.getByGroup(group)
        }
    }

    override fun getAllGroupIds(): List<Int> {
        return synchronized(lock) {
            fetchDatabaseManager.getAllGroupIds()
        }
    }

    override fun getDownloadsByTag(tag: String): List<DownloadInfo> {
        return synchronized(lock) {
            fetchDatabaseManager.getDownloadsByTag(tag)
        }
    }

    override fun getDownloadsInGroupWithStatus(groupId: Int, statuses: List<Status>): List<DownloadInfo> {
        return synchronized(lock) {
            fetchDatabaseManager.getDownloadsInGroupWithStatus(groupId, statuses)
        }
    }

    override fun getDownloadsByRequestIdentifier(identifier: Long): List<DownloadInfo> {
        return synchronized(lock) {
            fetchDatabaseManager.getDownloadsByRequestIdentifier(identifier)
        }
    }

    override fun getPendingDownloadsSorted(prioritySort: PrioritySort): List<DownloadInfo> {
        return synchronized(lock) {
            fetchDatabaseManager.getPendingDownloadsSorted(prioritySort)
        }
    }

    override fun sanitizeOnFirstEntry() {
       synchronized(lock) {
           fetchDatabaseManager.sanitizeOnFirstEntry()
       }
    }

    override fun updateExtras(id: Int, extras: Extras): DownloadInfo? {
       return synchronized(lock) {
           fetchDatabaseManager.updateExtras(id, extras)
       }
    }

    override fun getPendingCount(includeAddedDownloads: Boolean): Long {
        return synchronized(lock) {
            fetchDatabaseManager.getPendingCount(includeAddedDownloads)
        }
    }

    override fun getNewDownloadInfoInstance(): DownloadInfo {
        return fetchDatabaseManager.getNewDownloadInfoInstance()
    }

    override fun close() {
        synchronized(lock) {
            fetchDatabaseManager.close()
        }
    }

}