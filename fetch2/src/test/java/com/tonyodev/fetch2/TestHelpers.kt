package com.tonyodev.fetch2

import android.content.Context
import com.tonyodev.fetch2.database.DownloadDatabase
import com.tonyodev.fetch2.database.DownloadInfo
import com.tonyodev.fetch2.database.FetchDatabaseManagerImpl
import com.tonyodev.fetch2.fetch.LiveSettings
import com.tonyodev.fetch2.util.toDownloadInfo
import com.tonyodev.fetch2core.DefaultStorageResolver
import com.tonyodev.fetch2core.FetchLogger
import com.tonyodev.fetch2core.getFileTempDir
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Room refuses to run queries on the main thread, and Robolectric tests run on it. */
private val dbExecutor = Executors.newSingleThreadExecutor()

fun <T> onBackground(block: () -> T): T = dbExecutor.submit(Callable { block() }).get(10, TimeUnit.SECONDS)

val testLogger = FetchLogger(false, "FetchTest")

fun newDatabaseManager(context: Context, namespace: String = "test-${System.nanoTime()}"): FetchDatabaseManagerImpl {
    return onBackground {
        FetchDatabaseManagerImpl(
            context = context,
            namespace = namespace,
            logger = testLogger,
            migrations = DownloadDatabase.getMigrations(),
            liveSettings = LiveSettings(namespace),
            fileExistChecksEnabled = false,
            defaultStorageResolver = DefaultStorageResolver(context, getFileTempDir(context))
        )
    }
}

fun newDownloadInfo(url: String = "https://example.com/file.bin", file: String = "/tmp/file.bin", namespace: String = "test"): DownloadInfo {
    val info = Request(url, file).toDownloadInfo(DownloadInfo())
    info.namespace = namespace
    return info
}
