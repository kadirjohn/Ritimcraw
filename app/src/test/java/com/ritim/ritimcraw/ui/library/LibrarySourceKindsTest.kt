package com.ritim.ritimcraw.ui.library

import com.ritim.ritimcraw.R
import com.ritim.ritimcraw.data.Access
import com.ritim.ritimcraw.data.AudioSourceInfo
import com.ritim.ritimcraw.data.ImageSourceInfo
import com.ritim.ritimcraw.data.ImportGateVerdict
import com.ritim.ritimcraw.data.MediaSource
import com.ritim.ritimcraw.data.SourceKind
import com.ritim.ritimcraw.data.audio.AudioImportKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** WP 2.2 Library surface: kind filter, badges, supporting lines, info sheet content, gate copy. */
class LibrarySourceKindsTest {

    private fun src(kind: SourceKind, id: String = kind.name) = MediaSource(id, "content://$id", "f$id", kind, Access.OK)

    private val all = listOf(
        src(SourceKind.MCRAW), src(SourceKind.ENCODED), src(SourceKind.AUDIO), src(SourceKind.IMAGE),
        src(SourceKind.UNKNOWN).copy(unknownKind = "VECTOR"),
    )

    // ---- the kind filter ---------------------------------------------------

    @Test
    fun the_filter_set_is_all_video_subkinds_audio_image() {
        assertEquals(
            listOf("ALL", "VIDEO", "MCRAW", "ENCODED", "AUDIO", "IMAGE"),
            LibraryFilter.entries.map { it.name },
        )
    }

    @Test
    fun each_filter_shows_exactly_its_kinds() {
        fun shown(f: LibraryFilter) = all.filter(f::matches).map { it.kind }
        assertEquals(all.map { it.kind }, shown(LibraryFilter.ALL))
        assertEquals(listOf(SourceKind.MCRAW, SourceKind.ENCODED), shown(LibraryFilter.VIDEO))
        assertEquals(listOf(SourceKind.MCRAW), shown(LibraryFilter.MCRAW))
        assertEquals(listOf(SourceKind.ENCODED), shown(LibraryFilter.ENCODED))
        assertEquals(listOf(SourceKind.AUDIO), shown(LibraryFilter.AUDIO))
        assertEquals(listOf(SourceKind.IMAGE), shown(LibraryFilter.IMAGE))
    }

    // ---- badges ----------------------------------------------------------

    @Test
    fun badges_use_the_probed_format_then_the_extension_then_the_kind_word() {
        val probed = src(SourceKind.AUDIO).copy(audio = AudioSourceInfo(format = "flac"), displayName = "x.mp3")
        assertEquals("FLAC", LibraryRowModel.kindBadge(probed)?.text)
        val named = src(SourceKind.AUDIO).copy(displayName = "Song.WAV")
        assertEquals("WAV", LibraryRowModel.kindBadge(named)?.text)
        assertEquals("AUDIO", LibraryRowModel.kindBadge(src(SourceKind.AUDIO))?.text)
        val heif = src(SourceKind.IMAGE).copy(image = ImageSourceInfo(format = "heif"))
        assertEquals("HEIF", LibraryRowModel.kindBadge(heif)?.text)
        assertEquals("JPG", LibraryRowModel.kindBadge(src(SourceKind.IMAGE).copy(displayName = "a.jpg"))?.text)
        assertEquals("IMAGE", LibraryRowModel.kindBadge(src(SourceKind.IMAGE))?.text)
        assertNull(LibraryRowModel.kindBadge(src(SourceKind.UNKNOWN)))
        // The video badges are unchanged.
        assertEquals("MCRAW", LibraryRowModel.kindBadge(src(SourceKind.MCRAW))?.text)
        assertEquals("MP4", LibraryRowModel.kindBadge(src(SourceKind.ENCODED))?.text)
    }

    // ---- supporting lines ---------------------------------------------------

    @Test
    fun an_image_row_shows_its_upright_size() {
        val portrait = src(SourceKind.IMAGE).copy(width = 4032, height = 3024, image = ImageSourceInfo(exifOrientation = 6))
        assertEquals("3024×4032", LibraryRowModel.supportingLine(portrait, LibraryRowModel.durationText(portrait)))
        val noExif = src(SourceKind.IMAGE).copy(width = 4032, height = 3024, containerOrientationDeg = 270)
        assertEquals("3024×4032", LibraryRowModel.supportingLine(noExif, null))
        val upright = src(SourceKind.IMAGE).copy(width = 1920, height = 1080)
        assertEquals("1920×1080", LibraryRowModel.supportingLine(upright, null))
    }

    @Test
    fun an_audio_row_shows_duration_and_sample_rate_never_a_frame_size() {
        val a = src(SourceKind.AUDIO).copy(
            durationUs = 221_000_000L, width = 9, height = 9,
            audio = AudioSourceInfo(sampleRateHz = 44_100, durationApprox = true),
        )
        val line = LibraryRowModel.supportingLine(a, LibraryRowModel.durationText(a))
        assertEquals("≈3:41 · 44.1 kHz", line)
        val exact = a.copy(audio = AudioSourceInfo(sampleRateHz = 48_000))
        assertEquals("3:41 · 48 kHz", LibraryRowModel.supportingLine(exact, LibraryRowModel.durationText(exact)))
        assertNull(LibraryRowModel.supportingLine(src(SourceKind.AUDIO), null))
    }

    @Test
    fun sample_rates_read_as_khz() {
        assertEquals("48 kHz", LibraryRowModel.sampleRateText(48_000))
        assertEquals("44.1 kHz", LibraryRowModel.sampleRateText(44_100))
        assertEquals("22.05 kHz", LibraryRowModel.sampleRateText(22_050))
        assertNull(LibraryRowModel.sampleRateText(0))
    }

    @Test
    fun video_rows_are_unchanged() {
        val v = src(SourceKind.MCRAW).copy(width = 4000, height = 3000, durationUs = 12_000_000L)
        assertEquals("4000×3000 · 0:12", LibraryRowModel.supportingLine(v, LibraryRowModel.durationText(v)))
    }

    // ---- the info sheet model ---------------------------------------------

    @Test
    fun the_audio_sheet_lists_known_facts_only() {
        val a = src(SourceKind.AUDIO).copy(
            durationUs = 3_000_000L,
            audio = AudioSourceInfo("m4a", "audio/mp4a-latm", 48_000, 2, "STEREO", durationApprox = true),
        )
        val lines = SourceInfoModel.lines(a)
        assertEquals(
            listOf(
                SourceInfoModel.Label.FORMAT, SourceInfoModel.Label.DURATION, SourceInfoModel.Label.SAMPLE_RATE,
                SourceInfoModel.Label.CHANNELS, SourceInfoModel.Label.CODEC,
            ),
            lines.map { it.label },
        )
        assertTrue(lines.first { it.label == SourceInfoModel.Label.DURATION }.approx)
        assertEquals("2 (Stereo)", lines.first { it.label == SourceInfoModel.Label.CHANNELS }.value)
        assertEquals(listOf(SourceInfoModel.Note.EDITOR_VIDEO_ONLY), SourceInfoModel.notes(a))
        // Unprobed: only the format word, nothing faked.
        assertEquals(listOf(SourceInfoModel.Label.FORMAT), SourceInfoModel.lines(src(SourceKind.AUDIO)).map { it.label })
    }

    @Test
    fun the_image_sheet_shows_orientation_and_the_animation_note() {
        val im = src(SourceKind.IMAGE).copy(
            width = 400, height = 300,
            image = ImageSourceInfo("webp", 7, "sRGB", animated = true),
        )
        val lines = SourceInfoModel.lines(im)
        val orientation = lines.first { it.label == SourceInfoModel.Label.ORIENTATION }
        assertEquals("90", orientation.value)
        assertTrue(orientation.mirrored)
        assertEquals("300×400", lines.first { it.label == SourceInfoModel.Label.SIZE }.value)
        assertEquals(
            listOf(SourceInfoModel.Note.ANIMATED, SourceInfoModel.Note.EDITOR_VIDEO_ONLY),
            SourceInfoModel.notes(im),
        )
        val still = im.copy(image = ImageSourceInfo("jpeg", 1))
        assertFalse(SourceInfoModel.lines(still).any { it.label == SourceInfoModel.Label.ORIENTATION })
        assertEquals(listOf(SourceInfoModel.Note.EDITOR_VIDEO_ONLY), SourceInfoModel.notes(still))
    }

    @Test
    fun the_unknown_sheet_names_the_stored_kind_and_never_offers_more() {
        val u = src(SourceKind.UNKNOWN).copy(unknownKind = "VECTOR")
        assertEquals(listOf(SourceInfoModel.Line(SourceInfoModel.Label.KIND_VALUE, "VECTOR")), SourceInfoModel.lines(u))
        assertEquals(listOf(SourceInfoModel.Note.UNSUPPORTED_KIND), SourceInfoModel.notes(u))
    }

    // ---- gate copy -------------------------------------------------------

    @Test
    fun every_audio_import_key_has_its_own_string() {
        val res = AudioImportKey.entries.map(AudioImportText::resOf)
        assertEquals(AudioImportKey.entries.size, res.toSet().size)
    }

    @Test
    fun only_refusals_produce_a_message() {
        assertNull(AudioImportText.rejectionRes(ImportGateVerdict.Accept(SourceKind.AUDIO)))
        assertEquals(R.string.audio_import_no_decoder, AudioImportText.rejectionRes(ImportGateVerdict.RejectAudio(AudioImportKey.NO_DECODER)))
        assertEquals(R.string.import_image_unreadable, AudioImportText.rejectionRes(ImportGateVerdict.RejectImage))
    }
}
