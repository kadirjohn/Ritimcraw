package com.ritim.ritimcraw.ui.timeline

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.ritim.ritimcraw.R
import com.ritim.ritimcraw.data.text.CueStyle
import com.ritim.ritimcraw.data.text.StyledCue

/**
 * The caption EDIT SHEET (F4-1, brif item 1): one clip's whole cue list
 * — add / edit text / edit timing / simple style / remove — in one
 * ModalBottomSheet (the AudioSettingsSheet pattern: titleSmall title,
 * one scrollable column, one 48dp+ target per action).
 *
 * THE SESSION MODEL (the sheet's own KDoc rule): the sheet holds a
 * WORKING LIST seeded from [initialCues]; every field edit rewrites one
 * working cue through the PURE rules ([CaptionSheetState] — the JVM-
 * tested functions); Save hands the surviving list to [onSave] as ONE
 * SetClipCues transaction (one undo step for the whole session, the
 * brief's "birkaç değişiklik = bir undo" convention); Cancel discards.
 * A cue whose text the author EMPTIES survives until Save, where the
 * commit rule removes it (the delete gesture, honored by construction).
 *
 * STYLE (v1's honest scope): size ladder, three bands, two colors, four
 * background strengths — FilterChip rows, no preset/template anywhere
 * (the mission's "şablon yok v1" rule). Every chip carries a semantics
 * label; the sheet's targets are >=48dp.
 *
 * @param initialCues the clip's CURRENT cue list (null = none yet).
 * @param addAtSec where the Add button seeds a new cue (the playhead's
 *   second — the caller computes it through the plan's own frame rule).
 * @param onImportSrt the SRT/VTT import entry: the SAF picker's result
 *   (the file's text) is read by the CALLER (the screen owns the
 *   ContentResolver); the sheet only reports the button tap and closes
 *   — the imported cues land through the screen's own apply, and the
 *   sheet reopens with the merged list (the screen's reopen pattern).
 * @param onSave the COMMIT: the surviving styled cue list (null = the
 *   session emptied the track — the screen stores null, the no-cues
 *   state, never an empty list).
 * @param onDismiss Cancel / outside tap: nothing further happens.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CaptionSheet(
    initialCues: List<StyledCue>?,
    addAtSec: Double,
    onImportSrt: () -> Unit,
    onSave: (List<StyledCue>?) -> Unit,
    onDismiss: () -> Unit,
) {
    // The working list (the session model): seeded once at open; every
    // edit rewrites one element through the pure rules. NOT keyed on
    // initialCues — the sheet's own saves are the only writer.
    var working by remember { mutableStateOf(initialCues ?: emptyList()) }
    // The last action's honest hint (a refused timing edit), cleared on
    // the next action.
    var hintRes by rememberSaveable { mutableStateOf<Int?>(null) }

    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState()),
        ) {
            Text(
                stringResource(R.string.timeline_captions_edit),
                style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            )
            // The add + import row: two actions, both 48dp+.
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                TextButton(
                    onClick = {
                        working = working +
                            CaptionSheetState.newCueAt(addAtSec)
                        hintRes = null
                    },
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Text(stringResource(R.string.timeline_captions_add))
                }
                TextButton(
                    onClick = onImportSrt,
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Text(stringResource(R.string.timeline_captions_import))
                }
            }
            hintRes?.let { res ->
                Text(
                    stringResource(res),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp),
                )
            }
            if (working.isEmpty()) {
                Text(
                    stringResource(R.string.timeline_captions_none),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                )
            }
            working.forEachIndexed { index, cue ->
                CueEditorCard(
                    cue = cue,
                    onText = { text ->
                        // The refused edit keeps the field: the pure rule's
                        // null is the sheet's honest hint, never a silent
                        // revert (the field the author sees stays theirs).
                        val next = CaptionSheetState.withText(working[index], text)
                        if (next != null) {
                            working = working.toMutableList().also { it[index] = next }
                            hintRes = null
                        } else {
                            hintRes = R.string.timeline_captions_none
                        }
                    },
                    onTiming = { startSec, endSec ->
                        val next = CaptionSheetState.withTiming(working[index], startSec, endSec)
                        if (next != null) {
                            working = working.toMutableList().also { it[index] = next }
                            hintRes = null
                        } else {
                            hintRes = R.string.timeline_captions_timing_bad
                        }
                    },
                    onStyle = { next ->
                        working = working.toMutableList().also { it[index] = next }
                    },
                    onRemove = {
                        working = working.filterIndexed { i, _ -> i != index }
                    },
                )
            }
            // The session footer: the surviving count (the commit rule's
            // own number) + Save/Cancel.
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    stringResource(
                        R.string.timeline_captions_saved_hint,
                        CaptionSheetState.survivingCount(working),
                    ),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                TextButton(
                    onClick = onDismiss,
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Text(stringResource(R.string.timeline_captions_cancel))
                }
                TextButton(
                    onClick = { onSave(CaptionSheetState.commitOf(working)) },
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Text(stringResource(R.string.timeline_captions_save))
                }
            }
            Spacer(Modifier.height(16.dp))
        }
    }
}

/**
 * ONE cue's editor card: the text field, the two timing fields, the
 * style chip rows, and the remove button. The field edits go through
 * the sheet's callbacks; the card itself holds NO state of its own
 * (the working list in [CaptionSheet] is the single writer).
 */
@Composable
private fun CueEditorCard(
    cue: StyledCue,
    onText: (String) -> Unit,
    onTiming: (startSec: Double, endSec: Double) -> Unit,
    onStyle: (StyledCue) -> Unit,
    onRemove: () -> Unit,
) {
    val timing = CaptionSheetState.timingOf(cue)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                // The card's own header: the timing pair in seconds,
                // tnum-friendly (the pure formatter's own shape).
                CaptionSheetState.formatSec(timing.startSec) + " – " +
                    CaptionSheetState.formatSec(timing.endSec) + " s",
                style = MaterialTheme.typography.labelMedium.merge(
                    com.ritim.ritimcraw.ui.theme.Tnum,
                ),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            TextButton(
                onClick = onRemove,
                modifier = Modifier.heightIn(min = 48.dp),
            ) {
                Text(stringResource(R.string.timeline_captions_remove_cue))
            }
        }
        OutlinedTextField(
            value = cue.cue.cleanText,
            onValueChange = onText,
            label = { Text(stringResource(R.string.timeline_captions_text)) },
            minLines = 1,
            maxLines = 4,
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 4.dp),
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedTextField(
                value = CaptionSheetState.formatSec(timing.startSec),
                onValueChange = { v -> parseSecOrNull(v)?.let { onTiming(it, timing.endSec) } },
                label = { Text(stringResource(R.string.timeline_captions_start)) },
                singleLine = true,
                modifier = Modifier.weight(1f),
            )
            OutlinedTextField(
                value = CaptionSheetState.formatSec(timing.endSec),
                onValueChange = { v -> parseSecOrNull(v)?.let { onTiming(timing.startSec, it) } },
                label = { Text(stringResource(R.string.timeline_captions_end)) },
                singleLine = true,
                modifier = Modifier.weight(1f),
            )
        }
        // ---- style (v1: size, band, color, background) ----
        Text(
            stringResource(R.string.timeline_captions_style),
            style = MaterialTheme.typography.labelLarge,
            modifier = Modifier.padding(top = 12.dp),
        )
        ChipRow(label = stringResource(R.string.timeline_captions_style_size)) {
            CaptionSheetState.StyleChoices.SIZE_FRACTIONS.forEach { size ->
                FilterChip(
                    selected = cue.style.sizeFraction == size,
                    onClick = {
                        CaptionSheetState.withSize(cue, size)?.let(onStyle)
                    },
                    label = { Text(CaptionSheetState.formatSec((size * 100).toDouble()) + "%") },
                )
            }
        }
        ChipRow(label = null) {
            listOf(
                CueStyle.Position.TOP to R.string.timeline_captions_style_position_top,
                CueStyle.Position.MIDDLE to R.string.timeline_captions_style_position_middle,
                CueStyle.Position.BOTTOM to R.string.timeline_captions_style_position_bottom,
            ).forEach { (position, res) ->
                FilterChip(
                    selected = cue.style.position == position,
                    onClick = { onStyle(CaptionSheetState.withPosition(cue, position)) },
                    label = { Text(stringResource(res)) },
                )
            }
        }
        ChipRow(label = stringResource(R.string.timeline_captions_style_color)) {
            listOf(
                0xFFFFFFFFL to R.string.timeline_captions_style_color_white,
                0xFFFFFF00L to R.string.timeline_captions_style_color_yellow,
            ).forEach { (color, res) ->
                FilterChip(
                    selected = cue.style.colorArgb == color,
                    onClick = { CaptionSheetState.withColor(cue, color)?.let(onStyle) },
                    label = { Text(stringResource(res)) },
                )
            }
        }
        ChipRow(label = stringResource(R.string.timeline_captions_style_bg)) {
            listOf(
                0f to R.string.timeline_captions_style_bg_off,
                0.35f to R.string.timeline_captions_style_bg_low,
                0.6f to R.string.timeline_captions_style_bg_mid,
                0.85f to R.string.timeline_captions_style_bg_high,
            ).forEach { (alpha, res) ->
                FilterChip(
                    selected = cue.style.backgroundAlpha == alpha,
                    onClick = { CaptionSheetState.withBackground(cue, alpha)?.let(onStyle) },
                    label = { Text(stringResource(res)) },
                )
            }
        }
    }
}

/** One chip row with an optional leading label (the sheet's compact ladder). */
@Composable
private fun ChipRow(label: String?, content: @Composable () -> Unit) {
    Column(modifier = Modifier.fillMaxWidth()) {
        if (label != null) {
            Text(
                label,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 4.dp),
            )
        }
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 2.dp),
        ) {
            content()
        }
    }
}

/** "1.5" / "2" -> 1.5 / 2.0, or null when the field is not a number (the refused edit keeps the old value). */
private fun parseSecOrNull(v: String): Double? =
    v.trim().toDoubleOrNull()?.takeIf { it.isFinite() }
