package com.spaceview.app.common

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.res.stringResource
import com.spaceview.app.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.DateFormat
import java.util.Date

/**
 * "Save to Photos" for History rows and Gallery items (PLAN v4): renders a [PhotoCard] (the stored picture, if any,
 * plus the dimensions with their ±, notes and the date) off the main thread and saves it through [GalleryExport].
 * [onMessage] gets the localised outcome ("Saved to Photos", …) for a snackbar.
 *
 * Returns `save(photoFile, transparentBackground, spec, fileNamePrefix)`.
 */
@Composable
fun rememberSaveCardToPhotos(onMessage: (String) -> Unit): (File?, Boolean, PhotoCardSpec, String) -> Unit {
    val scope = rememberCoroutineScope()
    val message by rememberUpdatedState(onMessage)
    val saved = stringResource(R.string.photos_saved)
    val failed = stringResource(R.string.photos_failed)
    val permission = stringResource(R.string.photos_permission)
    val save = rememberSaveToPhotos { result ->
        message(
            when (result) {
                is GalleryExport.Result.Saved -> saved
                GalleryExport.Result.PermissionNeeded -> permission
                is GalleryExport.Result.Failed -> failed
            },
        )
    }
    return { file, transparent, spec, prefix ->
        scope.launch {
            val card = withContext(Dispatchers.Default) {
                runCatching {
                    val photo = PhotoCard.decodeForCard(file)
                    PhotoCard.render(photo, spec, transparent).also { photo?.recycle() }
                }.getOrNull()
            }
            if (card == null) message(failed) else save(card, GalleryExport.fileName(prefix))
        }
    }
}

/** The card footer: "17 Dec 2026, 15:30 · Measured with SpaceView" (localised). */
@Composable
fun photoCardFooter(timeMillis: Long): String =
    stringResource(R.string.photos_card_footer, DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(timeMillis)))
