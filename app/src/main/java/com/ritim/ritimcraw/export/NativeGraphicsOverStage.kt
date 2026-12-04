package com.ritim.ritimcraw.export

import com.ritim.ritimcraw.engine.NativeSource

/**
 * One graphic for one output frame (WP 1.5): an sRGB-coded, PREMULTIPLIED RGBA8 bitmap
 * (`width * height * 4` bytes, tightly packed: the platform raster of a title) and its
 * canvas placement (top-left in canvas pixels, uniform [scale], opacity [alpha] 0..1).
 */
class GraphicsSprite(
    val rgbaPremul: ByteArray,
    val width: Int,
    val height: Int,
    val x: Float,
    val y: Float,
    val scale: Float = 1f,
    val alpha: Float = 1f,
)

/** The sprites over output frame [outputFrame], bottom to top (WP 5.3 titles fill it). */
fun interface GraphicsSpriteSource {
    fun spritesAt(outputFrame: Int): List<GraphicsSprite>
}

/**
 * WP 1.5: the [GraphicsOverStage] over the native CPU pass (core GraphicsOver, plan D4):
 * sprites composite in display light after the output transform, graphics white at
 * BT.2408 reference white (PQ signal [pqWhite], HLG signal [hlgWhite]; SDR 1.0).
 *
 * Created only for a plan with titles (WP 5.3, [TitleGraphicsSource]); every other export
 * passes null, so its delivery bytes are unchanged. A refused native call (sizes do not match) skips that
 * sprite and leaves the frame as it was.
 */
class NativeGraphicsOverStage(
    private val delivery: HdrDelivery,
    private val sprites: GraphicsSpriteSource,
    private val pqWhite: Float = PQ_GRAPHICS_WHITE,
    private val hlgWhite: Float = HLG_GRAPHICS_WHITE,
) : GraphicsOverStage {

    override fun applySdr(rgb: ByteArray, width: Int, height: Int, outputFrame: Int) {
        for (s in sprites.spritesAt(outputFrame)) {
            NativeSource.jniGraphicsOver8(
                rgb, width, height, TRANSFER_SDR_709,
                s.rgbaPremul, s.width, s.height, s.x, s.y, s.scale, s.alpha,
            )
        }
    }

    override fun applyHdr(rgb16: ShortArray, width: Int, height: Int, outputFrame: Int) {
        val transfer = when (delivery) {
            HdrDelivery.PQ -> TRANSFER_PQ
            HdrDelivery.HLG -> TRANSFER_HLG
            HdrDelivery.NONE -> return
        }
        for (s in sprites.spritesAt(outputFrame)) {
            NativeSource.jniGraphicsOver16(
                rgb16, width, height, transfer, PRIMARIES_709_TO_2020, pqWhite, hlgWhite,
                s.rgbaPremul, s.width, s.height, s.x, s.y, s.scale, s.alpha,
            )
        }
    }

    companion object {
        /** BT.2408 reference white (203 cd/m2) as signal levels (plan D4). */
        const val PQ_GRAPHICS_WHITE = 0.5806f
        const val HLG_GRAPHICS_WHITE = 0.75f

        // rawedit::DeliveryTransfer codes.
        private const val TRANSFER_SDR_709 = 0
        private const val TRANSFER_PQ = 2
        private const val TRANSFER_HLG = 3

        // jni_graphics.cpp primaries: 1 = Rec.709 -> Rec.2020 (the BT.2100 deliveries).
        private const val PRIMARIES_709_TO_2020 = 1
    }
}
