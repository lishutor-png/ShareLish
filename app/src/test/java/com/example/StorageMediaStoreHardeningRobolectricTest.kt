package com.example

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import androidx.test.core.app.ApplicationProvider
import com.example.core.storage.AndroidSafFileStreamReader
import com.example.core.storage.AndroidShareLishStorageTarget
import com.example.core.storage.MediaStorePublishException
import com.example.core.storage.SourcePermissionRevokedException
import com.example.core.transfer.DuplicateFilePolicy
import com.example.core.transfer.ResumableFileMetadata
import com.example.core.transfer.SourceIdentityStatus
import com.example.core.transfer.SourceIdentityValidator
import com.example.domain.model.StorageFolderOption
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver

/**
 * Stage 4C Robolectric tests (2 tests) covering Android ContentResolver edge cases:
 * - Case 07: SAF persistable permission revoked (`SecurityException` -> `PERMISSION_REVOKED`).
 * - Case 13: MediaStore publication failure (`IS_PENDING = 0` update fails -> deletes pending row,
 *   preserves `.part` staging, throws [MediaStorePublishException]).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = android.app.Application::class)
class StorageMediaStoreHardeningRobolectricTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
    }

    // 07. SAF permission revoked surfaces PERMISSION_REVOKED cleanly
    @Test
    fun `07 revoked SAF permission returns PERMISSION_REVOKED without crashing`() {
        val authority = "com.example.sharelish.test.revoked"
        Robolectric.buildContentProvider(RevokedSafProvider::class.java).create(authority)
        val uri = "content://$authority/document/42"

        val reader = AndroidSafFileStreamReader(context)
        val meta = reader.inspectSource(uri)
        assertTrue(meta.permissionRevoked)

        val fileMeta = ResumableFileMetadata(
            fileId = "f1",
            sanitizedFileName = "secret.pdf",
            sourceRef = uri,
            sizeBytes = 1024L,
            chunkSizeBytes = 8 * 1024,
            totalChunkCount = 1
        )
        val validation = SourceIdentityValidator().validate(fileMeta, reader)
        assertEquals(SourceIdentityStatus.PERMISSION_REVOKED, validation.status)

        val streamError = runCatching { reader.openBufferedStream(uri) }.exceptionOrNull()
        assertTrue(
            "Expected SourcePermissionRevokedException, got: ${streamError?.javaClass?.name}: ${streamError?.message}",
            streamError is SourcePermissionRevokedException
        )
    }

    // 13. MediaStore publication failure removes ONLY pending row and preserves `.part` staging
    @Test
    fun `13 MediaStore publish failure deletes pending row and preserves staging file`() {
        assertTrue(Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
        val provider = FailingMediaStoreProvider(context.cacheDir)
        val info = android.content.pm.ProviderInfo().apply { authority = MediaStore.AUTHORITY }
        provider.attachInfo(context, info)
        ShadowContentResolver.registerProviderInternal(MediaStore.AUTHORITY, provider)

        val target = AndroidShareLishStorageTarget(
            context = context,
            folderOptionProvider = { StorageFolderOption.DOWNLOADS },
            availableBytesProvider = { 100L * 1024L * 1024L }
        )
        val handle = target.openResumableStagedFile(
            transferId = "tr_ms_13",
            fileId = "f1",
            rawFileName = "photo_publish_fail.jpg",
            expectedSizeBytes = 16L,
            mimeType = "image/jpeg",
            duplicatePolicy = DuplicateFilePolicy.AUTO_RENAME
        )
        handle.writeChunkAt(0L, ByteArray(16) { 0x2A }, 0, 16)
        handle.flushAndSync()
        handle.pauseAndPreserve()

        val err = runCatching { handle.commit() }.exceptionOrNull()
        assertTrue(
            "Expected MediaStorePublishException, got: ${err?.javaClass?.name}: ${err?.message}",
            err is MediaStorePublishException
        )
        assertEquals("Pending row update must be attempted", 1, provider.updateAttempts)
        assertEquals("Pending MediaStore row must be cleaned up", 1, provider.deletedUris.size)
        assertTrue(
            "Pending row URI must match inserted row",
            provider.deletedUris.single().toString().endsWith("/101")
        )
        assertTrue(
            "Verified .part staging must be preserved for retry",
            target.stagingFileExists("tr_ms_13", "f1")
        )
        assertFalse(
            "Existing unrelated final rows must never be deleted",
            provider.deletedUris.any { it.toString().endsWith("/999") }
        )
    }

    class RevokedSafProvider : ContentProvider() {
        override fun onCreate(): Boolean = true
        override fun query(
            uri: Uri, projection: Array<out String>?, selection: String?,
            selectionArgs: Array<out String>?, sortOrder: String?
        ): Cursor? = throw SecurityException("Permission Denial: read revoked")
        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? =
            throw SecurityException("Permission Denial: stream revoked")
    }

    private class FailingMediaStoreProvider(
        scratchDir: File
    ) : ContentProvider() {
        val deletedUris = mutableListOf<Uri>()
        var updateAttempts = 0
        private val backingFile = File(scratchDir, "mediastore_pending_test.bin")

        override fun onCreate(): Boolean = true
        override fun query(
            uri: Uri, projection: Array<out String>?, selection: String?,
            selectionArgs: Array<out String>?, sortOrder: String?
        ): Cursor? = null
        override fun getType(uri: Uri): String? = "image/jpeg"
        override fun insert(uri: Uri, values: ContentValues?): Uri {
            backingFile.writeBytes(ByteArray(0))
            return Uri.withAppendedPath(uri, "101")
        }
        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor =
            ParcelFileDescriptor.open(
                backingFile,
                ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_READ_WRITE or ParcelFileDescriptor.MODE_TRUNCATE
            )
        override fun update(
            uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?
        ): Int {
            updateAttempts++
            return 0 // Simulate IS_PENDING=0 publication rejection
        }
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int {
            deletedUris.add(uri)
            return 1
        }
    }
}
