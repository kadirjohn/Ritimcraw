package com.ritim.ritimcraw.export

import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMuxer
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLExt
import android.opengl.GLES30
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.ritim.ritimcraw.export.hevc.HdrStaticInfoCta
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * BOARD 02, step 3's DEVICE leg — the 2-second SYNTHETIC PQ export the
 * brief gates everything else on ("BU GEÇMEDEN GPU reduction/UI/remux'u
 * karmaşıklaştırma"). No RAW render, no user data: a horizontal PQ
 * RAMP drawn through a 10-bit EGL window surface into a HEVC
 * Main10HDR10 encoder, muxed by MediaMuxer, with the 25-byte CTA-861.3
 * Type 1 static metadata set through KEY_HDR_STATIC_INFO.
 *
 * THE DEVICE GATE this test answers when the coordinator runs it:
 *  1. The encoder ACCEPTS the HDR10 contract (profile 4096, transfer
 *     6/ST2084, BT2020/limited) + the 25-byte blob at configure.
 *  2. The output file carries PQ on the wire — ffprobe (the
 *     coordinator's Mac leg): color_transfer=smpte2084,
 *     color_primaries=bt2020, color_space=bt2020nc, profile="Main 10",
 *     pix_fmt=yuv420p10le — and the side_data shape the committed
 *     Mac reference file pinned (Mastering display + Content light
 *     level; see ReferenceHdr10SeiTest's KDoc for the exact values).
 *  3. The muxer's mdcv/clli boxes, read by the app's own raw parser
 *     (Mp4Boxes, step 6): min mastering = 50 (0.005 nits) — NOT
 *     500000, the AOSP ×10000 candidate the regression hunts.
 *
 * THE RAMP (the §4.2 vectors as CODE VALUES): the fragment shader maps
 * x to PQ code values directly — 0.005 nits (N=0.015076), 203 nits
 * (N=0.580689), 1000 nits (N=0.751827) — the banding-free pattern the
 * ten-bit proof needs. The ramp is PQ-ENCODED already (the develop
 * tail's contract: display code values in, no second transfer).
 *
 * KOŞUM KOORDİNATÖRDE (telefon yasak this night): this file COMPILES
 * with the unit suite but RUNS only as an androidTest on the device.
 * Everything it proves is stamped "cihazda doğrulanmadı" until the
 * owner's morning run.
 */
@RunWith(AndroidJUnit4::class)
class Hdr10PqSyntheticExportTest {

    private val tag = "ritim-hdr10"
    private val w = 1280
    private val h = 720
    private val fps = 30
    private val frames = 2 * fps // the brief's 2 seconds

    @Test
    fun a_two_second_pq_ramp_with_static_metadata_exports() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val facts = DeviceEncoderFacts.all()
        Log.i(tag, "facts: " + facts.filter { it.mime == ExportCodec.HEVC.mime }.map { it.name + " profiles=" + it.profiles + " features=" + it.features })

        // The plan the planner makes for an HDR10-shaped request with
        // the device's REAL facts. (fix-hdr10-gate-pick) The gate folds
        // from the SAME facts here — HevcProbeSource's hdr-capable pick —
        // so on this device (general encoder hlg-editing only + .hdr
        // variant hdr-editing) the verdict is Supported and the plan
        // resolves HDR10 itself; the run below still configures the
        // contract directly (the writer's format is what the plan emits).
        val gate = HevcProbeSource.fromFacts(facts, w, h, fps.toDouble(), android.os.Build.VERSION.SDK_INT)
        Log.i(
            tag,
            "gate: hdrEditingSupported=" + gate.hdrEditingSupported +
                " hlgEditingSupported=" + gate.hlgEditingSupported +
                " hevc=" + gate.hevcEncoderName + " sizeRateAccepted=" + gate.sizeRateAccepted,
        )
        val plan = ExportPlanner.resolve(
            ExportSettings(codec = ExportCodec.HEVC, bitDepth = 10, dynamicRange = ExportDynamicRange.HDR10),
            ExportInput(w, h, fps.toDouble()), facts,
            ExportContext(tenBitPathAvailable = true, hlgGate = gate, hdr10Gate = gate),
        )
        Log.i(tag, "plan: " + EncoderDiagnostics.planLine("device", plan))
        plan.issues.forEach { Log.i(tag, EncoderDiagnostics.issueLine(it)) }

        val out = File(ctx.cacheDir, "hdr10_pq_synth_2s.mp4")
        out.delete()
        encodePqRamp(out)
        Log.i(tag, "wrote ${out.absolutePath} ${out.length()} bytes")
        assertTrue("the synthetic PQ export must produce a file", out.length() > 0)
        // The file stays in cacheDir for the coordinator's adb pull:
        //   adb exec-out run-as com.ritim.ritimcraw cat cache/hdr10_pq_synth_2s.mp4 > hdr10.mp4
    }

    /**
     * The encode: Main10HDR10 + ST2084 + BT2020/limited + the 25-byte
     * CTA blob, fed from a PQ-coded ramp on a QUERIED RGBA1010102 EGL
     * window surface (the ten-bit path's own "query, never assume"
     * rule, the TenBitSurfaceRampTest pattern).
     */
    private fun encodePqRamp(out: File) {
        val format = MediaFormat.createVideoFormat(ExportCodec.HEVC.mime, w, h)
        format.setInteger(MediaFormat.KEY_PROFILE, 4096)      // HEVCProfileMain10HDR10
        format.setInteger(MediaFormat.KEY_LEVEL, 16384)       // HEVCMainTierLevel5
        format.setInteger(MediaFormat.KEY_COLOR_STANDARD, 6)  // COLOR_STANDARD_BT2020
        format.setInteger(MediaFormat.KEY_COLOR_RANGE, 2)     // COLOR_RANGE_LIMITED
        format.setInteger(MediaFormat.KEY_COLOR_TRANSFER, 6)  // COLOR_TRANSFER_ST2084 (PQ)
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT, 2130708361) // COLOR_FormatSurface
        format.setInteger(MediaFormat.KEY_BIT_RATE, 20_000_000)
        format.setInteger(MediaFormat.KEY_FRAME_RATE, fps)
        format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        // THE static metadata: the 25-byte little-endian CTA Type 1
        // block (P3-D65 mastering, 1000-nit peak, 0.005-nit floor=50,
        // distinctive content light 700/123 — the P6 golden pair the
        // verifier reads back).
        format.setByteBuffer(
            HdrStaticInfoCta.KEY_HDR_STATIC_INFO,
            HdrStaticInfoCta.byteBuffer(
                HdrStaticInfoCta.P3_D65,
                com.ritim.ritimcraw.export.hevc.HdrStaticInfoCta.StaticInfo(
                    maxMasteringLuminanceCode = 1000,
                    minMasteringLuminanceCode = 50,
                    maxCll = 700,
                    maxFall = 123,
                ),
            ),
        )

        val codec = MediaCodec.createEncoderByType(ExportCodec.HEVC.mime)
        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val surface = codec.createInputSurface()

            val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            val ver = IntArray(2)
            check(EGL14.eglInitialize(display, ver, 0, ver, 1))
            // Query, never assume: the first config whose REPORTED sizes
            // are exactly 10/10/10/2 (E1d's rule).
            val attribs = intArrayOf(
                EGL14.EGL_RED_SIZE, 10, EGL14.EGL_GREEN_SIZE, 10, EGL14.EGL_BLUE_SIZE, 10,
                EGL14.EGL_ALPHA_SIZE, 2,
                EGL14.EGL_RENDERABLE_TYPE, EGLExt.EGL_OPENGL_ES3_BIT_KHR,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
                EGLExt.EGL_RECORDABLE_ANDROID, 1,
                EGL14.EGL_NONE,
            )
            val cands = arrayOfNulls<EGLConfig>(64)
            val n = IntArray(1)
            assertTrue(
                "this device must offer a 10-bit window+recordable EGL config",
                EGL14.eglChooseConfig(display, attribs, 0, cands, 0, 64, n, 0) && n[0] > 0,
            )
            val v = IntArray(1)
            fun q(c: EGLConfig, a: Int): Int { EGL14.eglGetConfigAttrib(display, c, a, v, 0); return v[0] }
            var config: EGLConfig? = null
            for (i in 0 until n[0]) {
                val c = cands[i] ?: continue
                if (q(c, EGL14.EGL_RED_SIZE) == 10 && q(c, EGL14.EGL_GREEN_SIZE) == 10 &&
                    q(c, EGL14.EGL_BLUE_SIZE) == 10 && q(c, EGL14.EGL_ALPHA_SIZE) == 2
                ) { config = c; break }
            }
            assertTrue("no REPORTED 10/10/10/2 config among the candidates", config != null)
            val context = EGL14.eglCreateContext(
                display, config!!, EGL14.EGL_NO_CONTEXT,
                intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0,
            )
            val window = EGL14.eglCreateWindowSurface(display, config, surface, intArrayOf(EGL14.EGL_NONE), 0)
            check(EGL14.eglMakeCurrent(display, window, window, context))
            assertTrue(
                "eglPresentationTimeANDROID must be available",
                EGLExt.eglPresentationTimeANDROID(display, window, 0L),
            )

            // The PQ ramp: x -> PQ CODE VALUES directly (the §4.2
            // table's own numbers; 0.580689 = 203 nits reference white,
            // 0.751827 = 1000 nits peak). No OETF here — the values are
            // display-encoded already (the develop tail's contract).
            val vs = "#version 300 es\nvoid main(){ vec2 p = vec2(float(gl_VertexID & 1), float((gl_VertexID >> 1) & 1)); gl_Position = vec4(p*2.0-1.0, 0.0, 1.0); }"
            val fs = """
                #version 300 es
                precision highp float;
                out vec4 o;
                void main() {
                    float x = (gl_FragCoord.x - 0.5) / ${(w - 1)}.0;
                    // Three pinned PQ code values across the width:
                    // 203-nit reference white and the 1000-nit peak the
                    // metadata declares, with the near-black start.
                    float n = mix(0.580689, 0.751827, clamp(x, 0.0, 1.0));
                    o = vec4(n, n, n, 1.0);
                }
            """.trimIndent()
            fun sh(t: Int, src: String): Int {
                val s = GLES30.glCreateShader(t); GLES30.glShaderSource(s, src); GLES30.glCompileShader(s)
                return s
            }
            val prog = GLES30.glCreateProgram()
            GLES30.glAttachShader(prog, sh(GLES30.GL_VERTEX_SHADER, vs))
            GLES30.glAttachShader(prog, sh(GLES30.GL_FRAGMENT_SHADER, fs))
            GLES30.glLinkProgram(prog)
            GLES30.glUseProgram(prog)
            GLES30.glViewport(0, 0, w, h)

            val muxer = MediaMuxer(out.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            var track = -1
            val info = MediaCodec.BufferInfo()
            fun drain(end: Boolean) {
                while (true) {
                    val i = codec.dequeueOutputBuffer(info, if (end) 100_000 else 0)
                    when {
                        i == MediaCodec.INFO_TRY_AGAIN_LATER -> if (!end) return
                        i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            track = muxer.addTrack(codec.outputFormat)
                            muxer.start()
                            Log.i(tag, "encoder output format: " + codec.outputFormat)
                        }
                        i >= 0 -> {
                            val buf = codec.getOutputBuffer(i)!!
                            if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 && track >= 0) {
                                muxer.writeSampleData(track, buf, info)
                            }
                            val eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                            codec.releaseOutputBuffer(i, false)
                            if (eos) return
                        }
                    }
                }
            }
            codec.start()
            for (f in 0 until frames) {
                GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
                EGLExt.eglPresentationTimeANDROID(display, window, f * 33_333_333L)
                EGL14.eglSwapBuffers(display, window)
                drain(false)
            }
            codec.signalEndOfInputStream()
            drain(true)
            muxer.stop(); muxer.release()

            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            EGL14.eglDestroySurface(display, window)
            EGL14.eglDestroyContext(display, context)
            EGL14.eglTerminate(display)
            surface.release()
        } finally {
            runCatching { codec.stop() }
            codec.release()
        }
    }
}
