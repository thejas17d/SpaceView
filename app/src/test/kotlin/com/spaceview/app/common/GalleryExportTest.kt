package com.spaceview.app.common

import android.Manifest
import android.app.Application
import android.content.ContentProvider
import android.content.ContentUris
import android.content.ContentValues
import android.database.Cursor
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowEnvironment
import java.io.File
import java.io.FileNotFoundException
import java.util.TimeZone

/** PLAN v4 Save to Photos: the MediaStore writes on API 29+ and the API 24–28 path, against a fake media provider. */
@RunWith(RobolectricTestRunner::class)
class GalleryExportTest {

    /** A minimal "media" provider: rows in memory, item bytes in temp files. */
    class FakeMedia : ContentProvider() {
        val rows = mutableMapOf<Long, ContentValues>()
        val files = mutableMapOf<Long, File>()
        var failWrites = false
        private var next = 1L

        override fun onCreate() = true
        override fun getType(uri: Uri) = "image/jpeg"
        override fun query(uri: Uri, p: Array<out String>?, s: String?, a: Array<out String>?, o: String?): Cursor? = null

        override fun insert(uri: Uri, values: ContentValues?): Uri {
            val id = next++
            rows[id] = ContentValues(values)
            return ContentUris.withAppendedId(uri, id)
        }

        override fun update(uri: Uri, values: ContentValues?, s: String?, a: Array<out String>?): Int {
            rows[ContentUris.parseId(uri)]?.putAll(values) ?: return 0
            return 1
        }

        override fun delete(uri: Uri, s: String?, a: Array<out String>?): Int {
            val id = ContentUris.parseId(uri)
            files.remove(id)?.delete()
            return if (rows.remove(id) != null) 1 else 0
        }

        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
            if (failWrites) throw FileNotFoundException("disk full")
            val id = ContentUris.parseId(uri)
            val f = files.getOrPut(id) { File.createTempFile("media", ".jpg") }
            return ParcelFileDescriptor.open(f, ParcelFileDescriptor.parseMode(mode))
        }
    }

    private lateinit var app: Application
    private lateinit var media: FakeMedia
    private val bitmap: Bitmap = Bitmap.createBitmap(40, 30, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.YELLOW) }

    @Before fun setUp() {
        app = RuntimeEnvironment.getApplication()
        media = Robolectric.setupContentProvider(FakeMedia::class.java, MediaStore.AUTHORITY)
    }

    @Test fun api29PlusWritesAPendingRowThenPublishesIt() = runTest {
        val r = GalleryExport.saveJpeg(app, bitmap, "SpaceView_test.jpg", nowMillis = 1_000L)
        assertTrue(r is GalleryExport.Result.Saved)
        val row = media.rows.values.single()
        assertEquals("Pictures/SpaceView", row.getAsString(MediaStore.MediaColumns.RELATIVE_PATH))
        assertEquals("SpaceView_test.jpg", row.getAsString(MediaStore.MediaColumns.DISPLAY_NAME))
        assertEquals("image/jpeg", row.getAsString(MediaStore.MediaColumns.MIME_TYPE))
        assertEquals(0, row.getAsInteger(MediaStore.MediaColumns.IS_PENDING))
        assertEquals(1_000L, row.getAsLong(MediaStore.Images.Media.DATE_TAKEN))
        assertTrue("bytes were written", media.files.values.single().length() > 0)
        assertFalse("no permission on API 29+", GalleryExport.needsPermission(app, 29))
    }

    @Test fun aFailedWriteRemovesTheRowAndReportsFailure() = runTest {
        media.failWrites = true
        val r = GalleryExport.saveJpeg(app, bitmap, "x.jpg")
        assertTrue(r is GalleryExport.Result.Failed)
        assertTrue("the half-written item is deleted", media.rows.isEmpty())
    }

    @Test fun api28NeedsThePermissionThenWritesThePublicFolder() = runTest {
        assertTrue(GalleryExport.needsPermission(app, 28))
        assertEquals(GalleryExport.Result.PermissionNeeded, GalleryExport.saveJpeg(app, bitmap, "a.jpg", sdkInt = 28))
        assertTrue(media.rows.isEmpty())

        shadowOf(app).grantPermissions(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        ShadowEnvironment.setExternalStorageState(Environment.MEDIA_MOUNTED)
        val r = GalleryExport.saveJpeg(app, bitmap, "a.jpg", nowMillis = 5_000L, sdkInt = 28)
        assertTrue(r is GalleryExport.Result.Saved)
        val path = media.rows.values.single().getAsString(MediaStore.MediaColumns.DATA)
        val file = File(path)
        assertTrue(file.isFile && file.length() > 0)
        assertEquals("SpaceView", file.parentFile!!.name)
        assertEquals(5L, media.rows.values.single().getAsLong(MediaStore.MediaColumns.DATE_ADDED))
        // A second save with the same name does not overwrite the first.
        GalleryExport.saveJpeg(app, bitmap, "a.jpg", sdkInt = 28)
        assertTrue(File(file.parentFile, "a (2).jpg").isFile)
    }

    @Test fun fileNamesAreAsciiAndStamped() {
        val utc = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
            assertEquals("SpaceView_History_19700101_000000.jpg", GalleryExport.fileName("History", 0L))
            assertEquals("SpaceView_19700101_000000.jpg", GalleryExport.fileName("मेरा", 0L))
            assertEquals("SpaceView_ab-1_19700101_000000.jpg", GalleryExport.fileName("a b/-1", 0L))
        } finally {
            TimeZone.setDefault(utc)
        }
    }

    @Test fun cardHasThePhotoAndAPanel() {
        val card = PhotoCard.render(bitmap, PhotoCardSpec("Kitchen wall", listOf("Width: 61.2 cm ± 1.3"), listOf("Accuracy: Good."), "17 Dec 2026"))
        assertEquals(PhotoCard.WIDTH, card.width)
        // Photo scaled to the card width (40 × 30 → 1080 × 810), then the text panel.
        assertTrue(card.height > 810)
        val textOnly = PhotoCard.render(null, PhotoCardSpec("T", listOf("1 m ± 2 cm"), emptyList(), "f"))
        assertTrue(textOnly.height in 1..800)
    }
}
