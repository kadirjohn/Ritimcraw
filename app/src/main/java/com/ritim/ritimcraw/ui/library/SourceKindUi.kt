package com.ritim.ritimcraw.ui.library

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Warning
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.ritim.ritimcraw.R
import com.ritim.ritimcraw.data.ImageOrientation
import com.ritim.ritimcraw.data.ImportGateVerdict
import com.ritim.ritimcraw.data.MediaSource
import com.ritim.ritimcraw.data.SourceKind
import com.ritim.ritimcraw.data.audio.AudioImportKey
import com.ritim.ritimcraw.ui.components.ClipPlaceholderGlyph
import com.ritim.ritimcraw.ui.components.RitimSheet

/**
 * The user copy of the WP 4.7 audio import keys (WP 2.2 binds them): one
 * string resource per symbolic [AudioImportKey], en + tr. Exhaustive, so a
 * new key cannot ship without copy.
 */
internal object AudioImportText {
    fun resOf(key: AudioImportKey): Int = when (key) {
        AudioImportKey.OK -> R.string.audio_import_ok
        AudioImportKey.NOTE_DURATION_APPROX -> R.string.audio_import_note_duration_approx
        AudioImportKey.NOTE_FORMAT_MISMATCH -> R.string.audio_import_note_format_mismatch
        AudioImportKey.NOTE_DECODER_OUTPUT_DIFFERS -> R.string.audio_import_note_decoder_output_differs
        AudioImportKey.NOTE_MULTIPLE_AUDIO_TRACKS -> R.string.audio_import_note_multiple_audio_tracks
        AudioImportKey.NOTE_NOT_DECODE_TESTED -> R.string.audio_import_note_not_decode_tested
        AudioImportKey.NOT_AUDIO -> R.string.audio_import_not_audio
        AudioImportKey.UNKNOWN_CONTAINER -> R.string.audio_import_unknown_container
        AudioImportKey.NO_DECODER -> R.string.audio_import_no_decoder
        AudioImportKey.NO_AUDIO_TRACK -> R.string.audio_import_no_audio_track
        AudioImportKey.DRM -> R.string.audio_import_drm
        AudioImportKey.DAMAGED_HEADER -> R.string.audio_import_damaged_header
        AudioImportKey.TOO_MANY_CHANNELS -> R.string.audio_import_too_many_channels
        AudioImportKey.UNSUPPORTED_LAYOUT -> R.string.audio_import_unsupported_layout
        AudioImportKey.UNSUPPORTED_SAMPLE_RATE -> R.string.audio_import_unsupported_sample_rate
        AudioImportKey.DECODE_FAILED -> R.string.audio_import_decode_failed
        AudioImportKey.NEEDS_PERMISSION -> R.string.audio_import_needs_permission
        AudioImportKey.NOT_FOUND -> R.string.audio_import_not_found
        AudioImportKey.IO_ERROR -> R.string.audio_import_io_error
        AudioImportKey.TIMEOUT -> R.string.audio_import_timeout
    }

    /** The snackbar message of a refused import, or null for an accept. */
    fun rejectionRes(verdict: ImportGateVerdict): Int? = when (verdict) {
        is ImportGateVerdict.Accept -> null
        is ImportGateVerdict.RejectAudio -> resOf(verdict.key)
        ImportGateVerdict.RejectImage -> R.string.import_image_unreadable
    }
}

/**
 * The pure content of the Library's source info sheet (WP 2.2): which
 * lines an AUDIO / IMAGE / UNKNOWN source shows, with their raw values
 * (the composable only localizes labels). Hidden when unknown — never a
 * faked value.
 */
object SourceInfoModel {

    enum class Label { TYPE, FORMAT, DURATION, SAMPLE_RATE, CHANNELS, CODEC, SIZE, ORIENTATION, COLOR_SPACE, KIND_VALUE }

    /** One line: its label and value. [approx] marks an estimated duration, [mirrored] a mirrored EXIF orientation. */
    data class Line(val label: Label, val value: String, val approx: Boolean = false, val mirrored: Boolean = false)

    enum class Note {
        /** An animated GIF/WebP/APNG/HEIF sequence: only the first frame is used. */
        ANIMATED,

        /** A newer build's kind: kept unchanged, never opened. */
        UNSUPPORTED_KIND,

        /** The color editor is for video / RAW only. */
        EDITOR_VIDEO_ONLY,
    }

    fun lines(source: MediaSource): List<Line> {
        val out = mutableListOf<Line>()
        when (source.kind) {
            SourceKind.AUDIO -> {
                val a = source.audio
                LibraryRowModel.kindBadge(source)?.let { out += Line(Label.FORMAT, it.text) }
                if (source.durationUs > 0L) {
                    out += Line(
                        Label.DURATION,
                        com.ritim.ritimcraw.util.Format.formatDuration(source.durationUs),
                        approx = a?.durationApprox == true,
                    )
                }
                LibraryRowModel.sampleRateText(a?.sampleRateHz ?: 0)?.let { out += Line(Label.SAMPLE_RATE, it) }
                if ((a?.channels ?: 0) > 0) {
                    val layout = layoutToken(a?.layout.orEmpty())
                    out += Line(Label.CHANNELS, if (layout != null) "${a!!.channels} ($layout)" else "${a!!.channels}")
                }
                a?.codec?.takeIf { it.isNotBlank() }?.let { out += Line(Label.CODEC, it) }
            }
            SourceKind.IMAGE -> {
                val im = source.image
                LibraryRowModel.kindBadge(source)?.let { out += Line(Label.FORMAT, it.text) }
                if (source.width > 0 && source.height > 0) {
                    val (w, h) = LibraryRowModel.imageDisplaySize(source)
                    out += Line(Label.SIZE, "$w×$h")
                }
                val exif = im?.exifOrientation ?: 0
                val rotation = ImageOrientation.rotationDegrees(exif)
                if (exif in 2..8) {
                    out += Line(Label.ORIENTATION, "$rotation", mirrored = ImageOrientation.isMirrored(exif))
                }
                im?.colorSpace?.takeIf { it.isNotBlank() }?.let { out += Line(Label.COLOR_SPACE, it) }
            }
            SourceKind.DNG_SEQUENCE -> {
                LibraryRowModel.kindBadge(source)?.let { out += Line(Label.FORMAT, it.text) }
                if (source.width > 0 && source.height > 0) out += Line(Label.SIZE, "${source.width}×${source.height}")
            }
            SourceKind.UNKNOWN -> out += Line(Label.KIND_VALUE, source.unknownKind)
            SourceKind.MCRAW, SourceKind.ENCODED -> Unit // never shown: video opens the editor
        }
        return out
    }

    fun notes(source: MediaSource): List<Note> = when (source.kind) {
        SourceKind.AUDIO -> listOf(Note.EDITOR_VIDEO_ONLY)
        SourceKind.IMAGE ->
            (if (source.image?.animated == true) listOf(Note.ANIMATED) else emptyList()) + Note.EDITOR_VIDEO_ONLY
        SourceKind.UNKNOWN -> listOf(Note.UNSUPPORTED_KIND)
        SourceKind.MCRAW, SourceKind.ENCODED, SourceKind.DNG_SEQUENCE -> emptyList()
    }

    /** ChannelLayout wire name → the universal layout token ("Stereo", "5.1"). */
    fun layoutToken(layout: String): String? = when (layout) {
        "MONO" -> "Mono"
        "STEREO" -> "Stereo"
        "SURROUND_5_1" -> "5.1"
        "SURROUND_7_1" -> "7.1"
        else -> null
    }
}

/** The localized kind word of a non-video source (the row's fallback line, the sheet's Type line). */
@Composable
internal fun sourceKindText(kind: SourceKind): String = stringResource(
    when (kind) {
        SourceKind.MCRAW -> R.string.library_row_kind_mcraw
        SourceKind.ENCODED -> R.string.library_row_kind_encoded
        SourceKind.AUDIO -> R.string.library_row_kind_audio
        SourceKind.IMAGE -> R.string.library_row_kind_image
        SourceKind.DNG_SEQUENCE -> R.string.library_row_kind_dng_sequence
        SourceKind.UNKNOWN -> R.string.library_row_kind_unknown
    },
)

/**
 * The placeholder plate of a row / tile with no decoded icon (WP 2.2): the
 * video glyph for video kinds (TL-I1, unchanged), the audio glyph for
 * audio (a real waveform is WP 4.5's), the image glyph for a still whose
 * icon is still being decoded, a warning for an unsupported kind. The
 * non-video glyphs carry a description (the kind is otherwise only in the
 * badge token).
 */
@Composable
internal fun SourceKindGlyph(kind: SourceKind, modifier: Modifier = Modifier) {
    when (kind) {
        SourceKind.MCRAW, SourceKind.ENCODED, SourceKind.DNG_SEQUENCE -> ClipPlaceholderGlyph(modifier)
        SourceKind.AUDIO, SourceKind.IMAGE, SourceKind.UNKNOWN -> Box(
            modifier = modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.surfaceVariant),
            contentAlignment = Alignment.Center,
        ) {
            val description = sourceKindText(kind)
            when (kind) {
                SourceKind.AUDIO -> Icon(
                    painter = painterResource(R.drawable.ic_track_audio),
                    contentDescription = description,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                SourceKind.IMAGE -> Icon(
                    painter = painterResource(R.drawable.ic_image),
                    contentDescription = description,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                else -> Icon(
                    imageVector = Icons.Outlined.Warning,
                    contentDescription = description,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

/**
 * The info sheet a tap on an AUDIO / IMAGE / UNKNOWN Library row opens
 * (WP 2.2) instead of the color editor: the source's facts and the honest
 * notes, on the shared [RitimSheet] shell (title + visible close).
 * Read-only; adding to the timeline is WP 2.3 / 3.2 / 4.6's.
 */
@Composable
internal fun SourceInfoSheet(source: MediaSource, onDismiss: () -> Unit) {
    RitimSheet(
        title = LibraryRowModel.listDisplayName(source),
        onDismiss = onDismiss,
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            InfoLine(stringResource(R.string.source_info_type), sourceKindText(source.kind))
            for (line in SourceInfoModel.lines(source)) {
                val label = stringResource(
                    when (line.label) {
                        SourceInfoModel.Label.TYPE -> R.string.source_info_type
                        SourceInfoModel.Label.FORMAT -> R.string.source_info_format
                        SourceInfoModel.Label.DURATION -> R.string.source_info_duration
                        SourceInfoModel.Label.SAMPLE_RATE -> R.string.source_info_sample_rate
                        SourceInfoModel.Label.CHANNELS -> R.string.source_info_channels
                        SourceInfoModel.Label.CODEC -> R.string.source_info_codec
                        SourceInfoModel.Label.SIZE -> R.string.source_info_size
                        SourceInfoModel.Label.ORIENTATION -> R.string.source_info_orientation
                        SourceInfoModel.Label.COLOR_SPACE -> R.string.source_info_color_space
                        SourceInfoModel.Label.KIND_VALUE -> R.string.source_info_kind_value
                    },
                )
                val value = when (line.label) {
                    SourceInfoModel.Label.DURATION ->
                        if (line.approx) stringResource(R.string.source_info_duration_approx, line.value) else line.value
                    SourceInfoModel.Label.ORIENTATION -> stringResource(
                        if (line.mirrored) R.string.source_info_orientation_mirrored else R.string.source_info_orientation_rotated,
                        line.value.toIntOrNull() ?: 0,
                    )
                    else -> line.value
                }
                InfoLine(label, value)
            }
            for (note in SourceInfoModel.notes(source)) {
                Text(
                    text = stringResource(
                        when (note) {
                            SourceInfoModel.Note.ANIMATED -> R.string.source_info_note_animated
                            SourceInfoModel.Note.UNSUPPORTED_KIND -> R.string.source_info_note_unsupported
                            SourceInfoModel.Note.EDITOR_VIDEO_ONLY -> R.string.source_info_note_editor_video_only
                        },
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
        }
    }
}

@Composable
private fun InfoLine(label: String, value: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(0.4f),
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(0.6f),
        )
    }
}
