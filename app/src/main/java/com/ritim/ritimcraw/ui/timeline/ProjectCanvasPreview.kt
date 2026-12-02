package com.ritim.ritimcraw.ui.timeline

import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.Paint
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import com.ritim.ritimcraw.data.timeline.CanvasSize
import com.ritim.ritimcraw.data.timeline.ClipTransform
import com.ritim.ritimcraw.data.timeline.SourceFrame
import com.ritim.ritimcraw.data.timeline.SourceOrientation
import com.ritim.ritimcraw.data.timeline.TransformMath
import com.ritim.ritimcraw.engine.PreviewFrame

/**
 * WP 3.3: the timeline preview draws the PROJECT CANVAS, not the raw
 * source frame (TL-P1's finding: the old `ContentScale.Fit` Image showed
 * the whole source while the export center-cropped it — the output crop
 * was invisible). The box takes the canvas' aspect (the export plan's
 * even-snapped output size) and fits the available region; inside it the
 * clip is drawn with the SAME [TransformMath.place] placement the export
 * samples, so letterbox / pillarbox / overflow crop look like the export.
 *
 * DRAWING: the frame bitmap goes through the platform canvas with the
 * placement's sourceToCanvas matrix and its source clip (the crop), with
 * bilinear filtering — the UI's GPU draw, no CPU resample, no per-frame
 * pixel buffer. The canvas area the clip does not cover stays black.
 *
 * ORIENTATION (the double-orientation guard): the preview sessions render
 * CONTAINER-UPRIGHT frames (the develop rotates by the metadata), so the
 * frame is passed as already carrying [metadataOrientationDeg]; only a
 * transform override would turn it further — never the metadata twice.
 *
 * [overlay] draws inside the canvas box (the caption overlay: captions
 * belong to the canvas, exactly where the export burns them in).
 *
 * Visually UNVERIFIED on a device (no device in this WP): see
 * docs/CLIP_TRANSFORM.md "Cihazda doğrulanacaklar".
 */
@Composable
fun ProjectCanvasPreview(
    frame: PreviewFrame?,
    canvas: CanvasSize,
    transform: ClipTransform,
    metadataOrientationDeg: Int,
    contentDescription: String,
    modifier: Modifier = Modifier,
    /**
     * (WP 3.2) A STILL clip's decoded bitmap: when non-null it is drawn
     * INSTEAD of [frame]. It is already upright (the decoder applied the
     * EXIF once), so [stillFrame] carries applied == metadata — only a
     * transform override turns it further.
     */
    still: Bitmap? = null,
    stillFrame: SourceFrame? = null,
    /** (WP 2.5) The project background (0xRRGGBB): the canvas' empty area, as the export fills it. */
    backgroundRgb: Int = 0x000000,
    overlay: @Composable BoxScope.() -> Unit = {},
) {
    Box(modifier = modifier, contentAlignment = Alignment.Center) {
        Box(
            modifier = Modifier
                .aspectRatio(canvas.aspect)
                .clipToBounds()
                .background(Color(0xFF000000L or (backgroundRgb.toLong() and 0xFFFFFFL)))
                .semantics { this.contentDescription = contentDescription },
        ) {
            if (still != null && stillFrame != null && !still.isRecycled) {
                PlacedBitmap(still, stillFrame, transform)
            } else if (frame != null && frame.width > 0 && frame.height > 0) {
                val bitmap = remember(frame) {
                    Bitmap.createBitmap(frame.argb, frame.width, frame.height, Bitmap.Config.ARGB_8888)
                }
                val orientation = SourceOrientation.fromDegrees(metadataOrientationDeg)
                PlacedBitmap(
                    bitmap,
                    SourceFrame(frame.width, frame.height, applied = orientation, metadata = orientation),
                    transform,
                )
            }
            overlay()
        }
    }
}

/** One bitmap placed on the canvas box by [TransformMath.place] (WP 3.3's draw, shared by video frames and stills). */
@Composable
private fun PlacedBitmap(bitmap: Bitmap, source: SourceFrame, transform: ClipTransform) {
    // Draw-time scratch: one Matrix/values/Paint per composable, not per frame.
    val matrix = remember { Matrix() }
    val values = remember { FloatArray(9) }
    val paint = remember { Paint(Paint.FILTER_BITMAP_FLAG) }
    Canvas(modifier = Modifier.fillMaxSize()) {
        val placement = TransformMath.place(
            transform,
            source,
            size.width.toDouble(),
            size.height.toDouble(),
        )
        placement.sourceToCanvas.toRowMajor3x3(values)
        matrix.setValues(values)
        val clip = placement.sourceClip
        drawIntoCanvas { c ->
            val nc = c.nativeCanvas
            val save = nc.save()
            nc.concat(matrix)
            nc.clipRect(
                clip.left.toFloat(), clip.top.toFloat(),
                clip.right.toFloat(), clip.bottom.toFloat(),
            )
            nc.drawBitmap(bitmap, 0f, 0f, paint)
            nc.restoreToCount(save)
        }
    }
}
