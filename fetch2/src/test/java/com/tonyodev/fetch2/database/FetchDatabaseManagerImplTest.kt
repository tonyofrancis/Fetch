package com.tonyodev.fetch2.database

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.tonyodev.fetch2.Status
import com.tonyodev.fetch2.newDatabaseManager
import com.tonyodev.fetch2.newDownloadInfo
import com.tonyodev.fetch2.onBackground
import com.tonyodev.fetch2core.Extras
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class FetchDatabaseManagerImplTest {

    private lateinit var manager: FetchDatabaseManagerImpl

    @Before
    fun setUp() {
        manager = newDatabaseManager(ApplicationProvider.getApplicationContext())
    }

    @After
    fun tearDown() {
        onBackground { manager.close() }
    }

    @Test
    fun insertThenGetRoundTripsAllFields() {
        val info = newDownloadInfo()
        info.extras = Extras(mapOf("k" to "v"))
        info.headers = mapOf("Authorization" to "token")
        val (_, inserted) = onBackground { manager.insert(info) }
        assertTrue(inserted)

        val loaded = onBackground { manager.get(info.id) }
        assertNotNull(loaded)
        assertEquals(info.url, loaded!!.url)
        assertEquals(info.file, loaded.file)
        assertEquals("v", loaded.extras.getString("k", ""))
        assertEquals("token", loaded.headers["Authorization"])
    }

    /** Regression: the UPDATE used a quoted '?' so the bind failed and extras were never saved. */
    @Test
    fun updateExtrasPersistsNewExtras() {
        val info = newDownloadInfo()
        onBackground { manager.insert(info) }

        val updated = onBackground { manager.updateExtras(info.id, Extras(mapOf("color" to "blue"))) }

        assertEquals("blue", updated!!.extras.getString("color", ""))
        val reloaded = onBackground { manager.get(info.id) }
        assertEquals("blue", reloaded!!.extras.getString("color", ""))
    }

    @Test
    fun updateFileBytesInfoAndStatusOnlyWritesProgress() {
        val info = newDownloadInfo()
        onBackground { manager.insert(info) }
        info.downloaded = 512
        info.total = 1024
        info.status = Status.DOWNLOADING

        onBackground { manager.updateFileBytesInfoAndStatusOnly(info) }

        val reloaded = onBackground { manager.get(info.id) }!!
        assertEquals(512L, reloaded.downloaded)
        assertEquals(1024L, reloaded.total)
        assertEquals(Status.DOWNLOADING, reloaded.status)
    }
}
