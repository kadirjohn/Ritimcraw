package com.ritim.ritimcraw.proxy

/**
 * The kind-routing [ProxyEncoder] (the 2026-11-28 MCRAW brief's own
 * architecture item 1): ONE encoder seam for the engine, ROUTED by the
 * build's signature kind —
 *  - [ProxySourceKind.ENCODED] -> the Media3 Transformer path
 *    ([ProxyTransformerEncoder]: hardware decode -> GLES downscale ->
 *    hardware HEVC);
 *  - [ProxySourceKind.MCRAW] -> the neutral develop proxy
 *    ([ProxyMcrawEncoder]: the GPU develop session + the proxy transfer +
 *    the encoder Surface — Media3 cannot carry an .mcraw, the owner's
 *    device finding).
 *
 * PURE ROUTING, JVM-tested: the router holds no state, makes no decision
 * beyond the kind dispatch, and resolves the delegate PER BUILD (the
 * factory's answer is not cached — the wiring side may hand out a fresh
 * adapter per call, the per-build fd discipline's own shape). The kind
 * comes from [ProxyBuildSpec.signature]'s own field, so the routing can
 * never disagree with the queue's identity (the signature IS the queued
 * key).
 *
 * A null factory answer fails the build honestly (the queue records the
 * reason; nothing is guessed, nothing is retried silently).
 */
class ProxyEncoderRouter(
    /** The delegate for one build kind; null = fail honestly. */
    private val encoderFor: (kind: ProxySourceKind) -> ProxyEncoder?,
) : ProxyEncoder {

    override fun run(
        spec: ProxyBuildSpec,
        handle: ProxyWriteHandle,
        onProgress: (framesDone: Long, framesTotal: Long) -> Unit,
        isCancelled: () -> Boolean,
        pacer: () -> Unit,
    ): ProxyEncodeResult {
        val kind = spec.signature.kind
        val delegate = encoderFor(kind)
            ?: return ProxyEncodeResult.Failed(
                "no encoder is wired for a ${kind.name} proxy build",
            )
        return delegate.run(spec, handle, onProgress, isCancelled, pacer)
    }
}
