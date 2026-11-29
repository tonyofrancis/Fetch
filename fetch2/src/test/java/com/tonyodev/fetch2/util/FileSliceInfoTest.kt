package com.tonyodev.fetch2.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FileSliceInfoTest {

    private fun assertCovers(total: Long, requested: Int) {
        val info = getFileSliceInfo(requested, total)
        val lastStart = info.bytesPerFileSlice * (info.slicingCount - 1)
        assertTrue("slice starts past EOF for total=$total requested=$requested: $info", lastStart < total)
        assertTrue("slices don't cover file for total=$total: $info", info.bytesPerFileSlice * info.slicingCount >= total)
    }

    /** Regression: "total / 1024F * 1024F" equals total, so every file was cut into 6 slices. */
    @Test
    fun defaultSliceCountDependsOnSize() {
        assertEquals(2, getFileSliceInfo(DEFAULT_FILE_SLICE_NO_LIMIT_SET, 500_000).slicingCount)
        assertEquals(4, getFileSliceInfo(DEFAULT_FILE_SLICE_NO_LIMIT_SET, 50L * 1024 * 1024).slicingCount)
        assertEquals(6, getFileSliceInfo(DEFAULT_FILE_SLICE_NO_LIMIT_SET, 2L * 1024 * 1024 * 1024).slicingCount)
    }

    /** Regression: tiny files produced slices that started past the end of the file (HTTP 416). */
    @Test
    fun noSliceStartsPastTheEndOfTheFile() {
        for (total in 1L..64L) {
            for (requested in listOf(DEFAULT_FILE_SLICE_NO_LIMIT_SET, 1, 2, 3, 6, 10)) {
                assertCovers(total, requested)
            }
        }
        assertCovers(5_000_000_123L, 6)
    }
}
