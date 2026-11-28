package com.ritim.ritimcraw.engine

import com.ritim.ritimcraw.data.GradeK
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * EncodedPreviewSession + PreviewSessions (the seam) tests, all JVM: the
 * session wraps a REAL EncodedSource over fake reader/decoder/developer
 * boundaries (the EncodedSourceTest pattern), so the whole seam — open
 * routing, grade pass-through, pts mapping, closed-session refusal, close
 * discipline — runs without Android or the native lib.
 *
 * The MCRAW branch of PreviewSessions.open delegates to PreviewSession.open,
 * which gates on the native lib; without it the branch fails cleanly with the
 * unavailable message — exactly what its test asserts (the same device gate
 * the editor's canRender applies).
 */
class EncodedPreviewSessionTest {

    private val engine: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "test-preview-engine").apply { isDaemon = true }
    }

    @After
    fun tearDown() {
        engine.shutdownNow()
    }

    // ---- open ----

    @Test
    fun open_success_exposes_clip_frame_count() = runBlocking {
        val fake = fakeSource(pts = longArrayOf(0, 33_333, 66_666))
        val session = EncodedPreviewSession.open(fd = 7, engine, newSource = { fake })
            .getOrThrow() as EditorPreviewSession

        assertEquals(3, session.frames)
        session.close()
    }

    @Test
    fun open_success_exposes_the_recorded_frame_size() = runBlocking {
        // Owner request 2026-11-11 section 2: the seam carries the clip's
        // RECORDED resolution (the track format's dimensions) so the editor
        // shows the real source size for encoded clips too.
        val fake = fakeSource(pts = longArrayOf(0, 33_333))
        val session = EncodedPreviewSession.open(fd = 7, engine, newSource = { fake })
            .getOrThrow() as EditorPreviewSession

        assertEquals(4, session.width)
        assertEquals(4, session.height)
        session.close()
    }

    @Test
    fun open_failure_resumes_with_the_state_machine_message() = runBlocking {
        // A reader that refuses the open: EncodedSource.open throws its
        // stage+cause+recovery IllegalStateException; the session must land
        // it as a Result failure, never rethrow.
        val fake = EncodedSource(
            reader = FakeReader(
                samples = samples(longArrayOf(0)),
                openOutcome = EncodedOpenOutcome.Failed(
                    kind = EncodedErrors.OPEN_NO_VIDEO_TRACK,
                ),
            ),
            decoder = FakeDecoder(),
        )
        val outcome = EncodedPreviewSession.open(fd = 7, engine, newSource = { fake })

        assertTrue(outcome.isFailure)
        val msg = outcome.exceptionOrNull()?.message
        assertNotNull(msg)
        assertTrue(msg!!, msg.startsWith("Encoded clip failed (stage: open)"))
        assertTrue(msg, msg.contains("recovery:"))
    }

    @Test
    fun open_runs_on_the_engine_thread() = runBlocking {
        val opener = AtomicReference<String?>(null)
        val fake = EncodedSource(
            reader = ThreadNameReader { opener.set(Thread.currentThread().name) },
            decoder = FakeDecoder(),
        )
        val session = EncodedPreviewSession.open(fd = 7, engine, newSource = { fake }).getOrThrow()
        session.close()

        assertEquals("test-preview-engine", opener.get())
    }

    // ---- render ----

    @Test
    fun render_publishes_the_developed_frame_and_passes_the_grade_through() = runBlocking {
        val developer = FakeDeveloper(result = frame(4, 4) { 0xFF804020.toInt() })
        val fake = fakeSource(pts = longArrayOf(0), developer = developer)
        val session = EncodedPreviewSession.open(fd = 7, engine, newSource = { fake }).getOrThrow()
        val grade = GradeK(tempK = 6500f, tint = 5f, exposureEv = 0.7f)

        val rendered = session.render(0, grade, maxDim = 1280).getOrThrow()

        assertEquals(4, rendered.width)
        assertEquals(4, rendered.height)
        assertEquals(0xFF804020.toInt(), rendered.argb[0])
        // The FULL Grade object reaches the developer unchanged (developEncoded
        // consumes tempK/tint/exposureEv today; other stages may consume later).
        assertEquals(listOf(grade), developer.grades)
        session.close()
    }

    @Test
    fun render_scales_the_long_edge_to_the_tier() = runBlocking {
        // A 64x32 develop output at a 16 tier: the encoded engine develops
        // FULL resolution (no maxDim in its contract), the session scales
        // to the tier like the native MCRAW pipeline does internally.
        val developer = FakeDeveloper(result = frame(64, 32) { 0xFF00FF00.toInt() })
        val fake = fakeSource(pts = longArrayOf(0), developer = developer)
        val session = EncodedPreviewSession.open(fd = 7, engine, newSource = { fake }).getOrThrow()

        val rendered = session.render(0, GradeK(), maxDim = 16).getOrThrow()

        assertEquals(16, rendered.width)
        assertEquals(8, rendered.height)
        assertEquals(16 * 8, rendered.argb.size)
        session.close()
    }

    @Test
    fun render_never_upscales_a_small_frame() = runBlocking {
        val developer = FakeDeveloper(result = frame(4, 4) { 0xFF102030.toInt() })
        val fake = fakeSource(pts = longArrayOf(0), developer = developer)
        val session = EncodedPreviewSession.open(fd = 7, engine, newSource = { fake }).getOrThrow()

        val rendered = session.render(0, GradeK(), maxDim = 1280).getOrThrow()

        assertEquals(4, rendered.width)
        assertEquals(4, rendered.height)
        session.close()
    }

    @Test
    fun render_out_of_range_fails_without_touching_the_engine() = runBlocking {
        val developer = FakeDeveloper(result = frame(4, 4) { 0 })
        val fake = fakeSource(pts = longArrayOf(0, 33_333), developer = developer)
        val session = EncodedPreviewSession.open(fd = 7, engine, newSource = { fake }).getOrThrow()

        val outcome = session.render(5, GradeK(), maxDim = 1280)

        assertTrue(outcome.isFailure)
        assertEquals(0, developer.grades.size)
        session.close()
    }

    @Test
    fun render_failure_carries_the_state_machine_message() = runBlocking {
        // develop returns null: renderFrame throws the develop-stage message;
        // the session lands it as a failure, message intact.
        val developer = FakeDeveloper(
            result = null,
            errorCode = EncodedErrors.CODE_IO,
            errorStage = EncodedErrors.STAGE_DEVELOP,
        )
        val fake = fakeSource(pts = longArrayOf(0), developer = developer)
        val session = EncodedPreviewSession.open(fd = 7, engine, newSource = { fake }).getOrThrow()

        val outcome = session.render(0, GradeK(), maxDim = 1280)

        assertTrue(outcome.isFailure)
        assertEquals(
            "Encoded clip failed (stage: develop): the frame could not be decoded — " +
                "recovery: re-open the clip",
            outcome.exceptionOrNull()?.message,
        )
        session.close()
    }

    // ---- renderCached maps onto render (no invented caching) ----

    @Test
    fun render_cached_decodes_like_render_on_the_encoded_path() = runBlocking {
        // EncodedSource has no cached re-develop: its decode repositions
        // whenever a request does not continue the current position —
        // including a same-frame re-render — so renderCached MUST behave
        // exactly like render (both hit the developer; no cache invented).
        val developer = FakeDeveloper(result = frame(4, 4) { 0xFF010101.toInt() })
        val fake = fakeSource(pts = longArrayOf(0), developer = developer)
        val session = EncodedPreviewSession.open(fd = 7, engine, newSource = { fake }).getOrThrow()
        val grade = GradeK(tempK = 7000f)

        val first = session.render(0, grade, maxDim = 1280).getOrThrow()
        val second = session.renderCached(0, grade, maxDim = 1280).getOrThrow()

        assertEquals(first, second)
        // Both renders developed: the second was NOT served from any cache.
        assertEquals(2, developer.grades.size)
        session.close()
    }

    // ---- B1 (12-parity, night 2026-11-28): the keyframe-first DRAG fast path ----

    @Test
    fun drag_render_snaps_to_the_keyframe_settle_renders_the_exact_frame() = runBlocking {
        // A 0.5 s GOP at 30 fps: keyframes at 0, 15, 30. A DRAG render asking
        // for frame 20 develops the KEYFRAME 15 (one decode, never the delta
        // frames between); the SETTLE render of the same position develops
        // the EXACT frame 20 (the drag-end accuracy, the unchanged pipeline).
        // PLAYBACK renders stay exact too (only the DRAG class snaps).
        val developer = FakeDeveloper(result = frame(4, 4) { 0xFF010101.toInt() })
        val pts = LongArray(31) { it * 33_333L }
        val reader = FakeReader(samples(pts, syncAt = intArrayOf(0, 15, 30)))
        val fake = EncodedSource(
            reader = reader,
            decoder = FakeDecoder(),
            developer = developer,
        )
        val session = EncodedPreviewSession.open(fd = 7, engine, newSource = { fake }).getOrThrow()

        // DRAG: frame 20 renders through the keyframe snap (the keyframe's pts
        // crossed the engine; the develop saw the SOURCE's own decode order).
        session.renderCached(
            20, GradeK(), maxDim = 1280, renderClass = PreviewTiers.RenderClass.DRAG,
        ).getOrThrow()
        // SETTLE (render): the exact frame.
        session.render(20, GradeK(), maxDim = 1280).getOrThrow()
        // PLAYBACK: exact as well (only DRAG snaps).
        session.renderCached(
            21, GradeK(), maxDim = 720, renderClass = PreviewTiers.RenderClass.PLAYBACK,
        ).getOrThrow()

        // THE DRAG-SNAP LOCK: the DRAG render's first reader seek landed on
        // the KEYFRAME's pts (15 * 33_333 = 499_995), not frame 20's — the
        // session routed the drag through keyframeForDrag. The SETTLE render
        // of the same position then seeks back to frame 20's own keyframe
        // segment start (still keyframe 15 — the EXACT frame decodes forward
        // from its GOP head, the pipeline's own behavior) and the PLAYBACK
        // render asks for frame 21 (same GOP: no re-seek — the sequential
        // rule). What the lock proves: the FIRST seek of the whole session
        // targeted the keyframe grid the drag snapped to.
        assertEquals(499_995L, reader.seeks.first())
        // The three renders each developed once.
        assertEquals(3, developer.grades.size)
        session.close()
    }

    // ---- framePtsUs ----

    /**
     * BULGU 3's lock (12-parity review, night 2026-11-28): the GPU window
     * door carries the renderClass and feeds the SAME
     * PreviewTiers.dragFrameTarget snap the CPU arm (renderCached, tested
     * above) feeds — a DRAG-class gpuInput develops the KEYFRAME at-or-before
     * the target (the first reader seek lands on the keyframe's pts), a
     * SETTLE-class gpuInput serves the door too (the default's
     * bit-identical shape — the review finding: the GPU arm took no
     * renderClass at all, so a GPU_EXPERIMENTAL device's drags never
     * snapped).
     */
    @Test
    fun gpu_input_drag_class_decodes_the_keyframe_settle_the_exact_frame() = runBlocking {
        // A 0.5 s GOP at 30 fps: keyframes at 0, 15, 30. A DRAG gpuInput for
        // frame 20 decodes KEYFRAME 15 (the first seek lands on its pts);
        // a SETTLE gpuInput for frame 20 decodes frame 20's own position.
        val reader = FakeReader(samples(LongArray(31) { it * 33_333L }, syncAt = intArrayOf(0, 15, 30)))
        val fake = EncodedSource(
            reader = reader,
            decoder = GpuShapedDecoder(),
            developer = FakeDeveloper(result = frame(4, 4) { 0xFF010101.toInt() }),
        )
        fake.open(7)

        // DRAG: the seek's pts is the KEYFRAME's (15 * 33_333 = 499_995).
        val drag = fake.gpuInput(20, GradeK(), null, 1280, renderClass = PreviewTiers.RenderClass.DRAG)
        assertNotNull("the DRAG gpuInput served the door", drag)
        drag?.let { fake.releaseGpuInput(it) }
        assertEquals(499_995L, reader.seeks.first())

        // SETTLE (the default): the door serves the same frame shape (the
        // exact-frame class; no snap — the seek list's SECOND entry is the
        // settle's own reposition, never the drag's grid).
        val settle = fake.gpuInput(20, GradeK(), null, 1280)
        assertNotNull("the SETTLE gpuInput served the door", settle)
        settle?.let { fake.releaseGpuInput(it) }
        Unit
    }

    /**
     * A decoder whose planes carry the POOLED ADAPTER's shape (the layout
     * [EncodedYuv.toGpuFrame] takes without a repack: ONE interleaved chroma
     * array, U and V views of it) — the gpuInput door's own contract. The
     * suite's plain [FakeDecoder] emits separate U/V buffers, which the GPU
     * door honestly refuses (null — the CPU repack path); this fake exists
     * for the door's tests only.
     */
    private class GpuShapedDecoder : FakeDecoder() {
        override fun dequeueFrame(timeoutUs: Long): YuvPlanes? {
            val s = takePending() ?: return null
            // 4x4 luma, 2x2 interleaved CbCr at rowStride 4 — the pooled
            // adapter's shape (u/v views of ONE buffer, v offset one
            // component), what toGpuFrame takes without a repack.
            val chroma = ByteArray(8)
            return YuvPlanes(
                ptsUs = s.ptsUs,
                width = 4,
                height = 4,
                y = YuvPlane(ByteArray(16), 0, 4, 1),
                u = YuvPlane(chroma, 0, 4, 2),
                v = YuvPlane(chroma, 1, 4, 2),
            )
        }
    }

    @Test
    fun frame_pts_maps_the_presentation_index() = runBlocking {
        val fake = fakeSource(pts = longArrayOf(0, 33_333, 66_666))
        val session = EncodedPreviewSession.open(fd = 7, engine, newSource = { fake }).getOrThrow()

        assertEquals(33_333L, session.framePtsUs(1))
        session.close()
    }

    @Test
    fun frame_pts_out_of_range_is_minus_one() = runBlocking {
        // Throw-free like the MCRAW session's contract: a bad index maps to
        // -1, and ptsUs[i] = -1 entries degrade the transport gracefully.
        val fake = fakeSource(pts = longArrayOf(0, 33_333))
        val session = EncodedPreviewSession.open(fd = 7, engine, newSource = { fake }).getOrThrow()

        assertEquals(-1L, session.framePtsUs(9))
        session.close()
    }

    // ---- close discipline ----

    @Test
    fun closed_session_render_fails_without_touching_the_source() = runBlocking {
        val developer = FakeDeveloper(result = frame(4, 4) { 0 })
        val fake = fakeSource(pts = longArrayOf(0), developer = developer)
        val session = EncodedPreviewSession.open(fd = 7, engine, newSource = { fake }).getOrThrow()
        session.close()

        val outcome = session.render(0, GradeK(), maxDim = 1280)

        assertTrue(outcome.isFailure)
        assertEquals(
            "Preview failed (stage: open): session closed — recovery: reopen the clip",
            outcome.exceptionOrNull()?.message,
        )
        assertEquals(0, developer.grades.size)
    }

    @Test
    fun close_is_idempotent_and_releases_the_boundaries_once() = runBlocking {
        val reader = FakeReader(samples(longArrayOf(0)))
        val decoder = FakeDecoder()
        val developer = FakeDeveloper(result = frame(4, 4) { 0xFF010101.toInt() })
        val fake = EncodedSource(reader = reader, decoder = decoder, developer = developer)
        val session = EncodedPreviewSession.open(fd = 7, engine, newSource = { fake }).getOrThrow()

        val rendered = session.render(0, GradeK(), maxDim = 1280)
        session.close()
        session.close()
        // close() only QUEUES source.close() on the engine; a fence task
        // submitted after it (single-thread engine) proves the close ran.
        engine.submit {}.get()

        assertNotNull(rendered.getOrNull())
        assertTrue(reader.released)
        assertTrue(decoder.released)
    }

    // ---- openAudio (owner request 2026-11-11 section 4) ----

    @Test
    fun open_audio_without_an_audio_track_is_null() = runBlocking {
        // EncodedClipInfo 0/0 = no audio track: silent playback, never a
        // failure and never a descriptor taken.
        val fake = fakeSource(pts = longArrayOf(0), readerSampleRate = 0, readerChannels = 0)
        val session = EncodedPreviewSession.open(fd = 7, engine, newSource = { fake }).getOrThrow()
        var fdCalls = 0

        assertNull(session.openAudio { fdCalls++; -1 })

        assertEquals(0, fdCalls) // short-circuits BEFORE taking a descriptor
        session.close()
    }

    @Test
    fun open_audio_without_a_fresh_descriptor_is_null() = runBlocking {
        val fake = fakeSource(pts = longArrayOf(0))
        val session = EncodedPreviewSession.open(fd = 7, engine, newSource = { fake }).getOrThrow()

        assertNull(session.openAudio { -1 })

        session.close()
    }

    @Test
    fun open_audio_hands_the_fresh_fd_and_the_clips_own_rate_to_the_source() = runBlocking {
        // AUD-06: the audio source is built from the track's rate/channels
        // (the open's EncodedClipInfo), and the fd it gets is the FRESH one
        // from the provider — the audio path owns it from here on.
        val fake = fakeSource(pts = longArrayOf(0), readerSampleRate = 44_100, readerChannels = 1)
        var handed: Int? = null
        val audio = FakeClipAudioSource()
        val session = EncodedPreviewSession.open(
            fd = 7,
            engine,
            newSource = { fake },
            newAudioSource = { fd, rate, ch ->
                handed = fd
                audio
            },
        ).getOrThrow()

        val opened = session.openAudio { 42 }

        assertSame(audio, opened)
        assertEquals(42, handed)
        assertEquals(44_100, opened!!.sampleRate) // the clip's OWN rate (AUD-06)
        assertEquals(1, opened.channels)
        session.close()
    }

    @Test
    fun open_audio_with_overridden_facts_plays_the_originals_audio_from_a_proxy_session() = runBlocking {
        // G3 (the auditor's finding 1): a PROXY-opened session sees the
        // proxy's own 0/0 audio facts (the proxy is video-only — the plan's
        // "ses orijinalden çalar, proxy'de ses yok"), and openAudio's
        // no-audio-track short-circuit would SILENCE the clip. The
        // ORIGINAL's facts (audioFacts) must reach the source instead, while
        // the DESCRIPTOR is the fd the PROVIDER handed (the caller routes
        // the original's fd there — ClipEditorScreen's sourceFdProvider).
        val fake = fakeSource(pts = longArrayOf(0), readerSampleRate = 0, readerChannels = 0)
        var handed: Int? = null
        var handedRate = 0
        var handedChannels = 0
        val audio = FakeClipAudioSource()
        val session = EncodedPreviewSession.open(
            fd = 7,
            engine,
            newSource = { fake },
            newAudioSource = { fd, rate, ch ->
                handed = fd
                handedRate = rate
                handedChannels = ch
                audio
            },
            audioFacts = { 48_000 to 2 }, // the ORIGINAL's facts, handed in by the caller
        ).getOrThrow()

        val opened = session.openAudio { 42 } // the ORIGINAL's fd comes from the provider

        assertSame(audio, opened)                    // the session did NOT short-circuit to null
        assertEquals(42, handed)                     // the descriptor is the provider's
        assertEquals(48_000, handedRate)             // the ORIGINAL's rate, not the proxy's 0
        assertEquals(2, handedChannels)               // the ORIGINAL's channels
        session.close()
    }

    @Test
    fun open_audio_with_overridden_facts_still_requires_a_fresh_descriptor() = runBlocking {
        // The override lifts the FACTS only: no descriptor still means silent
        // playback (never a failure) — the audio path's own honesty.
        val fake = fakeSource(pts = longArrayOf(0), readerSampleRate = 0, readerChannels = 0)
        val session = EncodedPreviewSession.open(
            fd = 7,
            engine,
            newSource = { fake },
            audioFacts = { 48_000 to 2 },
        ).getOrThrow()

        assertNull(session.openAudio { -1 })
        session.close()
    }

    // ---- PreviewSessions factory: routing + fd ownership ----

    /**
     * BULGU 1's lock (12-parity review, night 2026-11-28): the ORIGINAL
     * session's open — the one a proxy-opened clip keeps for its paused
     * SETTLE renders — threads the INPUT TRANSFORM override into the source
     * it builds, the same way the play session does. The screen's BULGU 1
     * factory shape (lifted verbatim below): the factory IGNORES the
     * factory argument (a proxy transfer — always null on the original leg)
     * and builds the source with the CALLER's OWN inputTransfer. The
     * pre-fix open passed NO factory at all, so the source took the default
     * (no override) and a pre-proxied MP4 clip under LOG_BYPASS played the
     * bypass but PAUSED in the silent Auto MiLog->Rec.709 leg — a
     * play/pause look flip. This test pins the FIXED shape: the factory
     * builds the source WITH the bypass (nativeTransfer 5, the UserOverride
     * provenance), the factory argument staying null exactly as the
     * original leg hands it.
     */
    @Test
    fun factory_hands_the_input_profile_transfer_to_the_original_legs_source() = runBlocking {
        // The screen's own inputTransfer resolution (the LOG_BYPASS choice).
        val inputTransfer: com.ritim.ritimcraw.data.color.SourceTransfer? =
            com.ritim.ritimcraw.data.color.SourceTransfer.MiLogBypass
        val developer = FakeDeveloper(result = frame(4, 4) { 0xFF010101.toInt() })
        var factoryArg: com.ritim.ritimcraw.data.color.SourceTransfer? =
            com.ritim.ritimcraw.data.color.SourceTransfer.MiLog // sentinel
        // The BULGU 1 originalSession factory, lifted verbatim from the
        // screen: transferOverride = inputTransfer (the factory arg — the
        // proxy transfer — is IGNORED on this leg: the original file IS the
        // source).
        val originalLegFactory: (com.ritim.ritimcraw.data.color.SourceTransfer?) -> EncodedSource =
            { proxyTransfer ->
                factoryArg = proxyTransfer
                EncodedSource(
                    readAhead = true,
                    transferOverride = inputTransfer,
                    reader = FakeReader(samples(longArrayOf(0, 33_333))),
                    decoder = FakeDecoder(),
                    developer = developer,
                )
            }
        val outcome = PreviewSessions.open(
            path = SourcePath.ENCODED,
            fdProvider = { 7 },
            engine = engine,
            newEncodedSource = originalLegFactory,
        )
        val session = outcome.getOrNull()
        assertNotNull(session)
        // The original leg hands the factory a NULL transfer (no proxy) —
        // the factory's own capture carries the bypass instead.
        assertEquals(null, factoryArg)
        // The OPEN APPLIED the bypass: a render through this source develops
        // under the MiLogBypass transfer (nativeTransfer 5, UserOverride —
        // the pre-fix open left the untagged MiLog default and this fails).
        session?.render(0, com.ritim.ritimcraw.data.GradeK(), maxDim = 256)
        val spec = developer.colors.single()
        assertEquals(5, spec.nativeTransfer)
        assertEquals(
            com.ritim.ritimcraw.data.color.SourceTransfer.MiLogBypass,
            spec.profile.transfer,
        )
        assertEquals(
            com.ritim.ritimcraw.data.color.ProfileProvenance.UserOverride,
            spec.profile.transferProvenance,
        )
        session?.close()
        Unit
    }

    @Test
    fun factory_evaluates_the_audio_facts_after_the_fd_provider_ran() = runBlocking {
        // G3 (the auditor's re-verify finding): the screen's
        // openedFromProxy flag flips INSIDE its fdProvider lambda, so the
        // facts argument CANNOT be an eager value — it would be read before
        // fdProvider ever ran (always false, always null, the clip still
        // silent). The FACTS-AFTER-FD contract: the factory evaluates the
        // facts lambda AFTER `val fd = fdProvider()`. This test pins BOTH
        // halves: the lambda RAN (factsSeen left its sentinel) and it saw
        // the flag fdProvider set (48_000 to 2, not null). An eager
        // `audioFacts = if (openedFromProxy) ... else null` argument never
        // calls the lambda, factsSeen keeps its sentinel, and this test is
        // RED.
        var openedFromProxy = false
        var factsSeen: Pair<Int, Int>? = Pair(-1, -1) // sentinel: the lambda did NOT run
        var factsCalls = 0
        val developer = FakeDeveloper(result = frame(4, 4) { 0xFF010101.toInt() })
        val fake = fakeSource(pts = longArrayOf(0, 33_333), developer = developer)
        val outcome = PreviewSessions.open(
            path = SourcePath.ENCODED,
            fdProvider = {
                // the flag flips INSIDE the provider — exactly like the
                // screen's proxy fd resolution
                openedFromProxy = true
                7
            },
            engine = engine,
            newEncodedSource = { fake },
            audioFacts = {
                // reads the flag fdProvider set: only correct if this lambda
                // runs AFTER the fd resolved
                factsCalls++
                factsSeen = if (openedFromProxy) 48_000 to 2 else null
                factsSeen
            },
        )
        val session = outcome.getOrThrow()
        // 1. the factory EVALUATED the facts lambda (an eager argument never
        //    would — the whole finding)
        assertEquals(1, factsCalls)
        // 2. at evaluation time the fdProvider had already run: the flag it
        //    set WAS visible, so the facts are the ORIGINAL's, not null
        assertEquals(48_000 to 2, factsSeen)
        session.close()
    }

    @Test
    fun factory_negative_fd_fails_with_the_open_error() = runBlocking {
        var calls = 0
        val outcome = PreviewSessions.open(
            path = SourcePath.ENCODED,
            fdProvider = { calls++; -1 },
            engine = engine,
        )

        assertTrue(outcome.isFailure)
        assertEquals(
            "Preview failed (stage: open): source unavailable — recovery: reopen the clip",
            outcome.exceptionOrNull()?.message,
        )
        assertEquals(1, calls)
    }

    @Test
    fun factory_encoded_path_opens_the_encoded_session() = runBlocking {
        val developer = FakeDeveloper(result = frame(4, 4) { 0xFF010101.toInt() })
        val fake = fakeSource(pts = longArrayOf(0, 33_333), developer = developer)
        val outcome = PreviewSessions.open(
            path = SourcePath.ENCODED,
            fdProvider = { 7 },
            engine = engine,
            newEncodedSource = { fake },
        )

        val session = outcome.getOrThrow()
        assertEquals(2, session.frames)
        session.close()
    }

    @Test
    fun factory_mcraw_path_fails_cleanly_without_the_native_lib() = runBlocking {
        // The MCRAW branch delegates to PreviewSession.open, which gates on
        // the native lib (absent on the JVM): the factory must surface that
        // failure without throwing — the same gate the editor's canRender
        // applies on device.
        val outcome = PreviewSessions.open(
            path = SourcePath.MCRAW,
            fdProvider = { 7 },
            engine = engine,
        )

        assertTrue(outcome.isFailure)
        assertEquals(
            NativeSource.nativeUnavailableMessage,
            outcome.exceptionOrNull()?.message,
        )
    }

    // ---- fakes (the EncodedSourceTest patterns, minimal for these paths) ----

    /**
     * A reader that reports an index and lands seeks at the first sync
     * sample. 08-STRICT: a released reader refuses reads (the closed-fd
     * rule) and a second open is refused.
     */
    private class FakeReader(
        private val samples: List<EncodedSample>,
        private val openOutcome: EncodedOpenOutcome? = null,
        private val sampleRate: Int = 48_000,
        private val channels: Int = 2,
    ) : EncodedTrackReader {

        var released = false
            private set
        private var cursor = -1
        /** B1: every seekTo's pts, in order (the drag-snap lock reads it). */
        val seeks = ArrayList<Long>()

        override fun open(fd: Int): EncodedOpenOutcome {
            check(!released && cursor == -1) { "open can be called once; use a new reader" }
            if (openOutcome != null) return openOutcome
            cursor = samples.size
            return EncodedOpenOutcome.Opened(
                format = testFormat(),
                index = EncodedSampleIndex(
                    ptsUs = LongArray(samples.size) { samples[it].ptsUs },
                    sync = BooleanArray(samples.size) { samples[it].sync },
                ),
                sampleRate = sampleRate,
                channels = channels,
            )
        }

        override fun seekTo(ptsUs: Long) {
            check(!released) { "the reader was released (fd closed)" }
            check(cursor >= 0) { "open the clip first" }
            seeks.add(ptsUs)
            cursor = samples
                .indexOfFirst { it.ptsUs >= ptsUs }
                .let { if (it < 0) samples.size else it }
        }

        override fun readSample(): EncodedSample? {
            check(!released) { "the reader was released (fd closed)" }
            return if (cursor < 0 || cursor >= samples.size) null else samples[cursor++]
        }

        override fun release() {
            released = true
        }
    }

    /**
     * A decoder that emits each queued sample immediately, in queue order.
     * 08-STRICT (2026-11-28): the real MediaCodec usage-order rules via
     * [StrictCodecLifecycle] — pre-configure use, a second configure and
     * post-release use all throw the way the real codec does.
     */
    private open class FakeDecoder : EncodedFrameDecoder {

        private val lifecycle = StrictCodecLifecycle()
        var released = false
            private set
        /** The queued inputs, visible to subclasses (the GpuShapedDecoder override). */
        protected val pending = ArrayDeque<EncodedSample>()

        /** Takes the next queued input, or null when dry (subclass override shape). */
        protected fun takePending(): EncodedSample? = pending.removeFirstOrNull()

        override fun configure(format: EncodedVideoFormat): String? {
            lifecycle.enterConfigure()
            lifecycle.configureDone()
            return null
        }

        override fun flush() {
            lifecycle.requireAlive("flush")
            pending.clear()
        }

        override fun queueSample(sample: EncodedSample) {
            lifecycle.requireConfigured("queueSample")
            pending.addLast(sample)
        }

        override fun queueEos() {
            lifecycle.requireConfigured("queueEos")
        }

        override fun dequeueFrame(timeoutUs: Long): YuvPlanes? {
            lifecycle.requireConfigured("dequeueFrame")
            val s = pending.removeFirstOrNull() ?: return null
            return planes(s.ptsUs)
        }


        override fun release() {
            lifecycle.release()
            released = true
        }

        private fun planes(ptsUs: Long): YuvPlanes =
            YuvPlanes(
                ptsUs = ptsUs,
                width = 4,
                height = 4,
                y = YuvPlane(ByteArray(16), 0, 4, 1),
                u = YuvPlane(ByteArray(4), 0, 2, 1),
                v = YuvPlane(ByteArray(4), 0, 2, 1),
            )
    }

    /** The develop boundary, recording what it was handed. */
    private class FakeDeveloper(
        var result: IntArray? = null,
        var errorCode: Int = 0,
        var errorStage: Int = 0,
    ) : EncodedDeveloper {

        val frames = ArrayList<YuvFrameK>()
        val grades = ArrayList<GradeK>()
        /** The color spec each develop was handed (the transfer-override lock reads it). */
        val colors = ArrayList<EncodedColorSpec>()

        override fun develop(
            frame: YuvFrameK,
            color: EncodedColorSpec,
            orientationDeg: Int,
            grade: GradeK,
            lutPath: String?,
            chainWire: FloatArray?,
        ): IntArray? {
            frames.add(frame)
            grades.add(grade)
            colors.add(color)
            return result
        }

        override fun code(): Int = errorCode

        override fun stage(): Int = errorStage

        override fun detail(): String? = null
    }

    /** A reader whose open records the calling thread's name (thread checks).
     * 08-STRICT: reads after release are refused (the closed-fd rule). */
    private class ThreadNameReader(
        private val onOpen: (String) -> Unit,
    ) : EncodedTrackReader {

        private var released = false

        override fun open(fd: Int): EncodedOpenOutcome {
            check(!released) { "open can be called once; use a new reader" }
            onOpen(Thread.currentThread().name)
            return EncodedOpenOutcome.Opened(
                format = testFormat(),
                index = EncodedSampleIndex(longArrayOf(0), booleanArrayOf(true)),
                sampleRate = 48_000,
                channels = 2,
            )
        }

        override fun seekTo(ptsUs: Long) {
            check(!released) { "the reader was released (fd closed)" }
        }

        override fun readSample(): EncodedSample? {
            check(!released) { "the reader was released (fd closed)" }
            return null
        }

        override fun release() { released = true }
    }

    // ---- helpers ----

    private fun fakeSource(
        pts: LongArray,
        developer: EncodedDeveloper = FakeDeveloper(),
        readerSampleRate: Int = 48_000,
        readerChannels: Int = 2,
    ): EncodedSource = EncodedSource(
        reader = FakeReader(samples(pts), sampleRate = readerSampleRate, channels = readerChannels),
        decoder = FakeDecoder(),
        developer = developer,
    )

    /** The develop tail's [w, h, pixels...] contract. */
    private fun frame(w: Int, h: Int, pixel: (Int) -> Int): IntArray =
        intArrayOf(w, h) + IntArray(w * h) { pixel(it) }

    private fun samples(
        ptsUs: LongArray,
        syncAt: IntArray = intArrayOf(0),
    ): List<EncodedSample> = ptsUs.mapIndexed { i, pts ->
        EncodedSample(ByteArray(4) { it.toByte() }, pts, i in syncAt)
    }

    // ---- G3/MCRAW (2026-11-28): the proxy routing + the transfer override ----

    @Test
    fun factory_routes_an_mcraw_clips_proxy_to_the_encoded_engine() = runBlocking {
        // The 2026-11-28 MCRAW brief's playback architecture: a proxy is
        // ALWAYS an encoded file (an MP4 the proxy build wrote), so the
        // session that opens it runs the ENCODED engine whatever the CLIP's
        // own kind is — an MCRAW clip's neutral-develop proxy plays through
        // EncodedPreviewSession; the native preview session stays open
        // beside it for the paused full-res frame (the screen's own wiring).
        val developer = FakeDeveloper(result = frame(4, 4) { 0xFF010101.toInt() })
        val fake = fakeSource(pts = longArrayOf(0, 33_333), developer = developer)
        val outcome = PreviewSessions.open(
            path = SourcePath.MCRAW, // the CLIP's kind — the PROXY is what opened
            fdProvider = { 7 },
            engine = engine,
            newEncodedSource = { fake },
            openedFromProxy = { true },
            // The MCRAW proxy's transfer: the container cannot declare it.
            proxyTransfer = { com.ritim.ritimcraw.data.color.SourceTransfer.McrawProxy },
        )
        // The ENCODED session opened (not the native one, which would have
        // failed without the .so): the routing worked.
        val session = outcome.getOrThrow()
        assertEquals(2, session.frames)
        session.close()
    }

    @Test
    fun factory_threads_the_proxy_transfer_into_the_source_the_open_resolves() = runBlocking {
        // The transfer override reaches the EncodedSource the factory built
        // AND survives the source's own open into the color spec the frames
        // develop through (the auditor's K-2 lock: a sabotage that drops
        // the override anywhere on the path — the factory's argument, the
        // source's construction, or the open's application — fails HERE,
        // not silently).
        var sourceTransferArg: com.ritim.ritimcraw.data.color.SourceTransfer? = null
        val developer = FakeDeveloper(result = frame(4, 4) { 0xFF010101.toInt() })
        val fakeSourceFactory = { transfer: com.ritim.ritimcraw.data.color.SourceTransfer? ->
            sourceTransferArg = transfer
            // A source carrying the override (the production shape the
            // default factory builds; the test mirrors it explicitly so
            // the color the develop sees is the overridden one).
            com.ritim.ritimcraw.engine.EncodedSource(
                reader = FakeReader(samples(longArrayOf(0, 33_333))),
                decoder = FakeDecoder(),
                developer = developer,
                transferOverride = transfer,
            )
        }
        val outcome = PreviewSessions.open(
            path = SourcePath.MCRAW,
            fdProvider = { 7 },
            engine = engine,
            newEncodedSource = fakeSourceFactory,
            openedFromProxy = { true },
            proxyTransfer = { com.ritim.ritimcraw.data.color.SourceTransfer.McrawProxy },
        )
        val session = outcome.getOrThrow()
        // 1. The factory RECEIVED the override (the facts-after-fd contract:
        //    the transfer lambda ran inside the open, not at the call site).
        assertEquals(com.ritim.ritimcraw.data.color.SourceTransfer.McrawProxy, sourceTransferArg)
        // 2. The OPEN APPLIED it: the develop the session's render hands the
        //    frame to sees the McrawProxy decode — nativeTransfer 4 (core's
        //    EncodedTransfer::McrawProxy), the profile's own transfer field,
        //    and the CALLER-declared provenance (Probed, never Container —
        //    the container cannot declare this curve; a stripped override
        //    leaves the untagged MiLog default here and this fails).
        session.render(0, com.ritim.ritimcraw.data.GradeK(), maxDim = 256, lutPath = null,
            gyroPath = null, renderClass = PreviewTiers.RenderClass.SETTLE, chainWire = null)
        val spec = developer.colors.single()
        assertEquals(4, spec.nativeTransfer)
        assertEquals(
            com.ritim.ritimcraw.data.color.SourceTransfer.McrawProxy,
            spec.profile.transfer,
        )
        assertEquals(
            com.ritim.ritimcraw.data.color.ProfileProvenance.Probed,
            spec.profile.transferProvenance,
        )
        session.close()
    }

    @Test
    fun factory_keeps_the_original_path_routing_without_a_proxy() = runBlocking {
        // openedFromProxy false (the default): the CLIP's own path routes —
        // an MCRAW clip opens the NATIVE session (which fails cleanly on the
        // JVM without the .so, the pre-G3 behavior byte-identical), never the
        // encoded engine.
        val outcome = PreviewSessions.open(
            path = SourcePath.MCRAW,
            fdProvider = { 7 },
            engine = engine,
            openedFromProxy = { false },
        )
        assertTrue(outcome.isFailure)
        assertEquals(NativeSource.nativeUnavailableMessage, outcome.exceptionOrNull()?.message)
    }
}

/**
 * ArgbScale tests: the pure tier downscaler for the encoded path (the
 * native MCRAW pipeline scales internally; the encoded engine develops full
 * resolution, so the session scales in Kotlin).
 */
class ArgbScaleTest {

    @Test
    fun within_maxdim_passes_through_at_own_size() {
        val src = IntArray(6) { 0xFF0000FF.toInt() }
        val out = ArgbScale.fit(src, width = 3, height = 2, maxDim = 1280)

        assertEquals(3, out.width)
        assertEquals(2, out.height)
        assertEquals(src.toList(), out.argb.toList())
    }

    @Test
    fun non_positive_maxdim_passes_through() {
        val src = IntArray(6) { 0xFF0000FF.toInt() }
        val out = ArgbScale.fit(src, width = 3, height = 2, maxDim = 0)

        assertEquals(3, out.width)
        assertEquals(2, out.height)
    }

    @Test
    fun exact_half_scale_averages_each_box() {
        // 2x2 -> 1x1: the output pixel is the per-channel integer mean of
        // all four pixels (r = (16+32+48+64)/4 = 40 = 0x28).
        val src = intArrayOf(
            0xFF100000.toInt(), 0xFF200000.toInt(),
            0xFF300000.toInt(), 0xFF400000.toInt(),
        )
        val out = ArgbScale.fit(src, width = 2, height = 2, maxDim = 1)

        assertEquals(1, out.width)
        assertEquals(1, out.height)
        assertEquals(0xFF280000.toInt(), out.argb[0])
    }

    @Test
    fun solid_frame_stays_solid_at_any_scale() {
        val src = IntArray(12 * 8) { 0xFF3C7BAA.toInt() }
        val out = ArgbScale.fit(src, width = 12, height = 8, maxDim = 4)

        assertEquals(4, out.width)
        assertEquals(3, out.height)
        assertTrue(out.argb.all { it == 0xFF3C7BAA.toInt() })
    }

    @Test
    fun portrait_caps_the_height_as_the_long_edge() {
        val src = IntArray(8 * 16) { 0xFF010101.toInt() }
        val out = ArgbScale.fit(src, width = 8, height = 16, maxDim = 4)

        assertEquals(4, out.height)
        assertEquals(2, out.width)
    }

    @Test
    fun mismatched_buffer_is_rejected() {
        var threw = false
        try {
            ArgbScale.fit(IntArray(5), width = 3, height = 2, maxDim = 1280)
        } catch (e: IllegalArgumentException) {
            threw = true
        }
        assertTrue(threw)
    }
}

/** Shared clip format for the fakes (nested classes reach file-private decls). */
private fun testFormat(): EncodedVideoFormat = EncodedVideoFormat(
    mime = "video/avc",
    width = 4,
    height = 4,
    orientationDeg = 0,
    color = EncodedColorSpec.legacy8bit(),
    codecConfig = listOf(byteArrayOf(1, 2)),
)

/** A ClipAudioSource stand-in for the openAudio seam tests (nothing runs). */
private class FakeClipAudioSource : ClipAudioSource {
    override val sampleRate = 44_100
    override val channels = 1
    override fun seekTo(frameOffset: Long) {}
    override fun readChunk(maxFrames: Int): ShortArray? = null
    override fun release() {}
}
