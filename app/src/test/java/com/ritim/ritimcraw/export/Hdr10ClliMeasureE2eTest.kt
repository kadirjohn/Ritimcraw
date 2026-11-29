package com.ritim.ritimcraw.export

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * BUG-07b (night 2026-11-29): the GPU MaxCLL/MaxFALL measurement leg's
 * e2e locks — the encode loop folds the GPU encoder renders' reduction
 * into the export's fold (the fold's own semantics, pinned by
 * MaxCllFallTest), the finalize PATCHES the measured pair into the file's
 * own clli box (fea74621's seam, finally fed), and the honesty rules hold:
 *
 *  - HDR10-only: the fold runs only on frames the GPU encoder leg drew
 *    with the PQ arm; an SDR/HLG export never folds and never patches.
 *  - ALL-frames: a measurement that saw every frame patches; a partial
 *    one (a mid-export CPU fallback's remaining frames) leaves the box
 *    at the muxer's own pair with the reason on the trail — never a pair
 *    computed from a subset of the program.
 *  - unknown-not-guessed: a GPU leg whose snapshot never measures (the
 *    fake's own null, the SDR arm's shape) folds NOTHING and the box
 *    keeps the muxer's 0/0.
 *
 * Every seam is a FAKE (HlgExportE2eTest's shape); the real reduction
 * pass itself is the device leg ([~] — the owner's HDR10 export is the
 * proof; the finalize then reads the clli values with ffprobe/probe).
 */
class Hdr10ClliMeasureE2eTest {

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
            renderBackend = com.ritim.ritimcraw.engine.RenderBackend.GPU_EXPERIMENTAL,
        )
    }

    /**
     * A session whose frames ALL reach the GPU encoder leg (a 4x4 clip,
     * no rotation needs — the sessionDrawEligible gate's own shape is
     * the MP4Session fake's default false encoderSurfaceCapable, so the
     * loop takes the RAW develop session's parcel door below).
     */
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
     * The MuxerStandInWriter of Hdr10ClliReportE2eTest: at finish it
     * writes a synthetic MP4 tree whose clli box the reader can walk —
     * THE BOX THE PATCH LEG REWRITES (patchClli's seek walk finds the
     * hvc1 entry's clli payload and rewrites its 4 bytes in place).
     */
    private class MuxerStandInWriter(
        private val clli: Pair<Int, Int> = 0 to 0,
        private val withClli: Boolean = true,
    ) : Mp4MediaWriter {
        var configured: ExportPlan? = null
        var started = false
        var released = false
        var videoFrames = 0
        var sessionSurfaceRequested = false
        val drainCalls = ArrayList<Int>()
        override fun start(outPath: String, width: Int, height: Int, orientationDeg: Int, sampleRate: Int, channels: Int) {
            started = true
            lastOutPath = outPath
        }
        override fun writeVideoFrame(ptsUs: Long, i420: ByteArray) { videoFrames++ }
        override fun writeAudioBlock(ptsUs: Long, pcm: ShortArray) {}
        override fun finish(): Boolean {
            lastOutPath?.let { File(it).writeBytes(syntheticMp4(clli, withClli)) }
            return true
        }
        override fun release() { released = true }
        override fun configureVideo(plan: ExportPlan) { configured = plan }
        override fun expectVideoConfig() {}

        // The M5 session-owns-EGL pair: a writer that CAN bring the mode up
        // (the real MediaCodecMp4Writer's shape; the stand-in's answer lets
        // the GPU encoder leg run in this JVM test — the Surface object is
        // a token, the fake develop session never touches it beyond the
        // attach handshake).
        override fun requestSessionEncoderSurface() { sessionSurfaceRequested = true }
        override fun encoderInputSurface(): Any? =
            if (sessionSurfaceRequested) Any() else null
        override fun drainEncoderInput() { drainCalls += 1 }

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

    /**
     * The GPU seam's own shape (Mp4ExporterTest's FakeGpuDevelop is that
     * file's private fixture, so this test's seam is its own minimal
     * twin): probe/parity/open always succeed, every encoder render
     * succeeds, and the measurement door serves the map's per-frame pair
     * after each successful render. The map's ABSENT frames and the null
     * map answer the interface's honest null (never a fabricated pair).
     */
    private class MeasureGpu(
        private val cll: Map<Int, DoubleArray>?,
    ) : GpuDevelop {
        val encoderRendered = ArrayList<Int>()
        val snapshotCalls = ArrayList<Long>()
        private var lastFrame: Int? = null

        override fun probe(): DoubleArray? = doubleArrayOf(1.0, 3.0, 2.0, 1.0, 1.0, 4096.0)
        override fun fragmentParity(fd: Int): DoubleArray? = doubleArrayOf(1.0, 1.0, 398.0, 24_800_000.0)
        override fun openSession(): Long = 5L
        override fun openSessionTenBit(): Long = 5L
        override fun tenBitProbe(): Boolean = true
        override fun closeSession(sessionHandle: Long) {}
        override fun setEncoderSurface(sessionHandle: Long, surface: Any?): Boolean = true
        override fun renderFrameParcel(
            sessionHandle: Long, clipHandle: Long, frameIndex: Int, gradeParcel: FloatArray,
            lutPath: String?, lutStrength: Float, lutRole: Int, lutInGamut: Int, lutInTransfer: Int,
            lutOutGamut: Int, lutOutTransfer: Int, warpActive: Boolean, warpM: FloatArray,
        ): ByteArray? = ByteArray(4 * 4 * 3) { 64.toByte() }
        override fun renderFrameToEncoderParcel(
            sessionHandle: Long, clipHandle: Long, frameIndex: Int, ptsUs: Long, gradeParcel: FloatArray,
            lutPath: String?, lutStrength: Float, lutRole: Int, lutInGamut: Int, lutInTransfer: Int,
            lutOutGamut: Int, lutOutTransfer: Int, warpActive: Boolean, warpM: FloatArray,
            rotationDeg: Int, mcrawProxy: Boolean, strideN: Int, outputOetf: Int,
        ): Boolean {
            encoderRendered.add(frameIndex)
            lastFrame = frameIndex
            return true
        }
        override fun cllSnapshot(sessionHandle: Long): DoubleArray? {
            snapshotCalls.add(sessionHandle)
            if (cll == null) return null
            return lastFrame?.let { cll[it] }
        }
        override fun lastDetail(): String? = null
        override fun resolveWarp(
            clipHandle: Long, gyroPath: String?, stabMode: Int, stabStrength: Float,
            stabZoomLimit: Float, stabFocalMm: Float, stabTrimMs: Float, frameIndex: Int, maxDim: Int,
        ): FloatArray? = null
    }

    private fun gpuOf(cll: Map<Int, DoubleArray>?): MeasureGpu = MeasureGpu(cll)

    private fun freshEngine(): ExecutorService =
        Executors.newSingleThreadExecutor { r ->
            Thread(r, "test-hdr10-clli-measure").apply { isDaemon = true }
        }

    private fun exporter(writer: MuxerStandInWriter, gpu: MeasureGpu): Mp4Exporter =
        Mp4Exporter(
            session = FakeSession(),
            writerFactory = { writer },
            engine = freshEngine(),
            encoderFacts = { api37Facts() },
            apiLevel = { 37 },
            gpuDevelop = gpu,
        )

    // ---- the fold: every GPU-drawn frame's pair folds in --------------------

    @Test
    fun an_hdr10_gpu_export_folds_every_encoder_frame_s_measurement() {
        // Frame 0: peak 1000, mean 400. Frame 1: peak 800, mean 600.
        // MaxCLL = 1000 (the max peak); MaxFALL = 600 (the max mean —
        // CTA's own "maximum frame-average", pinned by MaxCllFallTest).
        val gpu = gpuOf(
            mapOf(
                0 to doubleArrayOf(1.0, 1000.0, 400.0),
                1 to doubleArrayOf(1.0, 800.0, 600.0),
            ),
        )
        val writer = MuxerStandInWriter(clli = 0 to 0)
        val exporter = exporter(writer, gpu)
        val out = File(tmp.root, "clip.mp4")
        val result = kotlinx.coroutines.runBlocking { exporter.export(hdr10Job(), 7, out) }
        assertEquals(State.DONE, result.state)
        // Both frames took the GPU encoder leg (the fake's own recorder).
        assertEquals(listOf(0, 1), gpu.encoderRendered)
        // The snapshot door was consulted once per drawn frame, read AFTER
        // the render (the fold's own ordering).
        assertEquals(2, gpu.snapshotCalls.size)
        // The measured pair crossed into the FILE's clli box (the patch
        // leg ran — the trail names the fold's numbers).
        val patchLine = result.report!!.steps.single { it.startsWith("clli patch:") }
        assertTrue(patchLine, patchLine.contains("maxCll=1000"))
        assertTrue(patchLine, patchLine.contains("maxFall=600"))
        // And the finalize's READ line mirrors the patched bytes — the
        // single source of the trail is the file itself.
        val line = result.report!!.steps.single { it.startsWith("clli:") }
        assertTrue(line, line.contains("maxCll=1000"))
        assertTrue(line, line.contains("maxFall=600"))
        assertFalse(line.contains("unknown"))
        // The file's own bytes carry the patched pair (u16BE at the clli
        // payload — readClli's own walk).
        val clli = Mp4Boxes.readClli(out)
        assertEquals(1000, clli!!.maxCll)
        assertEquals(600, clli.maxFall)
    }

    // ---- the honesty rules ---------------------------------------------------

    @Test
    fun a_gpu_leg_that_never_measures_folds_nothing_and_keeps_the_box_unknown() {
        // The fake's own null answer (the SDR/HLG arm's shape — the pass
        // never armed): NO frame folds, the box keeps the muxer's 0/0.
        // The skipped-patch note is HONEST here too (the GPU leg drew the
        // frames but measured none): it names the 0-of-2 shape, never a
        // guessed pair — and the state line reads the file's own 0/0 with
        // the unknown note.
        val gpu = gpuOf(null)
        val writer = MuxerStandInWriter(clli = 0 to 0)
        val exporter = exporter(writer, gpu)
        val out = File(tmp.root, "clip.mp4")
        val result = kotlinx.coroutines.runBlocking { exporter.export(hdr10Job(), 7, out) }
        assertEquals(State.DONE, result.state)
        assertEquals(listOf(0, 1), gpu.encoderRendered)
        val patchLine = result.report!!.steps.single { it.startsWith("clli patch:") }
        assertTrue(patchLine, patchLine.contains("skipped"))
        assertTrue(patchLine, patchLine.contains("0 of 2"))
        // The state line reads the file's own 0/0 with the honest
        // unknown note.
        val line = result.report!!.steps.single { it.startsWith("clli:") }
        assertTrue(line, line.contains("maxCll=0") && line.contains("maxFall=0"))
        assertTrue(line, line.contains("unknown"))
        assertEquals(0, Mp4Boxes.readClli(out)!!.maxCll)
    }

    @Test
    fun a_partial_measurement_never_patches_the_program_s_pair() {
        // Only frame 0 measured (frame 1's reduction refused — a
        // measurement error, the honest GPU answer). The all-frames rule:
        // a pair from HALF the program is not the program's pair, so the
        // patch is skipped with the reason on the trail and the box keeps
        // the muxer's own 0/0.
        val gpu = gpuOf(mapOf(0 to doubleArrayOf(1.0, 1000.0, 400.0)))
        val writer = MuxerStandInWriter(clli = 0 to 0)
        val exporter = exporter(writer, gpu)
        val out = File(tmp.root, "clip.mp4")
        val result = kotlinx.coroutines.runBlocking { exporter.export(hdr10Job(), 7, out) }
        assertEquals(State.DONE, result.state)
        val patchLine = result.report!!.steps.single { it.startsWith("clli patch:") }
        assertTrue(patchLine, patchLine.contains("skipped"))
        assertTrue(patchLine, patchLine.contains("1 of 2"))
        // The file keeps the muxer's own unknown pair — never a subset.
        assertEquals(0, Mp4Boxes.readClli(out)!!.maxCll)
        assertEquals(0, Mp4Boxes.readClli(out)!!.maxFall)
    }

    @Test
    fun a_file_without_a_clli_box_reports_the_pair_that_could_not_cross() {
        // The muxer wrote NO clli box (the x265/ffmpeg SEI-only shape):
        // patchClli answers false (V1 never inserts) and the trail names
        // the measured pair that could not cross — the honest absence,
        // never a silent drop of the measurement's own numbers.
        val gpu = gpuOf(
            mapOf(
                0 to doubleArrayOf(1.0, 1000.0, 400.0),
                1 to doubleArrayOf(1.0, 800.0, 600.0),
            ),
        )
        val writer = MuxerStandInWriter(withClli = false)
        val exporter = exporter(writer, gpu)
        val out = File(tmp.root, "clip.mp4")
        val result = kotlinx.coroutines.runBlocking { exporter.export(hdr10Job(), 7, out) }
        assertEquals(State.DONE, result.state)
        val patchLine = result.report!!.steps.single { it.startsWith("clli patch:") }
        assertTrue(patchLine, patchLine.contains("no clli box to patch"))
        assertTrue(patchLine, patchLine.contains("maxCll=1000"))
        val line = result.report!!.steps.single { it.startsWith("clli:") }
        assertTrue(line, line.contains("present=false"))
    }

    // ---- the HDR10-only gate -------------------------------------------------

    @Test
    fun an_hlg_export_never_folds_or_patches_the_clli() {
        // HLG is scene-referred: no static metadata, the brief's own
        // rule. Even a GPU leg that WOULD measure (the fake's map carries
        // pairs) folds nothing — the measurement never arms — and the
        // plan is HLG so the clli patch/stage lines never run at all.
        val gpu = gpuOf(
            mapOf(
                0 to doubleArrayOf(1.0, 1000.0, 400.0),
                1 to doubleArrayOf(1.0, 800.0, 600.0),
            ),
        )
        val writer = MuxerStandInWriter(clli = 1000 to 400)
        val exporter = exporter(writer, gpu)
        val job = ExportJob(
            "j-hlg", "src", com.ritim.ritimcraw.data.GradeK(), Target.MP4, State.QUEUED,
            settings = ExportSettings(
                codec = ExportCodec.HEVC, bitDepth = 10,
                dynamicRange = ExportDynamicRange.HLG,
            ),
            renderBackend = com.ritim.ritimcraw.engine.RenderBackend.GPU_EXPERIMENTAL,
        )
        val out = File(tmp.root, "clip.mp4")
        val result = kotlinx.coroutines.runBlocking { exporter.export(job, 7, out) }
        assertEquals(State.DONE, result.state)
        assertEquals(ExportDynamicRange.HLG, writer.configured!!.effective.dynamicRange)
        // The GPU encoder leg ran (the plan is 10-bit GPU); the fold
        // consulted the door but the measurement never armed on HLG —
        // the trail carries NO clli lines at all (the isHdr10Export gate).
        assertTrue(result.report!!.steps.none { it.startsWith("clli") })
    }

    @Test
    fun an_sdr_gpu_export_never_folds_or_patches_the_clli() {
        // The SDR twin: the clli stage never runs, the file keeps its own
        // pair (the stand-in wrote 1000/400 — the mirror-the-file lock).
        val gpu = gpuOf(
            mapOf(
                0 to doubleArrayOf(1.0, 1000.0, 400.0),
                1 to doubleArrayOf(1.0, 800.0, 600.0),
            ),
        )
        val writer = MuxerStandInWriter(clli = 1000 to 400)
        val exporter = exporter(writer, gpu)
        val job = ExportJob(
            "j-sdr", "src", com.ritim.ritimcraw.data.GradeK(), Target.MP4, State.QUEUED,
            settings = ExportSettings(codec = ExportCodec.AVC, bitDepth = 8),
            renderBackend = com.ritim.ritimcraw.engine.RenderBackend.GPU_EXPERIMENTAL,
        )
        val out = File(tmp.root, "clip.mp4")
        val result = kotlinx.coroutines.runBlocking { exporter.export(job, 7, out) }
        assertEquals(State.DONE, result.state)
        assertEquals(ExportDynamicRange.SDR, writer.configured!!.effective.dynamicRange)
        assertTrue(result.report!!.steps.none { it.startsWith("clli") })
        assertEquals(1000, Mp4Boxes.readClli(out)!!.maxCll)
    }
}
