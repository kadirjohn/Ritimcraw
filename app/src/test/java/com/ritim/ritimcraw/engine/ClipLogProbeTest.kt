package com.ritim.ritimcraw.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.RandomAccessFile

/**
 * (2026-12-05) The container's own words about a log recording: synthetic
 * moov/tail fragments for every curve the probe names — the formats as the
 * cameras write them (a QuickTime keys/ilst pair for Apple, Xiaomi's
 * switch, a GPMF KLV for GoPro, an XML for Sony/Panasonic, Insta360's
 * trailer).
 */
class ClipLogProbeTest {

    @get:Rule
    val tmp = TemporaryFolder()

    // ---- tiny byte builders (the wire formats the probe walks) ----------------

    private fun u32(v: Long): ByteArray = byteArrayOf(
        ((v shr 24) and 0xff).toByte(),
        ((v shr 16) and 0xff).toByte(),
        ((v shr 8) and 0xff).toByte(),
        (v and 0xff).toByte(),
    )

    private fun box(type: String, body: ByteArray): ByteArray {
        val head = u32((8 + body.size).toLong()) + type.toByteArray(Charsets.US_ASCII)
        return head + body
    }

    /**
     * (2026-12-05 fix) A REAL QuickTime meta box as a camera writes it:
     * `keys` is a FULL box (version/flags + count + entries of
     * `[key_size (4B)][namespace "mdta" (4B)][key_name]`, NO index field inside
     * `keys` — 1-based indexes are implicit by order); `ilst` is a plain box
     * whose children are `[item_size][1-based index][data box]`.
     */
    private fun metaBox(vararg pairs: Pair<String, String>, intValues: Boolean = false): ByteArray {
        var keysBody = u32(0) + u32(pairs.size.toLong()) // version/flags + count
        var ilstBody = ByteArray(0)
        pairs.forEachIndexed { i, (k, v) ->
            val keyBytes = k.toByteArray(Charsets.UTF_8)
            val ns = "mdta".toByteArray(Charsets.US_ASCII)
            // Entry: key_size (4) + namespace (4, "mdta") + keyBytes -> total = 4 + 4 + keyBytes.size.
            keysBody += u32((4 + ns.size + keyBytes.size).toLong()) + ns + keyBytes
            val data = if (intValues) {
                val n = v.toLong()
                val payload = byteArrayOf(n.toByte())
                box("data", u32(21) + u32(0) + payload) // type 21 = signed BE int
            } else {
                val value = v.toByteArray(Charsets.UTF_8)
                box("data", u32(1) + u32(0) + value) // type 1 = UTF-8 text
            }
            // ilst item: [size][index][data] — size covers the two u32s + the data box.
            ilstBody += u32((8 + data.size).toLong()) + u32((i + 1).toLong()) + data
        }
        return box("meta", box("keys", keysBody) + box("ilst", ilstBody))
    }

    /** An embedded XML document box (`xml ` with a full-box header). */
    private fun xmlBox(xml: String): ByteArray =
        box("xml ", u32(0) + xml.toByteArray(Charsets.UTF_8))

    // ---- the curves ------------------------------------------------------------

    @Test
    fun apple_log_2_tag() {
        val moov = metaBox("com.apple.proapps.customgamma" to "com.apple.apple-wide-gamut.apple-log2")
        val f = ClipLogProbe.of(moov, null, null)
        assertEquals(ClipLogProbe.NamedCurve.APPLE_LOG_2, f.curve)
        assertEquals("com.apple.apple-wide-gamut.apple-log2", f.appleGamma)
    }

    @Test
    fun apple_log_first_generation_tag() {
        val moov = metaBox("com.apple.proapps.customgamma" to "com.apple.apple-log")
        assertEquals(ClipLogProbe.NamedCurve.APPLE_LOG, ClipLogProbe.of(moov, null, null).curve)
    }

    @Test
    fun xiaomi_log_switch_without_a_curve() {
        val moov = metaBox("com.xiaomi.record_log" to "1")
        val f = ClipLogProbe.of(moov, null, null)
        assertNull(f.curve)
        assertTrue(f.xiaomiLogSwitch)
        assertTrue(f.anyLog)
    }

    @Test
    fun xiaomi_log_switch_as_binary_int_mdta() {
        val moov = metaBox("com.xiaomi.record_log" to "1", intValues = true)
        val f = ClipLogProbe.of(moov, null, null)
        assertNull(f.curve)
        assertTrue(f.xiaomiLogSwitch)
    }

    @Test
    fun quicktime_keys_preserves_full_key_prefix() {
        val moov = metaBox("com.apple.proapps.customgamma" to "com.apple.apple-wide-gamut.apple-log2")
        val map = ClipLogProbe.quickTimeMeta(moov)
        assertTrue(map.containsKey("com.apple.proapps.customgamma"))
    }

    @Test
    fun dolby_vision_box_in_the_moov() {
        val moov = ByteArray(64)
        System.arraycopy("dvvC".toByteArray(), 0, moov, 24, 4)
        assertTrue(ClipLogProbe.of(moov, null, null).dolbyVision)
        assertFalse(ClipLogProbe.of(ByteArray(64), null, null).dolbyVision)
    }

    @Test
    fun gopro_gpmf_ptcl_gplog2() {
        // KLV: "PTCL", type 'c', size 1, repeat 6, then "GPLOG2"
        val klv = ByteArray(8 + 6)
        System.arraycopy("PTCL".toByteArray(), 0, klv, 0, 4)
        klv[4] = 'c'.code.toByte()
        klv[5] = 1
        klv[6] = 0
        klv[7] = 6
        System.arraycopy("GPLOG2".toByteArray(), 0, klv, 8, 6)
        val f = ClipLogProbe.of(null, klv, null)
        assertEquals("GPLOG2", f.goproColor)
        assertEquals(ClipLogProbe.NamedCurve.GOPRO_LOG_2, f.curve)
    }

    @Test
    fun gopro_gpmf_ptcl_flat_is_not_a_log() {
        val klv = ByteArray(8 + 4)
        System.arraycopy("PTCL".toByteArray(), 0, klv, 0, 4)
        klv[4] = 'c'.code.toByte()
        klv[5] = 1
        klv[6] = 0
        klv[7] = 4
        System.arraycopy("FLAT".toByteArray(), 0, klv, 8, 4)
        val f = ClipLogProbe.of(null, klv, null)
        assertEquals("FLAT", f.goproColor)
        assertNull(f.curve)
    }

    @Test
    fun sony_xml_slog3() {
        val moov = xmlBox(
            "<NonRealTimeMeta><Item name=\"CaptureGammaEquation\" value=\"s-log3\"/>" +
                "<Item name=\"CaptureColorPrimaries\" value=\"S-Gamut3.Cine\"/></NonRealTimeMeta>",
        )
        assertEquals(ClipLogProbe.NamedCurve.SLOG3, ClipLogProbe.of(moov, null, null).curve)
    }

    @Test
    fun panasonic_xml_vlog() {
        val moov = xmlBox(
            "<Recording><CaptureGamma>V-Log</CaptureGamma><CaptureGamut>V-Gamut</CaptureGamut></Recording>",
        )
        assertEquals(ClipLogProbe.NamedCurve.VLOG, ClipLogProbe.of(moov, null, null).curve)
    }

    @Test
    fun panasonic_xml_vlog_with_tag_attributes() {
        val moov = xmlBox(
            "<Recording><CaptureGamma unit=\"name\">V-Log</CaptureGamma><CaptureGamut id=\"1\">V-Gamut</CaptureGamut></Recording>",
        )
        assertEquals(ClipLogProbe.NamedCurve.VLOG, ClipLogProbe.of(moov, null, null).curve)
    }

    @Test
    fun readFromChannel_finds_moov_after_large_mdat() {
        val f = tmp.newFile("gopro_tail_moov.mp4")
        val ftyp = box("ftyp", "isom".toByteArray() + u32(512))
        val mdat = box("mdat", ByteArray(400 * 1024)) // > 256 kB head/tail slices
        val udta = box("udta", metaBox("com.apple.proapps.customgamma" to "com.apple.apple-wide-gamut.apple-log2"))
        val moov = box("moov", udta)
        f.writeBytes(ftyp + mdat + moov)
        val found = RandomAccessFile(f, "r").use { raf -> ClipLogProbe.readFromChannel(raf.channel) }
        assertEquals(ClipLogProbe.NamedCurve.APPLE_LOG_2, found.curve)
    }

    @Test
    fun insta360_trailer_ilog() {
        val tail = ByteArray(2048)
        val model = "Insta360 X6".toByteArray()
        val profile = byteArrayOf(0xb2.toByte(), 0x01, 0x05) + "I_Log".toByteArray()
        System.arraycopy(model, 0, tail, 100, model.size)
        System.arraycopy(profile, 0, tail, 100 + model.size, profile.size)
        val end = "8db42d694ccc418790edff439fe026bf".toByteArray()
        System.arraycopy(end, 0, tail, tail.size - end.size, end.size)
        val f = ClipLogProbe.of(null, null, tail)
        assertEquals(ClipLogProbe.NamedCurve.INSTA_ILOG, f.curve)
        assertFalse(f.instaApp) // the camera's own file, not an app export
    }

    @Test
    fun insta360_app_export_marker() {
        val tail = "processed by Insta360 Studio".toByteArray()
        val f = ClipLogProbe.of(null, null, tail)
        assertNull(f.curve)
        assertTrue(f.instaApp)
    }

    @Test
    fun plain_file_names_nothing() {
        val f = ClipLogProbe.of(null, "ftypisom".toByteArray(), null)
        assertNull(f.curve)
        assertFalse(f.anyLog)
        assertFalse(f.xiaomiLogSwitch)
        assertFalse(f.dolbyVision)
        assertNull(f.goproColor)
        assertNull(f.appleGamma)
    }

    @Test
    fun dji_key_dlog2() {
        val moov = metaBox("com.dji.camera.ColorGammaSxS" to "D-Log2")
        assertEquals(ClipLogProbe.NamedCurve.DJI_DLOG2, ClipLogProbe.of(moov, null, null).curve)
    }
}
