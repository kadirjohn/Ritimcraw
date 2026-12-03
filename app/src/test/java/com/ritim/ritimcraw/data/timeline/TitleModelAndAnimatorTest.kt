package com.ritim.ritimcraw.data.timeline

import com.ritim.ritimcraw.data.Access
import com.ritim.ritimcraw.data.MediaSource
import com.ritim.ritimcraw.data.SourceKind
import com.ritim.ritimcraw.data.project2.JsonValue
import com.ritim.ritimcraw.data.project2.JsonValue.Arr
import com.ritim.ritimcraw.data.project2.JsonValue.Obj
import com.ritim.ritimcraw.data.project2.JsonValues
import com.ritim.ritimcraw.data.text.CueStyle
import com.ritim.ritimcraw.data.text.StyledCue
import com.ritim.ritimcraw.data.text.TextCue
import com.ritim.ritimcraw.fixtures.ProjectFixtures
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * WP 5.1 (feature expansion): focused unit tests for [TitleStyle], [TitleAnimation],
 * [TitleAnimator], lossless wire codecs, and [TimelineRenderPlan.titles] / [RenderPathSelector].
 */
class TitleModelAndAnimatorTest {

    @Test
    fun animator_enter_exit_states_grapheme_timing_and_typewriter() {
        val n = 60
        val dur = 20
        val fontPx = 100f
        val gCount = 5
        val eps = 1e-4f

        // Enter start (k = 0 -> e = 0.5/20 = 0.025 with LINEAR) and end (k = 20 -> e = 1) for every TitleAnimType.
        val e0 = 0.5f / dur
        val inv0 = 1f - e0
        for (type in TitleAnimType.entries) {
            val anim = TitleAnimation(
                enter = AnimSpec(type = type, durationFrames = dur, easing = Easing.LINEAR, cursor = true),
            )
            val start = TitleAnimator.evaluate(anim, k = 0, n = n, graphemeCount = gCount, fontPx = fontPx, fps = 30.0)
            val end = TitleAnimator.evaluate(anim, k = dur, n = n, graphemeCount = gCount, fontPx = fontPx, fps = 30.0)

            // Every type reaches full resting geometry/opacity once enter finishes.
            assertEquals("$type end alpha", 1f, end.alpha, eps)
            assertEquals("$type end tx", 0f, end.tx, eps)
            assertEquals("$type end ty", 0f, end.ty, eps)
            assertEquals("$type end scale", 1f, end.scale, eps)
            assertEquals("$type end blurPx", 0f, end.blurPx, eps)

            when (type) {
                TitleAnimType.NONE -> {
                    assertEquals(TitleFrameState.REST, start)
                    assertEquals(TitleFrameState.REST, end)
                }
                TitleAnimType.FADE -> assertEquals(e0, start.alpha, eps)
                TitleAnimType.BLUR -> {
                    assertEquals(e0, start.alpha, eps)
                    assertEquals(inv0 * 0.4f * fontPx, start.blurPx, eps)
                }
                TitleAnimType.SLIDE_UP -> assertEquals(+inv0 * 0.06f, start.ty, eps)
                TitleAnimType.SLIDE_DOWN -> assertEquals(-inv0 * 0.06f, start.ty, eps)
                TitleAnimType.SLIDE_LEFT -> assertEquals(+inv0 * 0.06f, start.tx, eps)
                TitleAnimType.SLIDE_RIGHT -> assertEquals(-inv0 * 0.06f, start.tx, eps)
                TitleAnimType.SCALE_UP -> assertEquals(0.6f + 0.4f * e0, start.scale, eps)
                TitleAnimType.SCALE_DOWN -> assertEquals(1.4f - 0.4f * e0, start.scale, eps)
                TitleAnimType.LETTER_BY_LETTER -> {
                    // glyphDur = max(1, 20 - 4*2) = 12; at k=0 only g=0 has started.
                    val ga = start.graphemeAlpha!!
                    val gdy = start.graphemeDy!!
                    assertEquals(gCount, ga.size)
                    assertEquals(0.5f / 12f, ga[0], eps)
                    assertEquals((1f - 0.5f / 12f) * 0.3f * fontPx, gdy[0], eps)
                    for (g in 1 until gCount) {
                        assertEquals(0f, ga[g], eps)
                        assertEquals(0.3f * fontPx, gdy[g], eps)
                    }
                    assertTrue(end.graphemeAlpha!!.all { kotlin.math.abs(it - 1f) < eps })
                    assertTrue(end.graphemeDy!!.all { kotlin.math.abs(it) < eps })
                }
                TitleAnimType.TYPEWRITER -> {
                    assertEquals(0, start.revealCount)
                    assertTrue(start.cursorOn)
                    assertEquals(gCount, end.revealCount)
                }
            }
        }

        // LETTER_BY_LETTER: staggered enter + reverse-order exit (last grapheme exits first).
        val letterAnim = TitleAnimation(
            enter = AnimSpec(TitleAnimType.LETTER_BY_LETTER, durationFrames = 20, easing = Easing.LINEAR, staggerFrames = 2f),
            exit = AnimSpec(TitleAnimType.LETTER_BY_LETTER, durationFrames = 20, easing = Easing.LINEAR, staggerFrames = 2f),
        )
        // Mid-enter k=6 (t=6.5): g=0 -> 6.5/12, g=2 -> 2.5/12, g=4 -> 0
        val midEnter = TitleAnimator.evaluate(letterAnim, k = 6, n = 60, graphemeCount = 5, fontPx = fontPx)
        assertEquals(6.5f / 12f, midEnter.graphemeAlpha!![0], eps)
        assertEquals(2.5f / 12f, midEnter.graphemeAlpha!![2], eps)
        assertEquals(0f, midEnter.graphemeAlpha!![4], eps)
        // First exit frame k=40 (rem=19.5): g=4 starts fading (11.5/12), g=0..3 still at 1.0.
        val startExit = TitleAnimator.evaluate(letterAnim, k = 40, n = 60, graphemeCount = 5, fontPx = fontPx)
        assertEquals(1f, startExit.graphemeAlpha!![0], eps)
        assertEquals(1f, startExit.graphemeAlpha!![3], eps)
        assertEquals(11.5f / 12f, startExit.graphemeAlpha!![4], eps)
        // Last frame k=59 (rem=0.5): g=1..4 gone, g=0 finishing fade (0.5/12).
        val endExit = TitleAnimator.evaluate(letterAnim, k = 59, n = 60, graphemeCount = 5, fontPx = fontPx)
        assertEquals(0.5f / 12f, endExit.graphemeAlpha!![0], eps)
        for (g in 1 until 5) assertEquals(0f, endExit.graphemeAlpha!![g], eps)

        // TYPEWRITER: reveal + 2 Hz blink (30 fps: 0.25s = 7.5 frames -> k=0 on, k=8 off, k=15 on) + reverse erase exit.
        val twAnim = TitleAnimation(
            enter = AnimSpec(TitleAnimType.TYPEWRITER, durationFrames = 20, easing = Easing.LINEAR, cursor = true),
            exit = AnimSpec(TitleAnimType.TYPEWRITER, durationFrames = 20, easing = Easing.LINEAR, cursor = true),
        )
        assertEquals(2, TitleAnimator.evaluate(twAnim, k = 10, n = 60, graphemeCount = 5, fontPx = fontPx, fps = 30.0).revealCount)
        assertTrue(TitleAnimator.evaluate(twAnim, k = 0, n = 60, graphemeCount = 5, fontPx = fontPx, fps = 30.0).cursorOn)
        assertFalse(TitleAnimator.evaluate(twAnim, k = 8, n = 60, graphemeCount = 5, fontPx = fontPx, fps = 30.0).cursorOn)
        assertTrue(TitleAnimator.evaluate(twAnim, k = 15, n = 60, graphemeCount = 5, fontPx = fontPx, fps = 30.0).cursorOn)
        assertEquals(2, TitleAnimator.evaluate(twAnim, k = 49, n = 60, graphemeCount = 5, fontPx = fontPx, fps = 30.0).revealCount)
        assertEquals(0, TitleAnimator.evaluate(twAnim, k = 59, n = 60, graphemeCount = 5, fontPx = fontPx, fps = 30.0).revealCount)

        // Overlapping enter & exit with same type obeys v = min(e, x).
        val overlap = TitleAnimation(
            enter = AnimSpec(TitleAnimType.FADE, durationFrames = 15, easing = Easing.LINEAR),
            exit = AnimSpec(TitleAnimType.FADE, durationFrames = 15, easing = Easing.LINEAR),
        )
        // n=20, k=10 -> t=10.5 (e=10.5/15=0.7), rem=9.5 (x=9.5/15) -> min(e, x) = x.
        assertEquals(9.5f / 15f, TitleAnimator.evaluate(overlap, k = 10, n = 20, graphemeCount = 5, fontPx = fontPx).alpha, eps)
    }

    @Test
    fun wire_round_trip_and_default_omission() {
        // Defaults encode to null and stay absent from serialized clip JSON.
        assertNull(TitleStyleWire.encode(TitleStyle.DEFAULT))
        assertNull(TitleAnimationWire.encode(TitleAnimation.NONE))
        assertNull(TitleAnimationWire.encode(TitleAnimation(enter = AnimSpec(TitleAnimType.NONE, 10))))

        val style = TitleStyle(
            fontFamily = "serif",
            weight = 500,
            italic = true,
            sizeFraction = 0.11f,
            colorSrgb = 0xFFFFD700,
            letterSpacingEm = 0.05f,
            lineHeight = 1.3f,
            align = TitleAlign.RIGHT,
            maxWidthFraction = 0.65f,
            position = NormPoint(0.25, 0.8),
            stroke = StrokeSpec(widthEm = 0.08f, colorSrgb = 0xFF112233),
            shadow = ShadowSpec(dxEm = 0.04f, dyEm = 0.06f, blurEm = 0.15f, colorSrgb = 0x80000000),
            box = BoxSpec(colorSrgb = 0xCC101010, paddingEm = 0.4f, cornerEm = 0.25f),
        )
        val animation = TitleAnimation(
            enter = AnimSpec(TitleAnimType.LETTER_BY_LETTER, durationFrames = 18, easing = Easing.SMOOTH, staggerFrames = 1.5f),
            exit = AnimSpec(TitleAnimType.TYPEWRITER, durationFrames = 12, easing = Easing.LINEAR, cursor = true),
        )

        // Unknown keys from a newer build survive encode(previous = ...) unchanged.
        val priorStyle = JsonValues.parse("""{"v":1,"futureStyleFlag":true,"stroke":{"futureCap":"round"}}""")
        val priorAnim = JsonValues.parse("""{"v":1,"futureAnim":42,"enter":{"futureMode":"word"}}""")
        val encodedStyle = TitleStyleWire.encode(style, priorStyle)!!
        val encodedAnim = TitleAnimationWire.encode(animation, priorAnim)!!
        assertEquals(style, TitleStyleWire.decode(encodedStyle))
        assertEquals(animation, TitleAnimationWire.decode(encodedAnim))
        assertEquals(JsonValue.Bool(true), (encodedStyle as Obj)["futureStyleFlag"])
        assertEquals(JsonValue.Str("round"), ((encodedStyle["stroke"] as Obj)["futureCap"]))
        assertEquals(JsonValue.Num.of(42), (encodedAnim as Obj)["futureAnim"])
        assertEquals(JsonValue.Str("word"), ((encodedAnim["enter"] as Obj)["futureMode"]))

        // Full TimelineProject wire round-trip: styled title carries fields; plain clip omits both.
        val project = TimelineProject(
            tracks = ProjectFixtures.tracks(),
            clips = listOf(
                ProjectFixtures.clip("v1", timelineStart = 0.0, duration = 90.0),
                TimelineClip(
                    id = "t-styled",
                    trackId = ProjectFixtures.X1,
                    sourceRange = FrameRange(0.0, 60.0),
                    timelineRange = FrameRange(10.0, 70.0),
                    text = "Ritimcraw",
                    kind = ClipKind.TEXT,
                    titleStyle = encodedStyle,
                    titleAnimation = encodedAnim,
                ),
                TimelineClip(
                    id = "t-plain",
                    trackId = ProjectFixtures.X1,
                    sourceRange = FrameRange(0.0, 20.0),
                    timelineRange = FrameRange(70.0, 90.0),
                    text = "Plain",
                    kind = ClipKind.TEXT,
                ),
            ),
        )
        val section = TimelineWire.encodeSection(project)
        val decoded = TimelineWire.decodeSection(section)
        assertTrue(decoded.issues.isEmpty())
        assertEquals(project, decoded.project)

        val clipRows = (section["clips"] as Arr).items.map { it as Obj }
        assertFalse("video clip omits titleStyle", "titleStyle" in clipRows[0].fields)
        assertFalse("video clip omits titleAnimation", "titleAnimation" in clipRows[0].fields)
        assertNotNull(clipRows[1]["titleStyle"])
        assertNotNull(clipRows[1]["titleAnimation"])
        assertFalse("plain title omits titleStyle", "titleStyle" in clipRows[2].fields)
        assertFalse("plain title omits titleAnimation", "titleAnimation" in clipRows[2].fields)
    }

    @Test
    fun render_plan_titles_selector_and_title_edits() {
        val sources = mapOf(
            "src-v" to MediaSource("src-v", "content://x/v", "fp-v", SourceKind.MCRAW, Access.OK),
        )
        val facts = TimelineSourceFacts(sources, { 30.0 }, { 300 })

        // Captions live on VIDEO clips (subtitleCues) — even with an empty TEXT track they stay LEGACY.
        val captionProject = TimelineProject(
            tracks = ProjectFixtures.tracks(),
            clips = listOf(
                ProjectFixtures.clip("v", sourceId = "src-v", timelineStart = 0.0, duration = 90.0).copy(
                    subtitleCues = listOf(StyledCue(TextCue(0L, 1_000_000L, "Caption", "Caption", null), CueStyle.DEFAULT)),
                ),
            ),
        )
        assertEquals(RenderPath.LEGACY, RenderPathSelector.select(captionProject))
        assertTrue(TimelineRenderPlan.build(captionProject, facts).titles.isEmpty())

        // Visible TEXT track with a title clip selects LAYERED and populates TimelineRenderPlan.titles.
        val titled = ProjectFixtures.titleBase()
        assertEquals(RenderPath.LAYERED, RenderPathSelector.select(titled))
        val plan = TimelineRenderPlan.build(titled, facts)
        assertEquals(1, plan.titles.size)
        val span = plan.titles.single()
        assertEquals("title", span.clipId)
        assertEquals(15, span.outputStart)
        assertEquals(105, span.outputEnd)
        assertEquals(90, span.frameCount)
        assertEquals("Ritimcraw", span.text)
        assertEquals(0.1f, span.style.sizeFraction, 1e-6f)
        assertEquals(TitleAnimType.SLIDE_UP, span.animation.enter?.type)
        assertEquals(TitleAnimType.FADE, span.animation.exit?.type)
        assertTrue(plan.titlesAt(14).isEmpty())
        assertEquals(listOf(span), plan.titlesAt(15))
        assertEquals(0, span.localFrame(15))
        assertTrue(plan.titlesAt(105).isEmpty())

        // Hidden TEXT track falls back to LEGACY and produces no TitleSpans.
        val hiddenText = titled.copy(
            tracks = titled.tracks.map { if (it.kind == TrackKind.TEXT) it.copy(hidden = true) else it },
        )
        assertEquals(RenderPath.LEGACY, RenderPathSelector.select(hiddenText))
        assertTrue(TimelineRenderPlan.build(hiddenText, facts).titles.isEmpty())

        // UpdateTitleClip edit round-trips through apply + inverse cleanly.
        val newStyle = TitleStyleWire.encode(TitleStyle(weight = 900))
        val newAnim = TitleAnimationWire.encode(TitleAnimation(enter = AnimSpec(TitleAnimType.BLUR, 10)))
        val edit = TimelineEdit.UpdateTitleClip("title", "Updated", newStyle, newAnim)
        val edited = edit.apply(titled)
        assertEquals("Updated", edited.clip("title")!!.text)
        assertEquals(900, TitleStyleWire.decode(edited.clip("title")!!.titleStyle).weight)
        assertEquals(TitleAnimType.BLUR, TitleAnimationWire.decode(edited.clip("title")!!.titleAnimation).enter?.type)
        assertEquals(titled, edit.inverse(titled).apply(edited))
    }
}
