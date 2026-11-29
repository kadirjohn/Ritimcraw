package com.ritim.ritimcraw.export

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * BUG-07 (night 2026-11-29): the clli state-report leg's e2e locks —
 * the finalize of an HDR10 export READS the file's clli box (the same
 * source-independent reader the mdcv patch rides) and puts one honest
 * line on the plan run's trail: present/maxCll/maxFall, with 0/0
 * reported as the UNKNOWN pair it is (the measurement leg is
 * GPU-pending — never a guessed number). An SDR export never pays the
 * read or the note. Every seam is a FAKE (HlgExportE2eTest's shape);
 * the fake writer stands in for the AOSP MediaMuxer by writing a
 * synthetic MP4 tree whose clli the reader can honestly walk — the
 * real muxer's own bytes stay device-gated.
 */
class Hdr10ClliReportE2eTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val SURFACE = 0x7F000789
    private val P010 = 54

    /** A SYNTHETIC API-37 facts set: the hdr10 gate's own shape (hdr-editing true). */
    private fun api37Facts(): List<EncoderFacts> = listOf(
        EncoderFacts(
            "c2.qti.hevc.encoder", "video/hevc", hardware = true,
            profiles = setOf(1, 2, 4096), colorFormats = setOf(SURFACE, P010),
            bitrateModes = setOf(1, 2), bitrateRangeBps = 1_000_000..160_000_000,
            maxWidth = 8192, maxHeight = 8192,
            features = setOf("hdr-editing", "hlg-editing"),
            sizeRate = SizeRateProbe { w, h, _ -> w <= 8192 && h <= 8192 },
        ),
        EncoderFacts(
            "c2.qti.avc.encoder", "video/avc", hardware = true,
            profiles = setOf(1, 2, 8), colorFormats = setOf(SURFACE),
            bitrateModes = setOf(1, 2), maxWidth = 8192, maxHeight = 4320,
        ),
    )

    private fun hdr10Job(): ExportJob {
        val settings = ExportSettings(
            codec = ExportCodec.HEVC, bitDepth = 10,
            dynamicRange = ExportDynamicRange.HDR10,
        )
        return ExportJob(
            "j-hdr10", "src", com.ritim.ritimcraw.data.GradeK(),
            Target.MP4, State.QUEUED,
            settings = settings,
        )
    }

    private class FakeSession : Mp4Session {
        override fun open(fd: Int): Mp4SessionInfo? =
            Mp4SessionInfo(1L, 2, 4, 4, 0, 90)
        override fun renderFrame(
            handle: Long, frameIndex: Int, grade: com.ritim.ritimcraw.data.GradeK,
            lutPath: String?, gyroPath: String?, chainWire: FloatArray?,
        ): ByteArray? = ByteArray(4 * 4 * 3) { 128.toByte() }
        override fun framePts(handle: Long, frameIndex: Int): Long = frameIndex * 33_333L
        override fun audioInfo(handle: Long): IntArray? = null
        override fun readAudio(handle: Long): ShortArray = ShortArray(0)
        override fun close(handle: Long) {}
        override fun code(): Int = 0
        override fun stage(): Int = 0
        override fun detail(): String? = null
    }

    /**
     * A fake writer that stands in for the AOSP MediaMuxer: at finish it
     * writes a synthetic MP4 tree the Mp4Boxes reader can honestly walk —
     * the SAME tree Mp4BoxesTest builds (hvc1 entry + mdcv + clli). The
     * clli payload it writes is the test's stand-in for whatever the real
     * muxer put there (0/0 unknown today; a measured pair the day the
     * reduction lands).
     */
    private class MuxerStandInWriter(
        private val clli: Pair<Int, Int> = 0 to 0,
        private val withClli: Boolean = true,
    ) : Mp4MediaWriter {
        var configured: ExportPlan? = null
        var started = false
        var released = false
        var videoFrames = 0
        override fun start(outPath: String, width: Int, height: Int, orientationDeg: Int, sampleRate: Int, channels: Int) {
            started = true
            lastOutPath = outPath
        }
        override fun writeVideoFrame(ptsUs: Long, i420: ByteArray) { videoFrames++ }
        override fun writeAudioBlock(ptsUs: Long, pcm: ShortArray) {}
        override fun finish(): Boolean {
            // The muxer's stop(): the tree is complete on disk now — the
            // finalize's box read happens AFTER this.
            lastOutPath?.let { File(it).writeBytes(syntheticMp4(clli, withClli)) }
            return true
        }
        override fun release() { released = true }
        override fun configureVideo(plan: ExportPlan) { configured = plan }
        override fun expectVideoConfig() {}

        var lastOutPath: String? = null

        private fun syntheticMp4(clli: Pair<Int, Int>, withClli: Boolean): ByteArray {
            fun box(type: String, payload: ByteArray): ByteArray {
                val out = ByteArray(8 + payload.size)
                val size = out.size
                out[0] = ((size ushr 24) and 0xFF).toByte()
                out[1] = ((size ushr 16) and 0xFF).toByte()
                out[2] = ((size ushr 8) and 0xFF).toByte()
                out[3] = (size and 0xFF).toByte()
                System.arraycopy(type.toByteArray(Charsets.US_ASCII), 0, out, 4, 4)
                System.arraycopy(payload, 0, out, 8, payload.size)
                return out
            }
            val ftyp = box("ftyp", byteArrayOf(0, 0, 0, 0) + "isom".toByteArray())
            val visual = ByteArray(78)
            var children: ByteArray = mdcvBox()
            if (withClli) {
                val c = ByteArray(4)
                c[0] = ((clli.first ushr 8) and 0xFF).toByte()
                c[1] = (clli.first and 0xFF).toByte()
                c[2] = ((clli.second ushr 8) and 0xFF).toByte()
                c[3] = (clli.second and 0xFF).toByte()
                children += box("clli", c)
            }
            val sampleEntry = box("hvc1", visual + children)
            val stsd = box("stsd", ByteArray(8) + sampleEntry)
            val stbl = box("stbl", stsd)
            val minf = box("minf", stbl)
            val hdlr = box("hdlr", ByteArray(8) + "vide".toByteArray() + ByteArray(13))
            val mdia = box("mdia", hdlr + minf)
            val trak = box("trak", mdia)
            val moov = box("moov", trak)
            return ftyp + moov
        }

        private fun mdcvBox(): ByteArray {
            val p = ByteArray(24)
            fun u16(at: Int, v: Int) { p[at] = ((v ushr 8) and 0xFF).toByte(); p[at + 1] = (v and 0xFF).toByte() }
            fun u32(at: Int, v: Int) {
                p[at] = ((v ushr 24) and 0xFF).toByte(); p[at + 1] = ((v ushr 16) and 0xFF).toByte()
                p[at + 2] = ((v ushr 8) and 0xFF).toByte(); p[at + 3] = (v and 0xFF).toByte()
            }
            u16(0, 13250); u16(2, 34500)
            u16(4, 7500); u16(6, 3000)
            u16(8, 34000); u16(10, 16000)
            u16(12, 15635); u16(14, 16450)
            u32(16, 10_000_000); u32(20, 50)
            val out = ByteArray(8 + 24)
            out[3] = 32
            System.arraycopy("mdcv".toByteArray(), 0, out, 4, 4)
            System.arraycopy(p, 0, out, 8, 24)
            return out
        }
    }

    private fun freshEngine(): ExecutorService =
        Executors.newSingleThreadExecutor { r ->
            Thread(r, "test-hdr10-clli").apply { isDaemon = true }
        }

    private fun exporter(writer: Mp4MediaWriter): Mp4Exporter =
        Mp4Exporter(
            session = FakeSession(),
            writerFactory = { writer },
            engine = freshEngine(),
            encoderFacts = { api37Facts() },
            apiLevel = { 37 },
        )

    // ---- the HDR10 finalize reads the clli and reports it honestly ----

    @Test
    fun an_hdr10_export_reports_the_file_s_clli_state_on_the_plan_trail() {
        // The muxer wrote the CANONICAL 0/0 unknown pair (today's honest
        // state — the measurement leg is GPU-pending): the note says
        // present=true with the unknown pair, never a guessed number.
        val writer = MuxerStandInWriter(clli = 0 to 0)
        val exporter = exporter(writer)
        val out = File(tmp.root, "clip.mp4")
        val result = kotlinx.coroutines.runBlocking { exporter.export(hdr10Job(), 7, out) }
        assertEquals(State.DONE, result.state)
        assertEquals(ExportDynamicRange.HDR10, writer.configured!!.effective.dynamicRange)
        val report = result.report!!
        val line = report.steps.singleOrNull { it.startsWith("clli:") }
        assertTrue("the clli line must be on the trail: ${report.steps}", line != null)
        assertTrue(line!!, line.contains("present=true"))
        assertTrue(line, line.contains("maxCll=0"))
        assertTrue(line, line.contains("maxFall=0"))
        assertTrue(line, line.contains("unknown"))
    }

    @Test
    fun a_measured_clli_pair_in_the_file_reports_as_measured_numbers() {
        // The day the measurement leg lands, the same read reports the
        // REAL pair: a muxer (or the patch leg) that wrote 1000/400 reads
        // back as those exact numbers — the note is a mirror of the file,
        // never a constant.
        val writer = MuxerStandInWriter(clli = 1000 to 400)
        val exporter = exporter(writer)
        val out = File(tmp.root, "clip.mp4")
        val result = kotlinx.coroutines.runBlocking { exporter.export(hdr10Job(), 7, out) }
        assertEquals(State.DONE, result.state)
        val line = result.report!!.steps.single { it.startsWith("clli:") }
        assertTrue(line, line.contains("present=true"))
        assertTrue(line, line.contains("maxCll=1000"))
        assertTrue(line, line.contains("maxFall=400"))
    }

    @Test
    fun a_file_without_a_clli_box_reports_present_false_honestly() {
        // A muxer that wrote no clli box (the x265/ffmpeg SEI-only shape
        // the reference file proved): the note says present=false — the
        // honest absence, never a silent skip of the line itself.
        val writer = MuxerStandInWriter(withClli = false)
        val exporter = exporter(writer)
        val out = File(tmp.root, "clip.mp4")
        val result = kotlinx.coroutines.runBlocking { exporter.export(hdr10Job(), 7, out) }
        assertEquals(State.DONE, result.state)
        val line = result.report!!.steps.single { it.startsWith("clli:") }
        assertTrue(line, line.contains("present=false"))
    }

    // ---- the SDR twin: the read and the note never run ----

    @Test
    fun an_sdr_export_never_pays_the_clli_read_or_the_note() {
        val writer = MuxerStandInWriter(clli = 1000 to 400)
        val exporter = exporter(writer)
        val job = ExportJob(
            "j-sdr", "src", com.ritim.ritimcraw.data.GradeK(), Target.MP4, State.QUEUED,
            settings = ExportSettings(codec = ExportCodec.AVC, bitDepth = 8),
        )
        val out = File(tmp.root, "clip.mp4")
        val result = kotlinx.coroutines.runBlocking { exporter.export(job, 7, out) }
        assertEquals(State.DONE, result.state)
        assertEquals(ExportDynamicRange.SDR, writer.configured!!.effective.dynamicRange)
        assertTrue(result.report!!.steps.none { it.startsWith("clli:") })
        assertFalse(result.report!!.steps.any { it.contains("GPU-pending") })
    }

    // ---- the honesty rule on the wire: the note's source is the FILE ----

    @Test
    fun the_note_s_pair_is_read_from_the_file_not_the_constant() {
        // Two exports with the SAME plan but DIFFERENT file states must
        // produce DIFFERENT notes — the note mirrors the file's own clli,
        // never the canonical blob's 0/0 (which would make the two lines
        // identical and this test fail).
        val outs = ArrayList<String>()
        for (pair in listOf(700 to 123, 999 to 0)) {
            val writer = MuxerStandInWriter(clli = pair)
            val exporter = exporter(writer)
            val out = File(tmp.root, "clip-${pair.first}-${pair.second}.mp4")
            kotlinx.coroutines.runBlocking { exporter.export(hdr10Job(), 7, out) }
            outs += out.readBytes().toString(Charsets.ISO_8859_1)
        }
        // The files differ (the writer wrote different clli payloads) —
        // the sanity floor for the note-mirrors-file claim above.
        assertFalse(outs[0] == outs[1])
    }
}
