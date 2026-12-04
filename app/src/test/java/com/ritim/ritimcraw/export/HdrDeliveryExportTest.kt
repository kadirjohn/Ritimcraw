package com.ritim.ritimcraw.export

import android.media.MediaFormat
import com.ritim.ritimcraw.data.Access
import com.ritim.ritimcraw.data.GradeK
import com.ritim.ritimcraw.data.GradeStore
import com.ritim.ritimcraw.data.MediaSource
import com.ritim.ritimcraw.data.SourceKind
import com.ritim.ritimcraw.data.grade2.OpenDrtParamsV2
import com.ritim.ritimcraw.data.grade2.OutputTransformV2
import com.ritim.ritimcraw.data.timeline.ClipGradeSnapshots
import com.ritim.ritimcraw.data.timeline.FrameRange
import com.ritim.ritimcraw.data.timeline.GradeLibrary
import com.ritim.ritimcraw.data.timeline.TimelineClip
import com.ritim.ritimcraw.data.timeline.TimelineOutput
import com.ritim.ritimcraw.data.timeline.TimelineProject
import com.ritim.ritimcraw.data.timeline.TimelineTrack
import com.ritim.ritimcraw.data.timeline.TrackKind
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.Executors

/**
 * WP 5.9 (docs/HDR_DELIVERY.md): an HLG project exports 10-bit HEVC with BT.2020/HLG tags through the ONE
 * HDR output; a 709 SDR project never touches the HDR path (its frames stay the pre-5.9 export's).
 */
class HdrDeliveryExportTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private class Session : Mp4Session {
        var displayRenders = 0
        override fun open(fd: Int): Mp4SessionInfo? = Mp4SessionInfo(fd.toLong(), 8, 4, 4, 0, 0)
        override fun renderFrame(
            handle: Long, frameIndex: Int, grade: GradeK, lutPath: String?, gyroPath: String?, chainWire: FloatArray?,
        ): ByteArray? {
            displayRenders++
            return ByteArray(4 * 4 * 3) { (40 + frameIndex).toByte() }
        }
        override fun renderFrameWorking(
            handle: Long, frameIndex: Int, grade: GradeK, lutPath: String?, gyroPath: String?, chainWire: FloatArray?,
        ): ShortArray? = ShortArray(4 * 4 * 3) { 20000 }
        override fun framePts(handle: Long, frameIndex: Int): Long = frameIndex * 33_333L
        override fun audioInfo(handle: Long): IntArray? = null
        override fun readAudio(handle: Long): ShortArray? = null
        override fun close(handle: Long) {}
        override fun code(): Int = 0
        override fun stage(): Int = 0
        override fun detail(): String? = null
    }

    private class Stage : ProjectStageSession {
        val hdrCalls = ArrayList<Pair<HdrDelivery, FloatArray?>>()
        var sdrCalls = 0
        override fun projectToDisplay(working: ShortArray, width: Int, height: Int, chainWire: FloatArray?): ByteArray? {
            sdrCalls++
            return ByteArray(width * height * 3) { 77 }
        }
        override fun displayToWorking(rgb: ByteArray): ShortArray? = ShortArray(rgb.size)
        override fun projectToHdr(
            working: ShortArray, width: Int, height: Int, chainWire: FloatArray?,
            film: FilmStageArgs?, displayEncode: Boolean, frameIndex: Int, delivery: HdrDelivery,
        ): ShortArray? {
            hdrCalls += delivery to chainWire
            return ShortArray(width * height * 3) { 32768.toShort() } // mid signal grey
        }
    }

    private class Writer(val frames8: MutableList<ByteArray>, val frames10: MutableList<ShortArray>) : Mp4MediaWriter {
        var plan: ExportPlan? = null
        var tenBitBuffer = false
        private var out: String? = null
        override fun configureVideo(plan: ExportPlan) { this.plan = plan }
        override fun requestTenBitBufferInput() { tenBitBuffer = true }
        override fun start(outPath: String, width: Int, height: Int, orientationDeg: Int, sampleRate: Int, channels: Int) {
            out = outPath
        }
        override fun writeVideoFrame(ptsUs: Long, i420: ByteArray) { frames8 += i420.copyOf() }
        override fun writeVideoFrame10(ptsUs: Long, yuv10: ShortArray) { frames10 += yuv10.copyOf() }
        override fun writeAudioBlock(ptsUs: Long, pcm: ShortArray) {}
        override fun finish(): Boolean { File(out!!).writeBytes(ByteArray(8)); return true }
        override fun release() {}
    }

    private val probe = SizeRateProbe { w, h, fps -> w <= 8192 && h <= 8192 && fps <= 240.0 }

    /** A general HEVC encoder that lists Main10 + P010 and hlg/hdr editing, plus AVC. */
    private val facts = listOf(
        EncoderFacts(
            "c2.test.hevc.encoder", "video/hevc", hardware = true,
            profiles = setOf(1, 2, 4096), colorFormats = setOf(EncoderFacts.P010, 0x7F420888),
            bitrateModes = setOf(1, 2), bitrateRangeBps = 1_000_000..160_000_000,
            maxWidth = 8192, maxHeight = 8192, features = setOf("hlg-editing", "hdr-editing"), sizeRate = probe,
        ),
        EncoderFacts(
            "c2.test.avc.encoder", "video/avc", hardware = true,
            profiles = setOf(1, 2, 8), colorFormats = setOf(0x7F420888),
            bitrateModes = setOf(1, 2), bitrateRangeBps = 1_000_000..160_000_000,
            maxWidth = 8192, maxHeight = 8192, sizeRate = probe,
        ),
    )

    private fun store(): GradeStore = GradeStore(File(tmp.root, "g.json")).apply {
        put("s1", GradeK())
        putOutput("s1", OutputTransformV2(mode = OutputTransformV2.MODE_OPENDRT, opendrt = OpenDrtParamsV2(look = 1)))
    }

    private fun project(store: GradeStore, output: TimelineOutput): TimelineProject {
        val p = TimelineProject(
            output = output,
            tracks = listOf(TimelineTrack("v", TrackKind.VIDEO, 0)),
            clips = listOf(TimelineClip("c1", "v", "s1", FrameRange(0.0, 4.0), FrameRange(0.0, 4.0))),
        )
        return ClipGradeSnapshots.attachMissing(p, GradeLibrary.of({ store.libraryGrade(it) }), 1L)
    }

    private class Run(val job: ExportJob, val session: Session, val stage: Stage, val writer: Writer?)

    private fun run(p: TimelineProject, store: GradeStore, encoders: List<EncoderFacts>, settings: ExportSettings?): Run {
        val session = Session()
        val stage = Stage()
        var w: Writer? = null
        val e = TimelineMp4Exporter(
            session = session,
            writerFactory = { Writer(ArrayList(), ArrayList()).also { w = it } },
            engine = Executors.newSingleThreadExecutor { r -> Thread(r).apply { isDaemon = true } },
            sourceFdFor = { 10 },
            sources = { mapOf("s1" to MediaSource("s1", "content://x/s1", "fp", SourceKind.MCRAW, Access.OK)) },
            fpsMeasured = { 30.0 },
            frameCount = { 8 },
            gradeFor = { store.get(it) },
            libraryGradeFor = { store.libraryGrade(it) },
            encoderFacts = { encoders },
            apiLevel = { 37 },
            projectStage = stage,
            converter = RgbToI420 { rgb, ww, hh -> RgbToI420Result(YuvConverter.toI420(rgb, ww, hh), false) },
        )
        val job = ExportJob(
            "j", "timeline", GradeK(), Target.MP4, State.QUEUED,
            timeline = TimelineRef.capture("T", p), settings = settings,
        )
        return Run(runBlocking { e.export(job, File(tmp.root, "t.mp4")) }, session, stage, w)
    }

    @Test
    fun an_hlg_project_exports_10_bit_hevc_with_bt2020_hlg_tags_through_the_one_hdr_output() {
        val store = store()
        val hlg = TimelineOutput(width = 4, height = 4, fps = 30, colorSpace = "rec2020", transfer = "hlg", hdr = true)
        // The user's MP4 settings say AVC 8-bit SDR: the delivery profile owns the range.
        val r = run(project(store, hlg), store, facts, ExportSettings())
        assertEquals(r.job.detail, State.DONE, r.job.state)
        val plan = r.writer!!.plan!!
        assertEquals("video/hevc", plan.mime)
        assertEquals(10, plan.bitDepth)
        assertEquals(2, plan.profile) // Main10
        assertEquals(ExportColorTags.Hlg, plan.colorTags) // BT2020 / limited / HLG
        assertTrue(r.writer.tenBitBuffer)
        val format = ExportFormats.video(plan, surface = false, p010 = true)
        assertEquals(EncoderFacts.P010, format.values[MediaFormat.KEY_COLOR_FORMAT])
        assertEquals(6, format.values[MediaFormat.KEY_COLOR_STANDARD])
        assertEquals(7, format.values[MediaFormat.KEY_COLOR_TRANSFER])
        assertEquals(2, format.values[MediaFormat.KEY_COLOR_RANGE])
        // No project grade, yet the stage ran once per frame at HLG with the clip's OpenDRT as the ONE output;
        // the clips rendered in the working space only (no clip-level output transform).
        assertEquals(0, r.session.displayRenders)
        assertEquals(0, r.stage.sdrCalls)
        assertEquals(4, r.stage.hdrCalls.size)
        r.stage.hdrCalls.forEach { (d, wire) ->
            assertEquals(HdrDelivery.HLG, d)
            assertEquals(1f, wire!![1]) // OpenDRT output mode (the native door runs it at Hlg1000)
        }
        // Every frame is a real 10-bit frame: mid signal grey -> Y = 64 + 876 * 0.5, neutral chroma.
        assertTrue(r.writer.frames8.isEmpty())
        assertEquals(4, r.writer.frames10.size)
        assertEquals(502, r.writer.frames10[0][0].toInt())
        assertEquals(512, r.writer.frames10[0][16].toInt())
    }

    @Test
    fun an_sdr_project_never_touches_the_hdr_path_and_an_hdr_project_never_silently_becomes_sdr() {
        val store = store()
        val sdr = run(project(store, TimelineOutput(width = 4, height = 4, fps = 30)), store, facts, ExportSettings())
        assertEquals(sdr.job.detail, State.DONE, sdr.job.state)
        assertFalse(sdr.writer!!.tenBitBuffer)
        assertTrue(sdr.writer.frames10.isEmpty())
        assertEquals(4, sdr.writer.frames8.size)
        assertEquals(ExportColorTags.SDR, sdr.writer.plan!!.colorTags)
        assertTrue(sdr.stage.hdrCalls.isEmpty())
        assertEquals(0, sdr.stage.sdrCalls) // no project grade: the pre-5.2 clip path, untouched
        assertEquals(4, sdr.session.displayRenders)
        // A PQ project on a device without a 10-bit HEVC encoder FAILS with the reason (the SDR fallback is
        // asked before queueing), never an 8-bit file wearing the wrong tags.
        val pq = TimelineOutput(width = 4, height = 4, fps = 30, colorSpace = "rec2020", transfer = "pq", hdr = true)
        val r = run(project(store, pq), store, facts.filter { it.mime == "video/avc" }, null)
        assertEquals(State.FAILED, r.job.state)
        assertTrue(r.job.detail, r.job.detail!!.contains("cannot encode the project's PQ delivery"))
        assertTrue(r.writer!!.frames8.isEmpty() && r.writer.frames10.isEmpty())
        assertFalse(HdrDelivery.deviceCanDeliver(HdrDelivery.PQ, ExportSettings(), 4, 4, 30.0, facts.filter { it.mime == "video/avc" }, 37))
        assertTrue(HdrDelivery.deviceCanDeliver(HdrDelivery.HLG, ExportSettings(), 4, 4, 30.0, facts, 37))
    }
}
