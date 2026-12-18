package com.spaceview.app.history

import androidx.compose.runtime.rememberCoroutineScope
import com.spaceview.app.common.PhotoCardSpec
import com.spaceview.app.common.labelRes
import com.spaceview.app.common.photoCardFooter
import com.spaceview.app.common.rememberSaveCardToPhotos
import com.spaceview.app.common.spokenText
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.ui.platform.LocalContext
import com.spaceview.app.ads.BannerAd
import com.spaceview.app.ads.AdsManager
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.spaceview.app.R
import com.spaceview.app.common.AccuracyBadge
import com.spaceview.app.common.InstrumentCard
import com.spaceview.app.measure.MeasureFormatter
import com.spaceview.app.settings.SettingsRepository
import com.spaceview.app.ui.theme.SpaceViewTheme
import com.spaceview.data.history.MeasurementKind
import com.spaceview.data.history.MeasurementRepository
import com.spaceview.data.history.SavedMeasurement
import com.spaceview.engine.UnitPreference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date

/** One formatted history row (formatting is done in the ViewModel, off the composition path). */
data class HistoryRow(
    val id: Long,
    val kind: MeasurementKind,
    val label: String?,
    val valueText: String,
    val areaText: String?,
    val item: SavedMeasurement,
)

/**
 * @property undoableId the row just deleted, still restorable with Undo (null = none). Only one at a time.
 * @property deleteFailed a delete could not be written (the row is back); shown once, then [HistoryViewModel.messageShown].
 */
data class HistoryUiState(
    val rows: List<HistoryRow> = emptyList(),
    val loaded: Boolean = false,
    val undoableId: Long? = null,
    val deleteFailed: Boolean = false,
)

/**
 * History list state. Delete is undoable (RC2 shell audit item 8): the row disappears at once but is only removed
 * from the database when the Undo snackbar ends without Undo ([commit]), when another row is deleted, or when the
 * screen goes away ([onCleared]). A failed delete brings the row back and says so.
 *
 * The commits run on [commitScope], which outlives the view model, so leaving History right after a delete still
 * deletes. (Process death inside the Undo window keeps the row: the safe direction.)
 */
class HistoryViewModel internal constructor(
    historyFlow: Flow<List<SavedMeasurement>>,
    unitsFlow: Flow<UnitPreference>,
    private val deleteRow: suspend (Long) -> Boolean,
    private val commitScope: CoroutineScope,
) : ViewModel() {
    constructor(history: MeasurementRepository, appSettings: SettingsRepository) : this(
        historyFlow = history.observeHistory(),
        unitsFlow = appSettings.unitPreference,
        deleteRow = { id -> history.delete(id) },
        commitScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
    )

    /** Rows hidden from the list: awaiting Undo, being deleted, or deleted (until Room's next emission drops them). */
    private val hidden = MutableStateFlow<Set<Long>>(emptySet())
    private val undoable = MutableStateFlow<Long?>(null)
    private val deleteFailed = MutableStateFlow(false)

    val state: StateFlow<HistoryUiState> = combine(
        historyFlow,
        unitsFlow,
        hidden,
        undoable,
        deleteFailed,
    ) { items, units, hiddenIds, undoId, failed ->
        HistoryUiState(items.filterNot { it.id in hiddenIds }.map { toRow(it, units) }, loaded = true, undoableId = undoId, deleteFailed = failed)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), HistoryUiState())

    /** Hides row [id] and offers Undo. A row still awaiting Undo is deleted for real now (one Undo at a time). */
    fun delete(id: Long) {
        undoable.value?.takeIf { it != id }?.let { commitNow(it) }
        hidden.update { it + id }
        undoable.value = id
    }

    /** Undo: row [id] comes back untouched. Ignored once it has been committed. */
    fun undo(id: Long) {
        if (undoable.value != id) return
        undoable.value = null
        hidden.update { it - id }
    }

    /** The Undo snackbar for [id] ended without Undo: delete it from the database. */
    fun commit(id: Long) {
        if (undoable.value != id) return
        undoable.value = null
        commitNow(id)
    }

    /** The "couldn't delete" message has been shown. */
    fun messageShown() {
        deleteFailed.value = false
    }

    /** Deletes whatever still awaits Undo (the screen is going away). Also what [onCleared] does. */
    internal fun commitPending() {
        undoable.value?.let { commit(it) }
    }

    private fun commitNow(id: Long) {
        commitScope.launch {
            // On success the id stays hidden: Room's next emission no longer has the row, so it never flashes back.
            if (!deleteRow(id)) {
                hidden.update { it - id }
                deleteFailed.value = true
            }
        }
    }

    override fun onCleared() {
        commitPending()
        super.onCleared()
    }

    companion object {
        /** Re-formats the stored SI values with the current unit setting (pure; unit-tested). */
        fun toRow(m: SavedMeasurement, units: UnitPreference): HistoryRow {
            val primary = MeasureFormatter.length(m.primary, m.context, units)
            val secondary = m.secondary
            val value = if (m.kind == MeasurementKind.RECTANGLE && secondary != null) {
                val h = MeasureFormatter.length(secondary, m.context, units)
                "${primary.primary.text} × ${h.primary.text}"
            } else {
                primary.text
            }
            val area = m.area?.let { MeasureFormatter.area(it, m.context, units) }
            return HistoryRow(m.id, m.kind, m.label, value, area, m)
        }
    }
}

/** History list (S13): newest first, each row with its ± and accuracy badge. Delete offers Undo. */
@Composable
fun HistoryScreen(viewModel: HistoryViewModel, onBack: () -> Unit) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    val deletedText = stringResource(R.string.history_deleted)
    val undoText = stringResource(R.string.history_undo)
    val failedText = stringResource(R.string.history_delete_failed)
    val scope = rememberCoroutineScope()
    // One Undo at a time: a new delete replaces the snackbar (the view model has already committed the earlier row).
    // Leaving the screen cancels this; the view model then commits in onCleared.
    LaunchedEffect(state.undoableId) {
        val id = state.undoableId ?: return@LaunchedEffect
        val result = snackbar.showSnackbar(deletedText, actionLabel = undoText, duration = SnackbarDuration.Long)
        if (result == SnackbarResult.ActionPerformed) viewModel.undo(id) else viewModel.commit(id)
    }
    LaunchedEffect(state.deleteFailed) {
        if (state.deleteFailed) {
            snackbar.showSnackbar(failedText)
            viewModel.messageShown()
        }
    }
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(Modifier.windowInsetsPadding(WindowInsets.safeDrawing)) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = onBack, modifier = Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.common_back)) }
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.history_title), style = MaterialTheme.typography.titleLarge, modifier = Modifier.semantics { heading() })
            }
            if (state.loaded && state.rows.isEmpty()) {
                Box(Modifier.weight(1f).fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
                    Text(stringResource(R.string.history_empty), style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                // Also here, so deleting the last row still offers Undo.
                SnackbarHost(snackbar, Modifier.padding(horizontal = 8.dp))
            } else {
                LazyColumn(
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(state.rows, key = { it.id }) { row ->
                        HistoryItem(row, onDelete = { viewModel.delete(row.id) }, onMessage = { msg -> scope.launch { snackbar.showSnackbar(msg) } })
                    }
                }
                // Between the list and the banner: a snackbar never covers the ad (AdMob placement policy).
                SnackbarHost(snackbar, Modifier.padding(horizontal = 8.dp))
                // Fixed bottom slot outside the lazy list: one AdView for the whole screen, never
                // recycled (and re-requested) by scrolling. 16 dp top padding keeps it at least
                // 16 dp from any row's Delete button, wherever the list is scrolled.
                BannerAd(
                    adsManager = AdsManager.get(LocalContext.current),
                    modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 8.dp),
                    anchored = true,
                )
            }
        }
    }
}

@Composable
private fun HistoryItem(row: HistoryRow, onDelete: () -> Unit, onMessage: (String) -> Unit) {
    val deleteLabel = stringResource(R.string.history_delete)
    val kind = stringResource(
        when (row.kind) {
            MeasurementKind.DISTANCE -> R.string.history_kind_distance
            MeasurementKind.HEIGHT -> R.string.history_kind_height
            MeasurementKind.RECTANGLE -> R.string.history_kind_rectangle
        },
    )
    // TalkBack names the row a Delete button acts on ("Delete Kitchen wall, 2.41 metres"), not just "Delete".
    val deleteRowLabel = stringResource(R.string.history_delete_row, row.label ?: kind, spokenText(row.valueText))
    InstrumentCard(
        modifier = Modifier.semantics {
            customActions = listOf(CustomAccessibilityAction(deleteLabel) { onDelete(); true })
        },
    ) {
        Row(Modifier.padding(start = 16.dp, top = 12.dp, bottom = 12.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    (row.label ?: kind) + "  ·  " + DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(row.item.timestampMillis)),
                    style = SpaceViewTheme.typography.caption,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                val valueSpoken = spokenText(row.valueText)
                Text(row.valueText, style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { contentDescription = valueSpoken })
                row.areaText?.let {
                    val areaSpoken = spokenText(it)
                    Text(it, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.semantics { contentDescription = areaSpoken })
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    AccuracyBadge(row.item.quality)
                    if (row.item.calibrated) {
                        Spacer(Modifier.width(12.dp))
                        Text(stringResource(R.string.history_calibrated), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            Column(horizontalAlignment = Alignment.End) {
                // PLAN v4 Save to Photos: a card with the value and its ±, the badge and the date.
                val saveCard = rememberSaveCardToPhotos(onMessage)
                val notes = listOfNotNull(
                    stringResource(R.string.photos_card_accuracy, stringResource(row.item.quality.labelRes())),
                    if (row.item.calibrated) stringResource(R.string.history_calibrated) else null,
                )
                val spec = PhotoCardSpec(row.label ?: kind, listOfNotNull(row.valueText, row.areaText), notes, photoCardFooter(row.item.timestampMillis))
                val saveLabel = stringResource(R.string.photos_save)
                TextButton(
                    onClick = { saveCard(null, false, spec, "History") },
                    modifier = Modifier.heightIn(min = 48.dp).semantics { contentDescription = "$saveLabel, ${row.label ?: kind}" },
                ) { Text(saveLabel) }
                TextButton(
                    onClick = onDelete,
                    modifier = Modifier.heightIn(min = 48.dp).semantics { contentDescription = deleteRowLabel },
                ) { Text(deleteLabel) }
            }
        }
    }
}
