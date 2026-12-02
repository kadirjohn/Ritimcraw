package com.ritim.ritimcraw.data.timeline

/**
 * Sample index <-> microsecond time, the one contract the audio export
 * (WP 4.2: the AAC leg's presentation timestamps) and the realtime preview
 * clock (WP 4.4) share (docs/AUDIO_MIXER_CORE.md).
 *
 * THE RULE: a PTS is DERIVED from the integer sample index, never
 * accumulated. Sample k at rate R sits at `floor(k * 1_000_000 / R)` us past
 * the shared origin, so no rounding error can drift however long the movie
 * is (adding a rounded per-block duration to a running PTS does drift;
 * 1024 frames at 44.1 kHz are 23219.954... us, not 23219).
 *
 * OVERFLOW: `k * 1_000_000` leaves Long range at k ~ 9.2e12 samples; the
 * product is therefore never formed. k is split as `q * R + r` (floor
 * division, so negative indices stay mathematically floor) and
 * `floor(k * 1e6 / R) = q * 1e6 + floor(r * 1e6 / R)` with `r * 1e6 < R * 1e6`
 * comfortably inside Long for every real rate. The one remaining Long limit
 * is the RESULT (about 292,000 years of audio), checked rather than wrapped.
 */
object PcmTime {

    private const val MICROS_PER_SECOND = 1_000_000L

    /** `floor(sampleIndex * 1e6 / sampleRate)` microseconds (see the object KDoc). */
    fun ptsUs(sampleIndex: Long, sampleRate: Int): Long {
        require(sampleRate > 0) { "sample rate $sampleRate must be > 0 (AUD-06: never assumed)" }
        val rate = sampleRate.toLong()
        val q = Math.floorDiv(sampleIndex, rate)
        val r = Math.floorMod(sampleIndex, rate)
        return Math.addExact(
            Math.multiplyExact(q, MICROS_PER_SECOND),
            r * MICROS_PER_SECOND / rate,
        )
    }

    /**
     * The inverse used by seeks: the FIRST sample index whose PTS is at or
     * after [ptsUs] (`ceil(ptsUs * rate / 1e6)`), overflow-free by the same
     * split. `ptsUs(sampleIndexAtOrAfterUs(t, R), R) >= t` and the previous
     * sample's PTS is `< t` (pinned by test).
     */
    fun sampleIndexAtOrAfterUs(ptsUs: Long, sampleRate: Int): Long {
        require(sampleRate > 0) { "sample rate $sampleRate must be > 0 (AUD-06: never assumed)" }
        val rate = sampleRate.toLong()
        val q = Math.floorDiv(ptsUs, MICROS_PER_SECOND)
        val r = Math.floorMod(ptsUs, MICROS_PER_SECOND)
        // ceil(r * rate / 1e6); r < 1e6 and rate < 2^31, so the product fits.
        val frac = (r * rate + MICROS_PER_SECOND - 1) / MICROS_PER_SECOND
        return Math.addExact(Math.multiplyExact(q, rate), frac)
    }
}
