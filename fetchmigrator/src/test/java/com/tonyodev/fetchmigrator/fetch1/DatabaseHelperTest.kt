package com.tonyodev.fetchmigrator.fetch1

import android.content.ContentValues
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DatabaseHelperTest {

    private lateinit var helper: DatabaseHelper

    @Before
    fun setUp() {
        helper = DatabaseHelper(ApplicationProvider.getApplicationContext())
    }

    @After
    fun tearDown() {
        helper.close()
    }

    private fun insertRow(id: Long, file: String, status: Int) {
        val values = ContentValues().apply {
            put(DatabaseHelper.COLUMN_ID, id)
            put(DatabaseHelper.COLUMN_URL, "https://example.com/$id")
            put(DatabaseHelper.COLUMN_FILEPATH, file)
            put(DatabaseHelper.COLUMN_STATUS, status)
            put(DatabaseHelper.COLUMN_HEADERS, "{}")
            put(DatabaseHelper.COLUMN_DOWNLOADED_BYTES, 10L)
            put(DatabaseHelper.COLUMN_FILE_SIZE, 10L)
            put(DatabaseHelper.COLUMN_ERROR, -1)
            put(DatabaseHelper.COLUMN_PRIORITY, 600)
        }
        helper.writableDatabase.insertOrThrow(DatabaseHelper.TABLE_NAME, null, values)
    }

    private fun statusAndError(id: Long): Pair<Int, Int> {
        helper.readableDatabase.rawQuery(
            "SELECT ${DatabaseHelper.COLUMN_STATUS}, ${DatabaseHelper.COLUMN_ERROR} FROM ${DatabaseHelper.TABLE_NAME} WHERE ${DatabaseHelper.COLUMN_ID} = ?",
            arrayOf(id.toString())
        ).use { cursor ->
            cursor.moveToFirst()
            return Pair(cursor.getInt(0), cursor.getInt(1))
        }
    }

    /** Regression: clean() built invalid SQL ("SET _status = ?,904, _error = ?") and threw for any missing file. */
    @Test
    fun cleanMarksCompletedDownloadsWithMissingFilesAsErrored() {
        insertRow(1, "/definitely/missing/file.bin", FetchConst.STATUS_DONE)

        helper.clean()

        assertEquals(Pair(FetchConst.STATUS_ERROR, FetchConst.ERROR_FILE_NOT_FOUND), statusAndError(1))
    }

    @Test
    fun verifyOkRequeuesInterruptedDownloads() {
        insertRow(2, "/tmp/two.bin", FetchConst.STATUS_DOWNLOADING)

        helper.verifyOK()

        assertEquals(FetchConst.STATUS_QUEUED, statusAndError(2).first)
    }
}
