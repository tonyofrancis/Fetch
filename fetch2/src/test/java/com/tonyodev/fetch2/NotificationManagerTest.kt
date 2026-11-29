package com.tonyodev.fetch2

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import androidx.core.app.NotificationCompat
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** Records what Fetch hands the notification manager and how often each notification is rebuilt. */
open class RecordingNotificationManager(context: Context) : DefaultFetchNotificationManager(context) {

    data class Post(val id: Int, val status: Status, val autoRetryAttempts: Int)

    @Volatile
    var fetch: Fetch? = null
    val posts = CopyOnWriteArrayList<Post>()
    val rebuilds = ConcurrentHashMap<Int, AtomicInteger>()

    override fun getFetchInstanceForNamespace(namespace: String): Fetch = fetch!!

    override fun postDownloadUpdate(download: Download): Boolean {
        posts.add(Post(download.id, download.status, download.autoRetryAttempts))
        return super.postDownloadUpdate(download)
    }

    override fun updateNotification(notificationBuilder: NotificationCompat.Builder, downloadNotification: DownloadNotification, context: Context) {
        rebuilds.getOrPut(downloadNotification.notificationId) { AtomicInteger() }.incrementAndGet()
        super.updateNotification(notificationBuilder, downloadNotification, context)
    }

    fun lastStatus(id: Int): Status? = posts.lastOrNull { it.id == id }?.status
    fun postCount(id: Int): Int = posts.count { it.id == id }
}

@RunWith(AndroidJUnit4::class)
class NotificationManagerTest {

    private val server = MockWebServer()
    private var harness: FetchTestHarness? = null

    @After
    fun tearDown() {
        harness?.close()
        server.shutdown()
    }

    private fun start(dispatcher: Dispatcher, manager: RecordingNotificationManager, configure: FetchConfiguration.Builder.() -> Unit = {}): FetchTestHarness {
        server.dispatcher = dispatcher
        server.start()
        return FetchTestHarness(configure = {
            setNotificationManager(manager)
            configure()
        }).also {
            harness = it
            manager.fetch = it.fetch
        }
    }

    private fun FetchTestHarness.enqueue(name: String, group: Int = 0): Request {
        val ok = AtomicReference<Request>()
        val request = Request(server.url("/$name").toString(), file(name)).also { it.groupId = group }
        fetch.enqueue(request, { ok.set(it) }, { throw AssertionError("enqueue: $it") })
        awaitMain(message = "enqueue $name") { ok.get() != null }
        return ok.get()
    }

    /** Regression: freezing re-queued a running download without a callback, so its notification kept showing "Downloading". */
    @Test
    fun notificationLeavesDownloadingWhenFreezeRequeuesTheDownload() {
        val manager = RecordingNotificationManager(ApplicationProvider.getApplicationContext())
        val h = start(ContentDispatcher(randomBytes(200_000), supportsRanges = true, throttleBytesPerSecond = 40_000), manager)
        val request = h.enqueue("frozen.bin")
        h.awaitMain(message = "downloading notification") { manager.lastStatus(request.id) == Status.DOWNLOADING }

        h.fetch.freeze()

        h.awaitMain(message = "queued notification after freeze") { manager.lastStatus(request.id) == Status.QUEUED }
    }

    /**
     * Regression: an automatic retry re-queued a running download, but onQueued never reached the notification
     * manager, so the notification kept showing "Downloading". The first attempt breaks off mid-transfer.
     */
    @Test
    fun autoRetryUpdatesTheNotification() {
        val manager = RecordingNotificationManager(ApplicationProvider.getApplicationContext())
        val inner = ContentDispatcher(randomBytes(64_000), supportsRanges = true)
        val failedOnce = AtomicBoolean(false)
        val dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                    if (request.method == "GET" && failedOnce.compareAndSet(false, true)) {
                        inner.dispatch(request).setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
                    } else {
                        inner.dispatch(request)
                    }
        }
        val h = start(dispatcher, manager) { setAutoRetryMaxAttempts(2) }
        val request = h.enqueue("retry.bin")

        h.awaitMain(message = "download to complete") { manager.lastStatus(request.id) == Status.COMPLETED }
        assertTrue("posts: ${manager.posts}", manager.posts.any { it.id == request.id && it.status == Status.QUEUED && it.autoRetryAttempts == 1 })
    }

    /**
     * Regression: every update re-posted every notification in the group, so N parallel downloads sent N times
     * the notifications and Android started dropping them. Only the notification that changed is rebuilt now.
     */
    @Test
    fun updatingOneDownloadDoesNotRebuildItsGroupSiblings() {
        val manager = RecordingNotificationManager(ApplicationProvider.getApplicationContext())
        val h = start(ContentDispatcher(randomBytes(120_000), supportsRanges = true, throttleBytesPerSecond = 60_000), manager) {
            setDownloadConcurrentLimit(2)
            setProgressReportingInterval(50)
        }
        val a = h.enqueue("a.bin", group = 7)
        val b = h.enqueue("b.bin", group = 7)
        h.awaitMain(timeoutMillis = 20_000, message = "both complete") {
            manager.lastStatus(a.id) == Status.COMPLETED && manager.lastStatus(b.id) == Status.COMPLETED
        }
        // Allow a couple of time-based refreshes (see DefaultFetchNotificationManager.notify).
        for (id in listOf(a.id, b.id)) {
            val rebuilds = manager.rebuilds[id]?.get() ?: 0
            assertTrue("download $id rebuilt $rebuilds times for ${manager.postCount(id)} updates",
                    rebuilds <= manager.postCount(id) + 2)
        }
    }

    /**
     * Regression: DefaultFetchNotificationManager's constructor called createNotificationChannels and
     * registerBroadcastReceiver, which subclasses override, before the subclass's own fields were set.
     */
    @Test
    fun subclassFieldsAreSetBeforeOverriddenSetupRuns() {
        val context: Context = ApplicationProvider.getApplicationContext()
        val manager = object : RecordingNotificationManager(context) {
            private val channelId = "custom-channel"
            val setUpCalls = mutableListOf<String>()

            override fun createNotificationChannels(context: Context, notificationManager: NotificationManager) {
                setUpCalls.add("channels")
                notificationManager.createNotificationChannel(NotificationChannel(channelId, "Custom", NotificationManager.IMPORTANCE_LOW))
            }

            override fun getChannelId(notificationId: Int, context: Context): String = channelId

            override fun registerBroadcastReceiver() {
                setUpCalls.add("receiver")
                super.registerBroadcastReceiver()
            }
        }

        manager.postDownloadUpdate(newDownloadInfo().apply { status = Status.DOWNLOADING; id = 99 })
        manager.postDownloadUpdate(newDownloadInfo().apply { status = Status.DOWNLOADING; id = 99; downloaded = 10 })

        val system = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        assertNotNull(system.getNotificationChannel("custom-channel"))
        assertEquals("channels are created once", 1, manager.setUpCalls.count { it == "channels" })
        manager.unregisterBroadcastReceiver()
    }
}
