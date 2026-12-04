package com.ritim.ritimcraw.data

import com.ritim.ritimcraw.data.MediaSignatures.Signature
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** WP 2.2 byte-signature table: every format, wrong extensions, truncated heads, animation. */
class MediaSignaturesTest {

    private fun bytes(vararg b: Int): ByteArray = ByteArray(b.size) { b[it].toByte() }

    private fun ascii(s: String): ByteArray = s.toByteArray(Charsets.ISO_8859_1)

    private fun pad(head: ByteArray, size: Int = 64): ByteArray = head.copyOf(maxOf(size, head.size))

    private fun ftyp(brand: String): ByteArray =
        pad(bytes(0, 0, 0, 0x18) + ascii("ftyp") + ascii(brand) + bytes(0, 0, 0, 0) + ascii("isommp42"))

    private fun riff(form: String, rest: ByteArray = ByteArray(0)): ByteArray =
        pad(ascii("RIFF") + bytes(0x24, 0, 0, 0) + ascii(form) + rest)

    // ---- audio -----------------------------------------------------------

    @Test
    fun audio_signatures_are_audio() {
        val cases = mapOf(
            pad(ascii("ID3") + bytes(4, 0, 0, 0, 0, 0, 0x10)) to Signature.ID3,
            pad(bytes(0xFF, 0xFB, 0x90, 0x64)) to Signature.MPEG_AUDIO, // MPEG-1 layer III 128k 44.1k
            pad(bytes(0xFF, 0xF1, 0x50, 0x80)) to Signature.ADTS, // AAC LC 44.1k
            pad(bytes(0xFF, 0xF9, 0x50, 0x80)) to Signature.ADTS, // MPEG-2 ADTS
            riff("WAVE") to Signature.WAV,
            pad(ascii("RF64") + bytes(0xFF, 0xFF, 0xFF, 0xFF) + ascii("WAVE")) to Signature.WAV,
            pad(ascii("fLaC") + bytes(0, 0, 0, 0x22)) to Signature.FLAC,
            pad(ascii("OggS") + bytes(0, 2)) to Signature.OGG,
            ftyp("M4A ") to Signature.MP4_AUDIO,
            ftyp("M4B ") to Signature.MP4_AUDIO,
        )
        for ((head, sig) in cases) {
            assertEquals(sig, MediaSignatures.detect(head, 10_000))
            assertEquals(SourceKind.AUDIO, MediaSignatures.kindOf(head, 10_000, null))
        }
    }

    @Test
    fun mpeg_frame_sync_rejects_reserved_fields() {
        // version 01 (reserved)
        assertEquals(Signature.UNKNOWN, MediaSignatures.detect(pad(bytes(0xFF, 0xEB, 0x90, 0x64))))
        // layer 00 (reserved) outside the ADTS pattern (MPEG-2.5 version bits)
        assertEquals(Signature.UNKNOWN, MediaSignatures.detect(pad(bytes(0xFF, 0xE0, 0x90, 0x64))))
        // bitrate index 15 (bad)
        assertEquals(Signature.UNKNOWN, MediaSignatures.detect(pad(bytes(0xFF, 0xFB, 0xF0, 0x64))))
        // sample-rate index 3 (reserved)
        assertEquals(Signature.UNKNOWN, MediaSignatures.detect(pad(bytes(0xFF, 0xFB, 0x9C, 0x64))))
    }

    // ---- images ----------------------------------------------------------

    @Test
    fun image_signatures_are_images() {
        val cases = mapOf(
            pad(bytes(0xFF, 0xD8, 0xFF, 0xE1)) to Signature.JPEG,
            pad(bytes(0x89) + ascii("PNG") + bytes(0x0D, 0x0A, 0x1A, 0x0A)) to Signature.PNG,
            pad(ascii("GIF89a")) to Signature.GIF,
            pad(ascii("GIF87a")) to Signature.GIF,
            riff("WEBP", ascii("VP8 ")) to Signature.WEBP,
            ftyp("heic") to Signature.HEIF,
            ftyp("mif1") to Signature.HEIF,
            ftyp("avif") to Signature.AVIF,
        )
        for ((head, sig) in cases) {
            assertEquals(sig, MediaSignatures.detect(head, 10_000))
            assertEquals(SourceKind.IMAGE, MediaSignatures.kindOf(head, 10_000, null))
        }
        assertEquals("jpeg", MediaSignatures.imageFormatOf(Signature.JPEG))
        assertEquals("heif", MediaSignatures.imageFormatOf(Signature.HEIF))
        assertEquals("", MediaSignatures.imageFormatOf(Signature.WAV))
    }

    // ---- the video / raw paths stay as before ------------------------------

    @Test
    fun video_and_raw_signatures_keep_their_kinds() {
        val mcraw = pad(ascii("MOTION ") + bytes(3))
        assertEquals(Signature.MCRAW, MediaSignatures.detect(mcraw))
        assertEquals(SourceKind.MCRAW, MediaSignatures.kindOf(mcraw, 1000, "a.mcraw"))
        for (brand in listOf("isom", "mp42", "qt  ", "3gp5", "avc1")) {
            assertEquals(brand, Signature.MP4_VIDEO, MediaSignatures.detect(ftyp(brand)))
            assertEquals(SourceKind.ENCODED, MediaSignatures.kindOf(ftyp(brand), 1000, "clip.mp4"))
        }
        // DNG: TIFF + DNGVersion within IFD0 (little endian, IFD at 8).
        val dng = ByteArray(64)
        ascii("II").copyInto(dng, 0); dng[2] = 0x2A; dng[4] = 8
        dng[8] = 1 // one entry
        dng[10] = (50706 and 0xFF).toByte(); dng[11] = (50706 shr 8).toByte()
        assertEquals(Signature.DNG, MediaSignatures.detect(dng, 1000))
        assertEquals(SourceKind.MCRAW, MediaSignatures.kindOf(dng, 1000, "x.dng"))
        // Plain TIFF: no DNGVersion → no path opens it.
        val tiff = dng.copyOf(); tiff[10] = 0x00; tiff[11] = 0x01
        assertEquals(Signature.TIFF, MediaSignatures.detect(tiff, 1000))
        assertNull(MediaSignatures.kindOf(tiff, 1000, "x.tif"))
    }

    // ---- content wins: wrong extensions ----------------------------------

    @Test
    fun content_wins_over_a_wrong_extension() {
        val jpeg = pad(bytes(0xFF, 0xD8, 0xFF, 0xE0))
        assertEquals(SourceKind.IMAGE, MediaSignatures.kindOf(jpeg, 1000, "song.mp3"))
        val mp3 = pad(ascii("ID3") + bytes(3, 0, 0, 0, 0, 0, 0))
        assertEquals(SourceKind.AUDIO, MediaSignatures.kindOf(mp3, 1000, "photo.jpg"))
        assertEquals(SourceKind.AUDIO, MediaSignatures.kindOf(mp3, 1000, "clip.mcraw"))
    }

    @Test
    fun a_generic_brand_ftyp_named_m4a_is_audio_otherwise_video() {
        val generic = ftyp("mp42")
        assertEquals(SourceKind.AUDIO, MediaSignatures.kindOf(generic, 1000, "voice.m4a"))
        assertEquals(SourceKind.AUDIO, MediaSignatures.kindOf(generic, 1000, "book.M4B"))
        assertEquals(SourceKind.ENCODED, MediaSignatures.kindOf(generic, 1000, "clip.mp4"))
        assertEquals(SourceKind.ENCODED, MediaSignatures.kindOf(generic, 1000, null))
    }

    // ---- truncated files -------------------------------------------------

    @Test
    fun truncated_heads_are_unknown_never_a_crash() {
        val cuts = listOf(
            ByteArray(0),
            bytes(0xFF),
            bytes(0xFF, 0xD8),
            ascii("ID3"),
            ascii("RIFF"),
            ascii("RIFF") + bytes(0, 0, 0, 0) + ascii("WA"),
            ascii("fLa"),
            ascii("Ogg"),
            bytes(0x89) + ascii("PN"),
            ascii("GIF8"),
            ascii("MOTION"),
        )
        for (head in cuts) {
            assertEquals(head.toList().toString(), Signature.UNKNOWN, MediaSignatures.detect(head))
            assertNull(MediaSignatures.kindOf(head, head.size.toLong(), null))
        }
    }

    @Test
    fun an_ftyp_cut_before_its_brand_keeps_the_old_video_rule() {
        val cut = bytes(0, 0, 0, 0x18) + ascii("ftyp")
        assertEquals(Signature.MP4_VIDEO, MediaSignatures.detect(cut))
    }

    @Test
    fun random_text_and_pdf_are_unknown() {
        assertEquals(Signature.UNKNOWN, MediaSignatures.detect(pad(ascii("%PDF-1.7\n"))))
        assertEquals(Signature.UNKNOWN, MediaSignatures.detect(pad(ascii("hello world, plain text"))))
    }

    // ---- animation -------------------------------------------------------

    /** A GIF89a with a 2-entry global table, optional NETSCAPE loop, and [frames] 1x1 frames. */
    private fun gif(frames: Int, loop: Boolean): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        out.write(ascii("GIF89a"))
        out.write(bytes(1, 0, 1, 0, 0x80, 0, 0)) // 1x1, GCT flag, size 2 entries
        out.write(bytes(0, 0, 0, 255, 255, 255)) // global color table
        if (loop) {
            out.write(bytes(0x21, 0xFF, 11))
            out.write(ascii("NETSCAPE2.0"))
            out.write(bytes(3, 1, 0, 0, 0))
        }
        repeat(frames) {
            out.write(bytes(0x21, 0xF9, 4, 0, 10, 0, 0, 0)) // graphic control
            out.write(bytes(0x2C, 0, 0, 0, 0, 1, 0, 1, 0, 0)) // descriptor, no LCT
            out.write(bytes(2, 2, 0x4C, 0x01, 0)) // LZW min 2, one sub-block, terminator
        }
        out.write(0x3B)
        return out.toByteArray()
    }

    @Test
    fun animated_gifs_are_detected_still_gifs_are_not() {
        assertTrue(MediaSignatures.isAnimated(gif(frames = 2, loop = false)))
        assertTrue(MediaSignatures.isAnimated(gif(frames = 1, loop = true)))
        assertFalse(MediaSignatures.isAnimated(gif(frames = 1, loop = false)))
    }

    @Test
    fun animated_webp_by_vp8x_flag_or_anim_chunk() {
        val vp8xAnim = riff("WEBP", ascii("VP8X") + bytes(10, 0, 0, 0) + bytes(0x02, 0, 0, 0) + ByteArray(6))
        val vp8xStill = riff("WEBP", ascii("VP8X") + bytes(10, 0, 0, 0) + bytes(0x10, 0, 0, 0) + ByteArray(6))
        val simple = riff("WEBP", ascii("VP8 ") + bytes(4, 0, 0, 0) + ByteArray(4))
        assertTrue(MediaSignatures.isAnimated(vp8xAnim))
        assertFalse(MediaSignatures.isAnimated(vp8xStill))
        assertFalse(MediaSignatures.isAnimated(simple))
    }

    @Test
    fun apng_is_animated_plain_png_is_not() {
        fun chunk(type: String, len: Int) = bytes(0, 0, 0, len) + ascii(type) + ByteArray(len) + ByteArray(4)
        val sig = bytes(0x89) + ascii("PNG") + bytes(0x0D, 0x0A, 0x1A, 0x0A)
        val apng = sig + chunk("IHDR", 13) + chunk("acTL", 8) + chunk("IDAT", 2)
        val png = sig + chunk("IHDR", 13) + chunk("IDAT", 2)
        assertTrue(MediaSignatures.isAnimated(apng))
        assertFalse(MediaSignatures.isAnimated(png))
    }

    @Test
    fun heif_sequence_brands_are_animated() {
        assertTrue(MediaSignatures.isAnimated(ftyp("msf1")))
        assertTrue(MediaSignatures.isAnimated(ftyp("avis")))
        assertFalse(MediaSignatures.isAnimated(ftyp("heic")))
        assertFalse(MediaSignatures.isAnimated(pad(bytes(0xFF, 0xD8, 0xFF))))
    }

    // ---- the share gate folds the table ------------------------------------

    @Test
    fun the_share_gate_maps_audio_and_image_signatures() {
        assertEquals(ShareIntents.Sniff.AUDIO, ShareIntents.sniff(riff("WAVE"), 1000))
        assertEquals(ShareIntents.Sniff.IMAGE, ShareIntents.sniff(pad(bytes(0xFF, 0xD8, 0xFF)), 1000))
        assertEquals(ShareIntents.Sniff.IMAGE, ShareIntents.sniff(ftyp("heic"), 1000))
        assertEquals(ShareIntents.Sniff.AUDIO, ShareIntents.sniff(ftyp("M4A "), 1000))
        assertEquals(SourceKind.AUDIO, ShareIntents.kindFor(ShareIntents.Sniff.AUDIO))
        assertEquals(SourceKind.IMAGE, ShareIntents.kindFor(ShareIntents.Sniff.IMAGE))
        assertEquals(SourceKind.AUDIO, ShareIntents.kindFor(ShareIntents.Sniff.ENCODED, "a.m4a"))
        assertEquals(SourceKind.ENCODED, ShareIntents.kindFor(ShareIntents.Sniff.ENCODED, "a.mp4"))
        assertTrue(ShareIntents.isClaimedMime("audio/mpeg"))
        assertTrue(ShareIntents.isClaimedMime("audio/flac"))
    }
}
