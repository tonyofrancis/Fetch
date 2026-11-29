package com.tonyodev.fetch2

import android.Manifest
import android.content.Intent
import android.content.pm.ProviderInfo
import android.content.pm.ResolveInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.DocumentsProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import java.io.File
import java.util.concurrent.atomic.AtomicReference

/** A Storage Access Framework provider backed by plain files; document ids are file names in [root]. */
class TestDocumentsProvider : DocumentsProvider() {

    companion object {
        const val AUTHORITY = "com.tonyodev.fetch2.test.documents"
        lateinit var root: File

        fun uriFor(documentId: String): String = DocumentsContract.buildDocumentUri(AUTHORITY, documentId).toString()
    }

    override fun onCreate(): Boolean = true

    override fun queryRoots(projection: Array<out String>?): Cursor = MatrixCursor(arrayOf(DocumentsContract.Root.COLUMN_ROOT_ID))

    override fun queryDocument(documentId: String, projection: Array<out String>?): Cursor {
        val file = File(root, documentId)
        return MatrixCursor(arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_SIZE,
                Document.COLUMN_MIME_TYPE, Document.COLUMN_FLAGS)).apply {
            addRow(arrayOf(documentId, file.name, file.length(), "application/octet-stream",
                    Document.FLAG_SUPPORTS_RENAME or Document.FLAG_SUPPORTS_WRITE))
        }
    }

    override fun queryChildDocuments(parentDocumentId: String, projection: Array<out String>?, sortOrder: String?): Cursor =
            MatrixCursor(arrayOf(Document.COLUMN_DOCUMENT_ID))

    override fun openDocument(documentId: String, mode: String, signal: CancellationSignal?): ParcelFileDescriptor =
            ParcelFileDescriptor.open(File(root, documentId), ParcelFileDescriptor.parseMode(mode))

    // Like real providers, the new document id is chosen here and can differ from the display name asked for.
    override fun renameDocument(documentId: String, displayName: String): String {
        val newId = "renamed-$displayName"
        check(File(root, documentId).renameTo(File(root, newId)))
        return newId
    }
}

@RunWith(AndroidJUnit4::class)
class SafRenameTest {

    private lateinit var harness: FetchTestHarness

    @Before
    fun setUp() {
        harness = FetchTestHarness()
        TestDocumentsProvider.root = File(harness.dir, "saf").apply { mkdirs() }
        val info = ProviderInfo().apply {
            authority = TestDocumentsProvider.AUTHORITY
            name = TestDocumentsProvider::class.java.name
            packageName = harness.context.packageName
            exported = true
            grantUriPermissions = true
            readPermission = Manifest.permission.MANAGE_DOCUMENTS
            writePermission = Manifest.permission.MANAGE_DOCUMENTS
        }
        Robolectric.buildContentProvider(TestDocumentsProvider::class.java).create(info)
        // DocumentsContract.isDocumentUri asks the package manager which providers serve documents.
        shadowOf(harness.context.packageManager)
                .addResolveInfoForIntent(Intent(DocumentsContract.PROVIDER_INTERFACE), ResolveInfo().apply { providerInfo = info })
    }

    @After
    fun tearDown() {
        harness.close()
    }

    /**
     * Regression (#591): renaming a completed download saved through SAF always failed. renameDocument takes
     * a display name and returns the new document uri, but StorageResolver.renameFile only returned a Boolean,
     * so Fetch passed the wrong argument and could not record where the file went.
     */
    @Test
    fun renamesACompletedContentUriDownload() {
        val content = randomBytes(2048)
        File(TestDocumentsProvider.root, "old.bin").writeBytes(content)
        val completed = CompletedDownload().apply {
            url = "https://example.com/old.bin"
            file = TestDocumentsProvider.uriFor("old.bin")
            fileByteSize = content.size.toLong()
        }
        val added = AtomicReference<Download>()
        harness.fetch.addCompletedDownload(completed, false, { added.set(it) }, { throw AssertionError("add: $it") })
        harness.awaitMain(message = "completed download added") { added.get() != null }

        val renamed = AtomicReference<Download>()
        val failed = AtomicReference<Error>()
        harness.fetch.renameCompletedDownloadFile(added.get().id, "new.bin", { renamed.set(it) }, { failed.set(it) })
        harness.awaitMain(message = "rename result") { renamed.get() != null || failed.get() != null }

        assertNull("rename failed: ${failed.get()}", failed.get())
        val expectedUri = TestDocumentsProvider.uriFor("renamed-new.bin")
        assertEquals(expectedUri, renamed.get().file)
        assertFalse(File(TestDocumentsProvider.root, "old.bin").exists())
        assertArrayEquals(content, File(TestDocumentsProvider.root, "renamed-new.bin").readBytes())

        val all = AtomicReference<List<Download>>()
        harness.fetch.getDownloads { all.set(it) }
        harness.awaitMain(message = "downloads") { all.get() != null }
        assertEquals(listOf(expectedUri), all.get().map { it.file })
        assertTrue(all.get().single().status == Status.COMPLETED)
    }
}
