package com.tonyodev.fetch2.helper

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.tonyodev.fetch2.AbstractFetchListener
import com.tonyodev.fetch2.Status
import com.tonyodev.fetch2.database.DownloadInfo
import com.tonyodev.fetch2.database.FetchDatabaseManager
import com.tonyodev.fetch2.database.FetchDatabaseManagerWrapper
import com.tonyodev.fetch2.newDatabaseManager
import com.tonyodev.fetch2.newDownloadInfo
import com.tonyodev.fetch2.onBackground
import com.tonyodev.fetch2.util.DEFAULT_GLOBAL_AUTO_RETRY_ATTEMPTS
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class FileDownloaderDelegateTest {

    /**
     * Regression: the delegate checked `interrupted` and then wrote DOWNLOADING without a lock. A pause that
     * interrupted the worker and wrote PAUSED inside that gap was overwritten, leaving the row DOWNLOADING
     * with no worker behind it. The worker is held between its check and its write to open the gap on purpose.
     */
    @Test
    fun pauseLandingBetweenCheckAndWriteIsNotOverwritten() {
        val real = newDatabaseManager(ApplicationProvider.getApplicationContext())
        val info = newDownloadInfo(file = "/tmp/race.bin").apply { status = Status.QUEUED }
        onBackground { real.insert(info) }

        val workerInWrite = CountDownLatch(1)
        val releaseWorker = CountDownLatch(1)
        val gated = object : FetchDatabaseManager<DownloadInfo> by real {
            override fun update(downloadInfo: DownloadInfo) {
                if (downloadInfo.status == Status.DOWNLOADING) {
                    workerInWrite.countDown()
                    releaseWorker.await(5, TimeUnit.SECONDS)
                }
                real.update(downloadInfo)
            }
        }
        val delegate = FileDownloaderDelegate(
            downloadInfoUpdater = DownloadInfoUpdater(FetchDatabaseManagerWrapper(gated)),
            fetchListener = object : AbstractFetchListener() {},
            retryOnNetworkGain = false,
            globalAutoRetryMaxAttempts = DEFAULT_GLOBAL_AUTO_RETRY_ATTEMPTS)

        val worker = Thread { delegate.onStarted(onBackground { real.get(info.id)!! }, emptyList(), 1) }
        worker.start()
        assertEquals(true, workerInWrite.await(5, TimeUnit.SECONDS))

        // What FetchHandlerImpl.pause does: interrupt the worker, then write PAUSED.
        val pauser = Thread {
            delegate.interrupted = true
            val row = real.get(info.id)!!
            row.status = Status.PAUSED
            real.update(row)
        }
        pauser.start()
        pauser.join(300)
        releaseWorker.countDown()
        worker.join(5_000)
        pauser.join(5_000)

        assertEquals(Status.PAUSED, onBackground { real.get(info.id)!!.status })
        onBackground { real.close() }
    }
}
