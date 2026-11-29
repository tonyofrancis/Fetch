package com.tonyodev.fetch2core

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class StorageTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val resolver by lazy { DefaultStorageResolver(context, temp.root.absolutePath) }

    @Test
    fun fileExistsIsReadOnly() {
        val missing = File(temp.root, "missing.bin")
        assertFalse(resolver.fileExists(missing.absolutePath))
        assertFalse("checking must not create the file", missing.exists())
        assertFalse(resolver.fileExists(""))

        val present = temp.newFile("present.bin").apply { writeText("data") }
        assertTrue(resolver.fileExists(present.absolutePath))
        assertTrue(resolver.fileExists("file://${present.absolutePath}"))
        assertEquals("data", present.readText())
    }

    @Test
    fun incrementedNameKeepsExtension() {
        val original = temp.newFile("song.mp3")
        assertEquals(File(temp.root, "song (1).mp3").absolutePath, getIncrementedFileIfOriginalExists(original.absolutePath).absolutePath)
    }

    /** Regression: files without an extension became "name (1)." with a trailing dot. */
    @Test
    fun incrementedNameWithoutExtensionHasNoTrailingDot() {
        val original = temp.newFile("README")
        assertEquals(File(temp.root, "README (1)").absolutePath, getIncrementedFileIfOriginalExists(original.absolutePath).absolutePath)
    }

    @Test
    fun uniqueIdIsStableForUrlAndFile() {
        assertEquals(getUniqueId("https://a/b", "/f"), getUniqueId("https://a/b", "/f"))
        assertTrue(getUniqueId("https://a/b", "/f") != getUniqueId("https://a/c", "/f"))
    }

    /** Regression (#591): SAF renames need a display name, not the path or uri callers often pass. */
    @Test
    fun documentDisplayNameIsTheLastNameInAPathOrDocumentUri() {
        org.junit.Assert.assertEquals("song.mp3", getDocumentDisplayName("song.mp3"))
        org.junit.Assert.assertEquals("song.mp3", getDocumentDisplayName("/storage/emulated/0/Music/song.mp3"))
        org.junit.Assert.assertEquals("song.mp3",
                getDocumentDisplayName("content://com.android.externalstorage.documents/document/primary%3AMusic%2Fsong.mp3"))
    }
}
