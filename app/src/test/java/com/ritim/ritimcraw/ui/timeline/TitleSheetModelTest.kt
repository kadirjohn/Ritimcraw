package com.ritim.ritimcraw.ui.timeline

import com.ritim.ritimcraw.data.project2.JsonValue
import com.ritim.ritimcraw.data.timeline.ClipKind
import com.ritim.ritimcraw.data.timeline.Easing
import com.ritim.ritimcraw.data.timeline.FrameRange
import com.ritim.ritimcraw.data.timeline.TimelineClip
import com.ritim.ritimcraw.data.timeline.TitleAlign
import com.ritim.ritimcraw.data.timeline.TitleAnimType
import com.ritim.ritimcraw.data.timeline.TitleAnimationWire
import com.ritim.ritimcraw.data.timeline.TitleStyleWire
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** WP 5.4 acceptance: the Title sheet's draft -> the clip's wire values (and back). */
class TitleSheetModelTest {

    private fun titleClip(style: JsonValue? = null) = TimelineClip(
        id = "c1",
        trackId = "t1",
        sourceId = null,
        sourceRange = FrameRange(0.0, 90.0),
        timelineRange = FrameRange(30.0, 120.0),
        text = "Title",
        kind = ClipKind.TEXT,
        titleStyle = style,
    )

    @Test
    fun draft_converts_to_wire_and_round_trips() {
        // An unknown key a newer build wrote must survive the sheet's edit.
        val clip = titleClip(JsonValue.Obj(mapOf("v" to JsonValue.Num("1"), "future" to JsonValue.Str("x"))))
        val d0 = TitleSheetModel.fromClip(clip, 30.0)

        // Untouched sheet: style keeps only the unknown key's object, animation stays absent.
        val untouched = TitleSheetModel.edit(clip, d0)
        assertNull(untouched.titleAnimation)
        assertEquals(JsonValue.Str("x"), (untouched.titleStyle as JsonValue.Obj)["future"])

        val d = d0.copy(
            text = "Merhaba\nRitimcraw",
            style = TitleSheetModel.withBox(
                TitleSheetModel.withStroke(d0.style.copy(fontFamily = "serif", weight = 400, align = TitleAlign.LEFT), true),
                true,
            ),
            enter = d0.enter.copy(type = TitleAnimType.LETTER_BY_LETTER, easing = Easing.LINEAR, staggerFrames = 3f),
            exit = d0.exit.copy(type = TitleAnimType.TYPEWRITER, cursor = true),
        )
        val e = TitleSheetModel.edit(clip, d)
        assertEquals("c1", e.clipId)
        assertEquals("Merhaba\nRitimcraw", e.text)

        val style = e.titleStyle as JsonValue.Obj
        assertEquals(JsonValue.Str("serif"), style["fontFamily"])
        assertEquals(JsonValue.Str("left"), style["align"])
        assertEquals(JsonValue.Str("x"), style["future"])
        assertEquals(d.style, TitleStyleWire.decode(e.titleStyle))

        val anim = TitleAnimationWire.decode(e.titleAnimation)
        assertEquals(TitleAnimType.LETTER_BY_LETTER, anim.enter?.type)
        assertEquals(15, anim.enter?.durationFrames) // 0.5 s at 30 fps
        assertEquals(Easing.LINEAR, anim.enter?.easing)
        assertEquals(3f, anim.enter?.staggerFrames)
        assertEquals(TitleAnimType.TYPEWRITER, anim.exit?.type)
        assertEquals(true, anim.exit?.cursor)

        // The applied clip reads back as the same draft.
        val applied = titleClip().copy(text = e.text, titleStyle = e.titleStyle, titleAnimation = e.titleAnimation)
        assertEquals(d, TitleSheetModel.fromClip(applied, 30.0))
    }
}
