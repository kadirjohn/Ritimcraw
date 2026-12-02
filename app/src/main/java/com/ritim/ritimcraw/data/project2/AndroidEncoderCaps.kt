package com.ritim.ritimcraw.data.project2

import android.media.MediaCodecInfo
import android.media.MediaCodecList

/**
 * WP 2.4 · the device half of [EncoderCapabilityCheck]: every H.264 / HEVC
 * ENCODER in MediaCodecList (REGULAR_CODECS — hardware and software), read
 * through VideoCapabilities. Device-gated (MediaCodecList is not on the JVM);
 * the decisions on top are host-tested with fakes. Loaded once per process
 * (the list does not change); a failing query yields an empty list, which
 * the check reports as "unknown" (static limits only), never as "unsupported".
 *
 * Both orientations are tried: some encoders describe a landscape-only box.
 */
object AndroidEncoderCaps : EncoderCapsSource {

    private val cached: List<VideoEncoderCaps> by lazy { load() }

    override fun videoEncoders(): List<VideoEncoderCaps> = cached

    private fun load(): List<VideoEncoderCaps> = runCatching {
        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            .filter { it.isEncoder }
            .flatMap { info ->
                info.supportedTypes
                    .filter { it.lowercase() in EncoderCapabilityCheck.MIMES }
                    .mapNotNull { type ->
                        val vc = runCatching { info.getCapabilitiesForType(type).videoCapabilities }.getOrNull()
                        vc?.let { Device(type.lowercase(), it) }
                    }
            }
    }.getOrDefault(emptyList())

    private class Device(
        override val mime: String,
        private val vc: MediaCodecInfo.VideoCapabilities,
    ) : VideoEncoderCaps {
        override val widthAlignment: Int = runCatching { vc.widthAlignment }.getOrDefault(2)
        override val heightAlignment: Int = runCatching { vc.heightAlignment }.getOrDefault(2)

        override fun supportsSize(width: Int, height: Int): Boolean = runCatching {
            vc.isSizeSupported(width, height) || vc.isSizeSupported(height, width)
        }.getOrDefault(false)

        override fun supports(width: Int, height: Int, fps: Double): Boolean = runCatching {
            vc.areSizeAndRateSupported(width, height, fps) || vc.areSizeAndRateSupported(height, width, fps)
        }.getOrDefault(false)
    }
}
