package com.ritim.ritimcraw.ui.timeline

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Fill
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.sp
import com.ritim.ritimcraw.data.text.StyledCue
import com.ritim.ritimcraw.data.text.SubtitleLayout
import kotlin.math.roundToInt

/**
 * The caption overlay over the timeline preview (F4-1, brif item 3's
 * "önizlemede canlı gösterim"): the cues visible at the playhead's
 * frame painted OVER the preview Image, in the PREVIEW UI LAYER —
 * never inside the GPU preview chain (the mission's rule: the shader
 * chain and its slots stay untouched; this is a Compose Canvas on top,
 * the same place the playhead line lives).
 *
 * WHAT YOU PREVIEW IS WHAT YOU EXPORT: the overlay draws through the
 * SAME [SubtitleLayout] rules the export's burn-in draws (line splits,
 * band anchors, box padding, the fraction-based size) — one rule set,
 * two consumers. The PIXEL fonts differ by necessity (the preview draws
 * in Compose space at the screen's density, the export at the output
 * frame's pixels; the size FRACTION is shared, so the caption occupies
 * the same share of the picture on both planes — the proportion is the
 * contract, not the raster).
 *
 * THE FITTED RECT: the captions belong to the MOVIE'S picture, so the
 * overlay sits inside the fitted rect of the given frame aspect, not the
 * whole box. Since WP 3.3 the timeline passes the PROJECT CANVAS size and
 * draws the overlay inside the canvas box (ProjectCanvasPreview), so the
 * fitted rect IS the canvas — where the export burns the captions in.
 */
@Composable
fun CaptionPreviewOverlay(
    /** The movie's whole cue track (every clip's cues, flattened). */
    cues: List<StyledCue>,
    /** The output frame index the playhead sits on (the plan's own answer). */
    frame: Int,
    /** The project's exact rate (WP 3.0) — the µs -> frame rule's timebase. */
    fps: com.ritim.ritimcraw.data.timeline.FrameRate,
    /** The preview frame's own width/height (the fitted rect's aspect source). */
    frameWidthPx: Int,
    frameHeightPx: Int,
    modifier: Modifier = Modifier,
) {
    val visible = remember(cues, frame, fps) {
        com.ritim.ritimcraw.data.text.SubtitleGrid.cuesAt(cues, frame, fps)
    }
    // Nothing showing: compose NOTHING (zero cost on frames without
    // captions — the common case).
    if (visible.isEmpty() || frameWidthPx <= 0 || frameHeightPx <= 0) return

    val textMeasurer = rememberTextMeasurer()
    Box(modifier = modifier.fillMaxSize()) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            // The fitted rect: the movie's picture inside this box,
            // centered, aspect-preserved (ContentScale.Fit's own math).
            val scale = minOf(size.width / frameWidthPx, size.height / frameHeightPx)
            val picW = frameWidthPx * scale
            val picH = frameHeightPx * scale
            val picLeft = (size.width - picW) / 2f
            val picTop = (size.height - picH) / 2f
            val pic = Rect(picLeft, picTop, picLeft + picW, picTop + picH)

            for (styled in visible) {
                drawCue(textMeasurer, styled, pic)
            }
        }
    }
}

/** One cue: the shared layout, then the box and the lines. */
private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawCue(
    textMeasurer: androidx.compose.ui.text.TextMeasurer,
    styled: StyledCue,
    pic: Rect,
) {
    val cueStyle = styled.style
    // The shared size fraction, resolved against the PICTURE's shorter
    // edge in THIS canvas (the export resolves the same fraction against
    // the output frame — the proportion contract).
    val fontSizePx = SubtitleLayout.fontSizePx(
        cueStyle, pic.width.roundToInt(), pic.height.roundToInt(),
    )
    val textStyle = TextStyle(fontSize = fontSizePx.sp)
    // The measure pass uses the SAME text style the draw pass draws —
    // Compose's own measurer, so the layout's widths match the raster.
    val lineHeight = (fontSizePx * 1.15f).roundToInt().coerceAtLeast(fontSizePx)
    val layout = SubtitleLayout.layout(
        styled = styled,
        frameW = pic.width.roundToInt(),
        frameH = pic.height.roundToInt(),
        fontSizePx = fontSizePx,
        lineHeightPx = lineHeight,
        measureText = { line ->
            textMeasurer.measure(line, textStyle).size.width
        },
    )
    // The layout's frame coordinates map into the fitted picture: the
    // layout already computed against pic's size, so the offset is the
    // picture's own origin (no further scaling).
    val origin = Offset(pic.left, pic.top)
    layout.boxRect?.let { box ->
        drawRoundRect(
            color = Color.Black.copy(alpha = cueStyle.backgroundAlpha),
            topLeft = origin + Offset(box.left.toFloat(), box.top.toFloat()),
            size = Size(
                (box.right - box.left).toFloat(),
                (box.bottom - box.top).toFloat(),
            ),
            cornerRadius = CornerRadius(pic.height * 0.01f, pic.height * 0.01f),
        )
    }
    val textColor = Color(cueStyle.colorArgb.toInt())
    layout.lines.forEachIndexed { i, line ->
        val text = textMeasurer.measure(line, textStyle)
        // Baseline: the layout seats the line's slot; the draw lands the
        // text's baseline at the slot's bottom minus the descent share
        // (the same arithmetic the Canvas adapter uses, in Compose units).
        val baseline = origin.y +
            layout.textTopPx + lineHeight * (i + 1) - (lineHeight - fontSizePx) / 2f - text.size.height * 0.18f
        drawText(
            textLayoutResult = text,
            color = textColor,
            topLeft = Offset(
                origin.x + layout.textLeftPx + (layout.lineWidthsPx[i] - text.size.width) / 2f,
                baseline - text.size.height,
            ),
        )
    }
}
