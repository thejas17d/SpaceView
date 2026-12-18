package com.spaceview.app.lite

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.spaceview.app.R
import com.spaceview.app.gallery.GalleryFormatter
import com.spaceview.app.pro.ProFeature
import com.spaceview.data.gallery.Dimension
import com.spaceview.data.gallery.ObjectKind
import com.spaceview.data.gallery.ScanDraft
import com.spaceview.engine.DeviceTier
import com.spaceview.engine.Quality
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/**
 * Manual entry (PLAN v4 Lite): W × H × D typed by the user, saved to the Gallery as **typed** values (no ±, shown as
 * "typed by you", never as measured). No photo; the model is a plain true-size box.
 */
object ManualEntry {
    /** The kinds offered (legacy FURNITURE is not). */
    val KINDS = listOf(ObjectKind.FRAME, ObjectKind.TV, ObjectKind.APPLIANCE, ObjectKind.BOX, ObjectKind.OTHER)

    /** The draft for typed sides (metres, each already validated by GalleryFormatter.parseLength). */
    fun draft(kind: ObjectKind, widthM: Double, heightM: Double, depthM: Double, label: String?): ScanDraft = ScanDraft(
        kind = kind,
        width = Dimension.typed(widthM),
        height = Dimension.typed(heightM),
        depth = Dimension.typed(depthM),
        // No measured side: the badge is never shown for an all-typed item ("Typed by you" instead).
        quality = Quality.ROUGH,
        calibrated = false,
        deviceTier = DeviceTier.NO_DEPTH,
        frontJpeg = null,
        label = label?.trim()?.takeIf { it.isNotEmpty() },
        arcoreVersion = null,
        captureMethod = null,
    )
}

/**
 * @param save stores the draft and returns its id (GalleryRepository.save).
 * @param canSave the Free gallery cap (GallerySaveGate).
 */
class ManualEntryViewModel(
    private val save: suspend (ScanDraft) -> Long,
    private val canSave: suspend () -> Boolean,
) : ViewModel() {
    sealed interface Outcome {
        data class Saved(val id: Long) : Outcome
        data object Full : Outcome
        data object Failed : Outcome
    }

    var busy by mutableStateOf(false)
        private set
    var outcome by mutableStateOf<Outcome?>(null)

    fun submit(draft: ScanDraft) {
        if (busy) return
        busy = true
        viewModelScope.launch {
            outcome = try {
                if (!canSave()) Outcome.Full else Outcome.Saved(save(draft))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Outcome.Failed
            } finally {
                busy = false
            }
        }
    }
}

@Composable
fun ManualEntryScreen(
    viewModel: ManualEntryViewModel,
    onBack: () -> Unit,
    onSaved: (Long) -> Unit,
    onOpenPaywall: (ProFeature) -> Unit,
) {
    var kind by rememberSaveable { mutableStateOf(ObjectKind.BOX) }
    var unit by rememberSaveable { mutableStateOf(GalleryFormatter.EditUnit.CM) }
    var w by rememberSaveable { mutableStateOf("") }
    var h by rememberSaveable { mutableStateOf("") }
    var d by rememberSaveable { mutableStateOf("") }
    var label by rememberSaveable { mutableStateOf("") }
    val values = listOf(w, h, d).map { GalleryFormatter.parseLength(it, unit) }
    val outcome = viewModel.outcome
    if (outcome is ManualEntryViewModel.Outcome.Saved) {
        androidx.compose.runtime.LaunchedEffect(outcome) { viewModel.outcome = null; onSaved(outcome.id) }
    } else if (outcome == ManualEntryViewModel.Outcome.Full) {
        androidx.compose.runtime.LaunchedEffect(outcome) { viewModel.outcome = null; onOpenPaywall(ProFeature.GALLERY_UNLIMITED) }
    }

    LiteScaffold(R.string.lite_manual_title, onBack) {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(stringResource(R.string.lite_manual_intro), style = MaterialTheme.typography.bodyLarge)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (k in ManualEntry.KINDS) FilterChip(kind == k, { kind = k }, label = { Text(stringResource(kindLabel(k))) })
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (u in GalleryFormatter.EditUnit.entries) FilterChip(unit == u, { unit = u }, label = { Text(u.symbol) })
            }
            val fields = listOf(R.string.gallery_width to w, R.string.gallery_height to h, R.string.gallery_depth to d)
            fields.forEachIndexed { i, (res, text) ->
                OutlinedTextField(
                    value = text,
                    onValueChange = { v -> val t = v.take(12); when (i) { 0 -> w = t; 1 -> h = t; else -> d = t } },
                    label = { Text(stringResource(res) + " (" + unit.symbol + ")") },
                    singleLine = true,
                    isError = text.isNotBlank() && values[i] == null,
                    supportingText = if (text.isNotBlank() && values[i] == null) ({ Text(stringResource(R.string.gallery_edit_invalid)) }) else null,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal, imeAction = ImeAction.Next),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            OutlinedTextField(
                value = label,
                onValueChange = { label = it.take(com.spaceview.data.gallery.GalleryRepository.MAX_LABEL) },
                label = { Text(stringResource(R.string.gallery_rename_hint)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Text(stringResource(R.string.lite_manual_note), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (outcome == ManualEntryViewModel.Outcome.Failed) Text(stringResource(R.string.gallery_error_save), color = MaterialTheme.colorScheme.error)
            PrimaryButton(
                stringResource(R.string.lite_manual_save),
                enabled = values.all { it != null } && !viewModel.busy,
                onClick = {
                    val (a, b, c) = values
                    if (a != null && b != null && c != null) viewModel.submit(ManualEntry.draft(kind, a, b, c, label))
                },
            )
        }
    }
}

internal fun kindLabel(k: ObjectKind): Int = when (k) {
    ObjectKind.FRAME -> R.string.gallery_kind_frame
    ObjectKind.TV -> R.string.gallery_kind_tv
    ObjectKind.APPLIANCE -> R.string.gallery_kind_appliance
    ObjectKind.BOX -> R.string.gallery_kind_box
    else -> R.string.gallery_kind_other
}
