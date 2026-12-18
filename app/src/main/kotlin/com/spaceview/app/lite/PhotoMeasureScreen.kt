package com.spaceview.app.lite

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewmodel.compose.viewModel
import com.spaceview.app.R
import com.spaceview.app.appContainer
import com.spaceview.app.common.GalleryExport
import com.spaceview.app.common.PhotoCard
import com.spaceview.app.common.PhotoCardSpec
import com.spaceview.app.common.rememberSaveToPhotos
import com.spaceview.app.gallery.GalleryFormatter
import com.spaceview.app.gallery.GalleryShare
import com.spaceview.app.ui.theme.SpaceViewTheme
import com.spaceview.engine.MeasureContext
import com.spaceview.engine.UnitPreference
import com.spaceview.engine.Units
import com.spaceview.engine.Vec2
import com.spaceview.engine.lite.PhotoMeasure
import com.spaceview.engine.lite.ReferenceRect
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.DateFormat
import java.util.Date
import kotlin.math.min

enum class ReferenceKind { CARD, A4, CUSTOM }

/** One tapped point in photo pixels; [refined] = placed or adjusted with the magnifier (smaller tap σ). */
class PhotoPoint(val x: Float, val y: Float, val refined: Boolean)

/** Holds the working photo (memory only) and the points across rotation. */
class PhotoMeasureViewModel : ViewModel() {
    var photo by mutableStateOf<Bitmap?>(null)
    var loading by mutableStateOf(false)
    var failed by mutableStateOf(false)
    val points = mutableStateListOf<PhotoPoint>()

    /** The old bitmap is left to the GC (recycling it could race a frame still drawing it). */
    fun replacePhoto(b: Bitmap?) {
        photo = b
        failed = b == null
        points.clear()
    }

    companion object {
        const val MAX_SEGMENTS = 2
        const val MAX_POINTS = 4 + 2 * MAX_SEGMENTS
    }
}

/** The camera writes here (cache/lite/, shared through the FileProvider only for the capture). */
private fun captureFile(context: Context): File = File(File(context.cacheDir, "lite").apply { mkdirs() }, "photo.jpg")

/**
 * Photo measure with a reference (PLAN v4 Lite). Pick the reference, take or choose a photo, tap the reference's 4
 * corners, then 2 points per length (up to 2 lengths). Planar objects only, which the screen says.
 */
@Composable
fun PhotoMeasureScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val vm: PhotoMeasureViewModel = viewModel()
    val scope = rememberCoroutineScope()
    val units by context.appContainer.appSettings.unitPreference.collectAsState(initial = UnitPreference.AUTO)
    var refKind by rememberSaveable { mutableStateOf(ReferenceKind.CARD) }
    var customA by rememberSaveable { mutableStateOf("") }
    var customB by rememberSaveable { mutableStateOf("") }
    var customUnit by rememberSaveable { mutableStateOf(GalleryFormatter.EditUnit.CM) }
    val reference: ReferenceRect? = when (refKind) {
        ReferenceKind.CARD -> ReferenceRect.CARD
        ReferenceKind.A4 -> ReferenceRect.A4
        ReferenceKind.CUSTOM -> {
            val a = GalleryFormatter.parseLength(customA, customUnit); val b = GalleryFormatter.parseLength(customB, customUnit)
            if (a != null && b != null) ReferenceRect.typed(a, b) else null
        }
    }
    val snackbar = remember { SnackbarHostState() }

    fun load(uri: Uri) {
        vm.loading = true
        scope.launch {
            val b = withContext(Dispatchers.IO) { LitePhotos.load(context, uri) }
            vm.replacePhoto(b)
            vm.loading = false
        }
    }
    val takePicture = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
        if (ok) load(Uri.fromFile(captureFile(context)))
    }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri -> if (uri != null) load(uri) }
    val cameraPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) launchCamera(context) { takePicture.launch(it) }
    }

    LiteScaffold(R.string.lite_photo_title, onBack) {
        val photo = vm.photo
        when {
            vm.loading -> Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            photo == null -> Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(R.string.lite_photo_intro), style = MaterialTheme.typography.bodyLarge)
                Text(stringResource(R.string.lite_photo_reference), style = MaterialTheme.typography.titleMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(refKind == ReferenceKind.CARD, { refKind = ReferenceKind.CARD }, label = { Text(stringResource(R.string.lite_ref_card)) })
                    FilterChip(refKind == ReferenceKind.A4, { refKind = ReferenceKind.A4 }, label = { Text(stringResource(R.string.lite_ref_a4)) })
                    FilterChip(refKind == ReferenceKind.CUSTOM, { refKind = ReferenceKind.CUSTOM }, label = { Text(stringResource(R.string.lite_ref_custom)) })
                }
                if (refKind == ReferenceKind.CUSTOM) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        for (u in GalleryFormatter.EditUnit.entries) FilterChip(customUnit == u, { customUnit = u }, label = { Text(u.symbol) })
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(customA, { customA = it.take(12) }, Modifier.weight(1f), singleLine = true,
                            label = { Text(stringResource(R.string.gallery_width)) }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal))
                        OutlinedTextField(customB, { customB = it.take(12) }, Modifier.weight(1f), singleLine = true,
                            label = { Text(stringResource(R.string.gallery_height)) }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal))
                    }
                    Text(stringResource(R.string.lite_ref_custom_hint), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Text(stringResource(R.string.lite_photo_tips), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (vm.failed) Text(stringResource(R.string.lite_photo_load_failed), color = MaterialTheme.colorScheme.error)
                PrimaryButton(stringResource(R.string.lite_photo_take), enabled = reference != null, onClick = {
                    if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                        launchCamera(context) { takePicture.launch(it) }
                    } else {
                        // The app declares CAMERA, so the system camera intent needs it granted too.
                        cameraPermission.launch(Manifest.permission.CAMERA)
                    }
                })
                OutlinedButton(
                    onClick = { pick.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) },
                    enabled = reference != null,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                ) { Text(stringResource(R.string.lite_photo_choose)) }
            }
            reference == null -> Text(stringResource(R.string.lite_ref_custom_hint))
            else -> MeasuringPhoto(vm, photo, reference, refKind, units, snackbar)
        }
        SnackbarHost(snackbar)
    }
}

private fun launchCamera(context: Context, launch: (Uri) -> Unit) {
    val file = captureFile(context)
    val uri = runCatching { FileProvider.getUriForFile(context, GalleryShare.authority(context), file) }.getOrNull() ?: return
    runCatching { launch(uri) }
}

@Composable
private fun androidx.compose.foundation.layout.ColumnScope.MeasuringPhoto(
    vm: PhotoMeasureViewModel,
    photo: Bitmap,
    reference: ReferenceRect,
    refKind: ReferenceKind,
    units: UnitPreference,
    snackbar: SnackbarHostState,
) {
    val image: ImageBitmap = remember(photo) { photo.asImageBitmap() }
    var boxSize by remember { mutableStateOf(IntSize.Zero) }
    var dragging by remember { mutableIntStateOf(-1) }
    var finger by remember { mutableStateOf(Offset.Zero) }
    val scale = if (boxSize.width == 0) 1f else min(boxSize.width.toFloat() / photo.width, boxSize.height.toFloat() / photo.height)
    val ox = (boxSize.width - photo.width * scale) / 2
    val oy = (boxSize.height - photo.height * scale) / 2
    val points = vm.points
    val handleRadius = with(androidx.compose.ui.platform.LocalDensity.current) { 28.dp.toPx() }
    val slop = LocalViewConfiguration.current.touchSlop

    val step = points.size
    Text(
        when {
            step < 4 -> stringResource(R.string.lite_photo_tap_corners, (step + 1).toString())
            step < PhotoMeasureViewModel.MAX_POINTS -> stringResource(R.string.lite_photo_tap_object, ((step - 4) / 2 + 1).toString())
            else -> stringResource(R.string.lite_photo_drag_hint)
        },
        style = MaterialTheme.typography.bodyMedium,
    )
    val signal = SpaceViewTheme.colors.signal
    Box(
        Modifier.fillMaxWidth().weight(1f).onSizeChanged { boxSize = it }
            .pointerInput(photo, boxSize) {
                awaitEachGesture {
                    val down = awaitFirstDown()
                    val hit = points.indices.minByOrNull { i ->
                        val p = points[i]; (Offset(ox + p.x * scale, oy + p.y * scale) - down.position).getDistance()
                    }?.takeIf { i -> (Offset(ox + points[i].x * scale, oy + points[i].y * scale) - down.position).getDistance() <= handleRadius }
                    var moved = false
                    var pos = down.position
                    while (true) {
                        val ev = awaitPointerEvent()
                        val ch = ev.changes.firstOrNull { it.id == down.id } ?: break
                        pos = ch.position
                        if ((pos - down.position).getDistance() > slop) moved = true
                        if (hit != null && moved) {
                            ch.consume()
                            dragging = hit; finger = pos
                            val px = ((pos.x - ox) / scale).coerceIn(0f, photo.width - 1f)
                            val py = ((pos.y - oy) / scale).coerceIn(0f, photo.height - 1f)
                            points[hit] = PhotoPoint(px, py, refined = true)
                        }
                        if (!ch.pressed) break
                    }
                    dragging = -1
                    if (!moved && hit == null && points.size < PhotoMeasureViewModel.MAX_POINTS) {
                        val px = (pos.x - ox) / scale; val py = (pos.y - oy) / scale
                        if (px in 0f..photo.width.toFloat() && py in 0f..photo.height.toFloat()) points.add(PhotoPoint(px, py, refined = false))
                    }
                }
            },
    ) {
        Image(image, contentDescription = null, contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize())
        Canvas(Modifier.fillMaxSize()) {
            fun s(p: PhotoPoint) = Offset(ox + p.x * scale, oy + p.y * scale)
            val refColour = Color(0xFF3FA9F5)
            for (i in 0 until min(4, points.size)) {
                if (i > 0) drawLine(refColour, s(points[i - 1]), s(points[i]), 2.dp.toPx())
                if (i == 3) drawLine(refColour, s(points[3]), s(points[0]), 2.dp.toPx())
            }
            var i = 4
            while (i + 1 < points.size) { drawLine(Color.Black.copy(alpha = 0.6f), s(points[i]), s(points[i + 1]), 5.dp.toPx()); drawLine(signal, s(points[i]), s(points[i + 1]), 2.5.dp.toPx()); i += 2 }
            points.forEachIndexed { idx, p ->
                val c = if (idx < 4) refColour else signal
                drawCircle(Color.Black.copy(alpha = 0.6f), 7.dp.toPx(), s(p), style = Stroke(4.dp.toPx()))
                drawCircle(c, 7.dp.toPx(), s(p), style = Stroke(2.dp.toPx()))
            }
            // Magnifier while dragging: 3× the on-screen size, in the corner away from the finger.
            if (dragging in points.indices) {
                val p = points[dragging]
                val r = 56.dp.toPx(); val zoom = 3f
                val centre = Offset(if (finger.x < size.width / 2) size.width - r - 8.dp.toPx() else r + 8.dp.toPx(), r + 8.dp.toPx())
                val srcHalf = r / (scale * zoom)
                val src = IntOffset((p.x - srcHalf).toInt(), (p.y - srcHalf).toInt())
                val circle = androidx.compose.ui.graphics.Path().apply { addOval(androidx.compose.ui.geometry.Rect(centre, r)) }
                clipPath(circle) {
                    drawRect(Color.Black, centre - Offset(r, r), Size(2 * r, 2 * r))
                    drawImage(image, srcOffset = src, srcSize = IntSize((2 * srcHalf).toInt().coerceAtLeast(1), (2 * srcHalf).toInt().coerceAtLeast(1)),
                        dstOffset = IntOffset((centre.x - r).toInt(), (centre.y - r).toInt()), dstSize = IntSize((2 * r).toInt(), (2 * r).toInt()))
                }
                drawCircle(Color.White, r, centre, style = Stroke(2.dp.toPx()))
                drawLine(signal, centre - Offset(10.dp.toPx(), 0f), centre + Offset(10.dp.toPx(), 0f), 1.5.dp.toPx())
                drawLine(signal, centre - Offset(0f, 10.dp.toPx()), centre + Offset(0f, 10.dp.toPx()), 1.5.dp.toPx())
            }
        }
    }

    // Results.
    val results = remember(points.toList(), reference, scale) { computeResults(points, reference, scale, photo.width, photo.height) }
    val labels = results.map { r -> r.value?.let { Units.formatForContext(it, MeasureContext.OBJECT, units).primary.text } }
    results.forEachIndexed { i, r ->
        Text(
            if (labels[i] != null) stringResource(R.string.lite_photo_length, (i + 1).toString(), labels[i]!!)
            else stringResource(
                when (r.refusal) {
                    PhotoMeasure.Refusal.TOO_UNCERTAIN -> R.string.lite_photo_refuse_uncertain
                    PhotoMeasure.Refusal.TOO_SHORT -> R.string.lite_photo_refuse_short
                    PhotoMeasure.Refusal.AMBIGUOUS_ORIENTATION -> R.string.lite_photo_refuse_ambiguous
                    else -> R.string.lite_photo_refuse_reference
                },
            ),
            style = MaterialTheme.typography.titleMedium,
            fontWeight = if (labels[i] != null) FontWeight.SemiBold else null,
        )
    }
    Text(stringResource(R.string.lite_photo_plane_only), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

    val savedText = stringResource(R.string.photos_saved)
    val failedText = stringResource(R.string.photos_failed)
    val permText = stringResource(R.string.photos_permission)
    val scope = rememberCoroutineScope()
    val save = rememberSaveToPhotos { result ->
        scope.launch {
            snackbar.showSnackbar(
                when (result) {
                    is GalleryExport.Result.Saved -> savedText
                    GalleryExport.Result.PermissionNeeded -> permText
                    is GalleryExport.Result.Failed -> failedText
                },
            )
        }
    }
    val title = stringResource(R.string.lite_photo_title)
    val refName = stringResource(
        when (refKind) { ReferenceKind.CARD -> R.string.lite_ref_card; ReferenceKind.A4 -> R.string.lite_ref_a4; ReferenceKind.CUSTOM -> R.string.lite_ref_custom },
    )
    val refNote = stringResource(R.string.lite_photo_card_reference, refName)
    val planeNote = stringResource(R.string.lite_photo_plane_only)
    val lengthLabels = labels.mapIndexed { i, l -> l?.let { stringResource(R.string.lite_photo_length, (i + 1).toString(), it) } }
    val footer = stringResource(R.string.photos_card_footer, DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date()))
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        TextButton(onClick = { if (points.isNotEmpty()) points.removeAt(points.lastIndex) }, enabled = points.isNotEmpty(), modifier = Modifier.heightIn(min = 48.dp)) {
            Text(stringResource(R.string.lite_undo))
        }
        TextButton(onClick = { vm.replacePhoto(null); vm.failed = false }, modifier = Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.lite_new_photo)) }
        val measured = lengthLabels.filterNotNull()
        OutlinedButton(
            enabled = measured.isNotEmpty(),
            onClick = {
                scope.launch {
                    val card = withContext(Dispatchers.Default) {
                        val ref = points.take(4).map { floatArrayOf(it.x, it.y) }
                        val segs = mutableListOf<Pair<FloatArray, FloatArray>>()
                        val segLabels = mutableListOf<String>()
                        var i = 4
                        while (i + 1 < points.size) {
                            val l = labels.getOrNull((i - 4) / 2)
                            if (l != null) { segs += floatArrayOf(points[i].x, points[i].y) to floatArrayOf(points[i + 1].x, points[i + 1].y); segLabels += l }
                            i += 2
                        }
                        val annotated = LitePhotos.annotate(photo, ref, segs, segLabels)
                        PhotoCard.render(annotated, PhotoCardSpec(title, measured, listOf(refNote, planeNote), footer)).also { annotated.recycle() }
                    }
                    save(card, GalleryExport.fileName("Photo"))
                }
            },
            modifier = Modifier.heightIn(min = 48.dp),
        ) { Text(stringResource(R.string.photos_save)) }
    }
}

/** One result per complete pair of object points. Tap σ from the fit scale; a magnifier-refined point gets 3×. */
internal fun computeResults(points: List<PhotoPoint>, reference: ReferenceRect, fitScale: Float, photoWidth: Int, photoHeight: Int): List<PhotoMeasure.Result> {
    if (points.size < 6) return emptyList()
    val corners = points.take(4).map { Vec2(it.x.toDouble(), it.y.toDouble()) }
    fun sigma(p: PhotoPoint) = PhotoMeasure.tapSigmaPx(fitScale.toDouble() * if (p.refined) 3.0 else 1.0)
    val out = mutableListOf<PhotoMeasure.Result>()
    var i = 4
    while (i + 1 < points.size) {
        val a = points[i]; val b = points[i + 1]
        val sig = DoubleArray(6) { k -> sigma(if (k < 4) points[k] else if (k == 4) a else b) }
        out += PhotoMeasure.length(corners, reference, Vec2(a.x.toDouble(), a.y.toDouble()), Vec2(b.x.toDouble(), b.y.toDouble()), photoWidth, photoHeight, sig.max(), sig)
        i += 2
    }
    return out
}
