package com.spaceview.app.common

import android.Manifest
import android.annotation.SuppressLint
import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Save to Photos (PLAN v4): writes a JPEG into the phone's photo library, album `Pictures/SpaceView`, through
 * MediaStore. Android 10+ (API 29) needs no permission; Android 7–9 (API 24–28) need `WRITE_EXTERNAL_STORAGE`
 * (declared with maxSdkVersion 28), which [rememberSaveToPhotos] asks for in context.
 *
 * Usage from a screen (AR photo capture, History, Gallery):
 * ```
 * val saveToPhotos = rememberSaveToPhotos { result -> /* snackbar: Saved / Failed / PermissionNeeded */ }
 * saveToPhotos(bitmap, GalleryExport.fileName("Measure"))
 * ```
 * Or, with the permission already handled, `GalleryExport.saveJpeg(context, bitmap, name)` (suspend, main-safe).
 * The bitmap is only read (never recycled here).
 */
object GalleryExport {
    /** The album, relative to the shared storage root. */
    const val RELATIVE_DIR = "Pictures/SpaceView"
    const val ALBUM = "SpaceView"
    const val MIME = "image/jpeg"
    const val DEFAULT_QUALITY = 92

    sealed interface Result {
        /** Saved; [uri] is the MediaStore item (content://media/…), e.g. for a "View" action. */
        data class Saved(val uri: Uri) : Result

        /** API 24–28 only: the storage permission is not granted (call through [rememberSaveToPhotos] to ask). */
        data object PermissionNeeded : Result

        /** Nothing was saved (storage full or unavailable, encoder failure). Any half-written item was removed. */
        data class Failed(val cause: Throwable?) : Result
    }

    /** True when this phone (API 24–28) still needs the storage permission before a save. */
    fun needsPermission(context: Context, sdkInt: Int = Build.VERSION.SDK_INT): Boolean =
        sdkInt < Build.VERSION_CODES.Q &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED

    /**
     * "SpaceView_<prefix>_20261217_153012.jpg": ASCII only (some gallery apps mangle other characters); [prefix]
     * is reduced to letters, digits and '-' (empty → no prefix part).
     */
    fun fileName(prefix: String = "", nowMillis: Long = System.currentTimeMillis()): String {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.ROOT).format(Date(nowMillis))
        val clean = prefix.filter { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' }.take(32)
        return if (clean.isEmpty()) "SpaceView_$stamp.jpg" else "SpaceView_${clean}_$stamp.jpg"
    }

    /**
     * Encodes [bitmap] as JPEG into `Pictures/SpaceView/[displayName]`. Runs on [Dispatchers.IO]; never throws
     * (except cancellation). [sdkInt] is injectable for tests of the API 24–28 path.
     */
    @SuppressLint("NewApi") // saveScoped runs only when sdkInt >= Q (lint can't follow the injectable sdkInt).
    suspend fun saveJpeg(
        context: Context,
        bitmap: Bitmap,
        displayName: String,
        quality: Int = DEFAULT_QUALITY,
        nowMillis: Long = System.currentTimeMillis(),
        sdkInt: Int = Build.VERSION.SDK_INT,
    ): Result = withContext(Dispatchers.IO) {
        if (needsPermission(context, sdkInt)) return@withContext Result.PermissionNeeded
        try {
            if (sdkInt >= Build.VERSION_CODES.Q) saveScoped(context.contentResolver, bitmap, displayName, quality, nowMillis)
            else saveLegacy(context.contentResolver, bitmap, displayName, quality, nowMillis)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.Failed(e)
        }
    }

    /** API 29+: a pending MediaStore row, the bytes, then published. On any failure the row is deleted. */
    @androidx.annotation.RequiresApi(Build.VERSION_CODES.Q)
    private fun saveScoped(resolver: ContentResolver, bitmap: Bitmap, name: String, quality: Int, now: Long): Result {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, MIME)
            put(MediaStore.MediaColumns.RELATIVE_PATH, RELATIVE_DIR)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
            put(MediaStore.Images.Media.DATE_TAKEN, now)
        }
        val collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val uri = resolver.insert(collection, values) ?: return Result.Failed(IOException("MediaStore insert returned null"))
        try {
            val out = resolver.openOutputStream(uri, "w") ?: throw IOException("No output stream for $uri")
            out.use { if (!bitmap.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(1, 100), it)) throw IOException("JPEG encoding failed") }
            val publish = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
            resolver.update(uri, publish, null, null)
            return Result.Saved(uri)
        } catch (e: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            throw e
        }
    }

    /** API 24–28: the file in the public Pictures/SpaceView folder, then a MediaStore row pointing at it. */
    @Suppress("DEPRECATION")
    private fun saveLegacy(resolver: ContentResolver, bitmap: Bitmap, name: String, quality: Int, now: Long): Result {
        if (Environment.getExternalStorageState() != Environment.MEDIA_MOUNTED) return Result.Failed(IOException("Shared storage not mounted"))
        val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), ALBUM)
        if (!dir.isDirectory && !dir.mkdirs()) return Result.Failed(IOException("Cannot create $dir"))
        val file = uniqueFile(dir, name)
        try {
            FileOutputStream(file).use { out ->
                if (!bitmap.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(1, 100), out)) throw IOException("JPEG encoding failed")
                out.fd.sync()
            }
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DATA, file.absolutePath)
                put(MediaStore.MediaColumns.DISPLAY_NAME, file.name)
                put(MediaStore.MediaColumns.MIME_TYPE, MIME)
                put(MediaStore.MediaColumns.DATE_ADDED, now / 1000)
                put(MediaStore.Images.Media.DATE_TAKEN, now)
            }
            val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: throw IOException("MediaStore insert returned null")
            return Result.Saved(uri)
        } catch (e: Exception) {
            file.delete()
            throw e
        }
    }

    /** name.jpg, else name (2).jpg, … (legacy storage does not rename duplicates by itself). */
    internal fun uniqueFile(dir: File, name: String): File {
        val first = File(dir, name)
        if (!first.exists()) return first
        val base = name.substringBeforeLast('.')
        val ext = name.substringAfterLast('.', "jpg")
        var i = 2
        while (true) {
            val f = File(dir, "$base ($i).$ext")
            if (!f.exists()) return f
            i++
        }
    }
}

/**
 * A "save this bitmap to Photos" action for a screen. On API 24–28 it asks for the storage permission first (only
 * the first time) and saves after a grant; a denial reports [GalleryExport.Result.PermissionNeeded]. [onResult] runs
 * on the main thread. The pending bitmap is held in memory only while the permission dialog is up.
 */
@Composable
fun rememberSaveToPhotos(onResult: (GalleryExport.Result) -> Unit): (Bitmap, String) -> Unit {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val callback by rememberUpdatedState(onResult)
    var pending by remember { mutableStateOf<Pair<Bitmap, String>?>(null) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val job = pending
        pending = null
        if (job != null) {
            if (granted) scope.launch { callback(GalleryExport.saveJpeg(context, job.first, job.second)) }
            else callback(GalleryExport.Result.PermissionNeeded)
        }
    }
    return remember(context, scope, launcher) {
        { bitmap, name ->
            if (GalleryExport.needsPermission(context)) {
                pending = bitmap to name
                launcher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            } else {
                scope.launch { callback(GalleryExport.saveJpeg(context, bitmap, name)) }
            }
        }
    }
}
