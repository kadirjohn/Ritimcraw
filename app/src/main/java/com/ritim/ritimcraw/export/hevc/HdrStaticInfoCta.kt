package com.ritim.ritimcraw.export.hevc

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * THE CTA-861.3 HDR Static Metadata Block, Type 1 — the 25-byte
 * LITTLE-ENDIAN blob Android's `MediaFormat.KEY_HDR_STATIC_INFO`
 * ("hdr-static-info") actually carries (BOARD 02, package E2 of
 * feat-hdr10-export; the research's §2.1 table, the AOSP
 * HDRStaticInfo struct — unit source, high confidence).
 *
 * WHY A SEPARATE FILE FROM [HdrStaticMetadata]: that model (E4,
 * commit 6d10d243) carries the ST 2086 mastering display as the
 * BIG-ENDIAN 24-byte mdcv body + 4-byte clli body — the layout of the
 * MP4 BOXES and the SEI payloads, which is correct for those carriers
 * and stays untouched (this task's rule: nothing in E4's behavior
 * changes). The Android ENCODER input is a DIFFERENT wire: CTA-861.3
 * Type 1, 25 bytes, LITTLE-ENDIAN, its own field set and its own
 * UNITS — E4's KDoc line "KEY_HDR_STATIC_INFO ... carries those 28
 * bytes" conflated the two (see docs/HDR10_AUDIT.md §3). This model
 * is the encoder-side truth; both are pinned by their own golden
 * vector tests.
 *
 * THE LAYOUT (CTA-861.3 Type 1; every field's unit from the standard):
 * <pre>
 *  offset  size  field                       unit / encoding
 *  0       1     descriptor ID               0x00 (static metadata Type 1)
 *  1       2     R x, R y                    xy × 50000, u16 LE
 *  5       2     G x, G y                    xy × 50000, u16 LE
 *  9       2     B x, B y                    xy × 50000, u16 LE
 *  13      2     white x, white y            xy × 50000, u16 LE
 *  17      2     max mastering luminance     1 cd/m²,   u16 LE
 *  19      2     min mastering luminance     0.0001 cd/m², u16 LE
 *  21      2     MaxCLL                      1 cd/m²,   u16 LE
 *  23      2     MaxFALL                     1 cd/m²,   u16 LE
 * </pre>
 *
 * THE UNIT TABLE (where the P0 bug candidate lives): the CTA blob's
 * min is 0.0001-nit units — 0.005 cd/m² encodes as 50 — while the MP4
 * mdcv box's min is 18.14 fixed point where the SAME 0.005 cd/m²
 * encodes as 82 (0.005 × 16384) and the research's writer suspect
 * multiplies the CTA code once more by 10000 (50 → 500000, i.e. a
 * 50-nit floor: the AOSP MPEG4Writer candidate, docs/HDR10_AUDIT.md
 * §3/§7). The three layers must be verified INDEPENDENTLY; this model
 * is the canonical SOURCE the encoder leg consumes, and the box/SEI
 * legs derive from [HdrStaticMetadata]'s own instances so the two can
 * never disagree about the mastering display's values.
 *
 * MAX LUMINANCE u16: the CTA ceiling is 65535 cd/m² — above PQ's
 * 10000-nit domain, so every representable peak fits. MIN u16 likewise
 * tops out at 6.5535 cd/m², far above any real mastering floor.
 *
 * MAXCLL/MAXFALL 0 = "unknown" (CTA-861.3's own reading), the pair
 * [HdrStaticMetadata.ContentLightLevel] already carries; a MEASURED
 * zero encodes the same bytes (that model's KDoc rule, unchanged).
 *
 * PURE: Android-free like every model in this package; the device leg
 * wraps [blob] in the ByteBuffer MediaFormat.setByteBuffer takes.
 */
object HdrStaticInfoCta {

    /** MediaFormat.KEY_HDR_STATIC_INFO's exact key string (android-34 jar, verified). */
    const val KEY_HDR_STATIC_INFO = "hdr-static-info"

    /** The Type 1 block's exact length: 1 + 24 = 25 bytes. */
    const val TYPE1_BYTES = 25

    /** The chromaticity scale: 1.0 = 50000 (CTA-861.3's own 1/50000 units). */
    const val CHROMA_SCALE = 50000

    /** Max mastering luminance unit: 1 cd/m². */
    const val MAX_LUMA_UNIT_NITS = 1.0

    /** Min mastering luminance unit: 0.0001 cd/m². */
    const val MIN_LUMA_UNIT_NITS = 0.0001

    /** Content light unit: 1 cd/m² (MaxCLL and MaxFALL both). */
    const val CLL_UNIT_NITS = 1.0

    /** The Type 1 descriptor ID byte (static HDR metadata). */
    const val DESCRIPTOR_ID = 0

    /**
     * The canonical metadata, in the CTA blob's OWN units (u16 codes),
     * so the canonical instances below are the bytes the encoder leg
     * writes, never a re-derivation through float arithmetic.
     */
    data class StaticInfo(
        val maxMasteringLuminanceCode: Int,
        val minMasteringLuminanceCode: Int,
        val maxCll: Int,
        val maxFall: Int,
    ) {
        init {
            require(maxMasteringLuminanceCode in 1..0xFFFF) {
                "max mastering luminance is a display peak in 1-nit units, 1..65535: $maxMasteringLuminanceCode"
            }
            require(minMasteringLuminanceCode in 0..0xFFFF) {
                "min mastering luminance must fit u16 (0.0001-nit units): $minMasteringLuminanceCode"
            }
            require(minMasteringLuminanceCode < maxMasteringLuminanceCode * 10_000) {
                "min (${minMasteringLuminanceNits} cd/m²) must be below max (${maxMasteringLuminanceNits} cd/m²)"
            }
            require(maxCll in 0..0xFFFF) { "MaxCLL must fit u16: $maxCll" }
            require(maxFall in 0..0xFFFF) { "MaxFALL must fit u16: $maxFall" }
        }

        /** The mastering peak in cd/m² (1-nit units decode). */
        val maxMasteringLuminanceNits: Double get() = maxMasteringLuminanceCode * MAX_LUMA_UNIT_NITS

        /** The mastering floor in cd/m² (0.0001-nit units decode). */
        val minMasteringLuminanceNits: Double get() = minMasteringLuminanceCode * MIN_LUMA_UNIT_NITS

        /**
         * The 25-byte Type 1 block, LITTLE-ENDIAN, in the field order
         * the standard fixes: descriptor 0, R, G, B, WP pairs, max,
         * min, MaxCLL, MaxFALL.
         */
        fun blob(display: MasteringDisplayCta): ByteArray {
            val out = ByteArray(TYPE1_BYTES)
            out[0] = DESCRIPTOR_ID.toByte()
            var i = 1
            for (p in listOf(display.r, display.g, display.b, display.white)) {
                i = writeU16Le(out, i, p.codeX)
                i = writeU16Le(out, i, p.codeY)
            }
            i = writeU16Le(out, i, maxMasteringLuminanceCode)
            i = writeU16Le(out, i, minMasteringLuminanceCode)
            i = writeU16Le(out, i, maxCll)
            writeU16Le(out, i, maxFall)
            return out
        }

        /**
         * BUG-07 (night 2026-11-29): the measurement-day seam — the SAME
         * blob with the CONTENT half (MaxCLL/MaxFALL) replaced by the
         * MEASURED pair. The canonical instances stay 0/0 (unknown — a
         * guessed number is banned); the day the MaxRGB reduction
         * produces real values, this overload builds the encoder's blob
         * from them in one call. Everything outside offsets 21..24 is
         * byte-identical to [blob] (the static half never re-derives).
         */
        fun blob(display: MasteringDisplayCta, maxCll: Int, maxFall: Int): ByteArray =
            copy(maxCll = maxCll, maxFall = maxFall).blob(display)

        companion object {
            /**
             * Parse the 25-byte Type 1 block's STATIC half (the
             * luminances and content light levels; the display pairs
             * come back through [MasteringDisplayCta.parse]). A wrong
             * length or a non-Type-1 descriptor byte is an error,
             * never a guess.
             */
            fun parse(bytes: ByteArray): StaticInfo {
                require(bytes.size == TYPE1_BYTES) {
                    "CTA-861.3 Type 1 block is $TYPE1_BYTES bytes, got ${bytes.size}"
                }
                require(bytes[0].toInt() == DESCRIPTOR_ID) {
                    "CTA-861.3 descriptor ID must be $DESCRIPTOR_ID (Type 1), got ${bytes[0]}"
                }
                fun u16(i: Int) = (bytes[i].toInt() and 0xFF) or ((bytes[i + 1].toInt() and 0xFF) shl 8)
                return StaticInfo(
                    maxMasteringLuminanceCode = u16(17),
                    minMasteringLuminanceCode = u16(19),
                    maxCll = u16(21),
                    maxFall = u16(23),
                )
            }
        }
    }

    /**
     * One CIE 1931 xy chromaticity, ALREADY ENCODED at CTA's 1/50000
     * scale (the wire's own precision). The canonical values below are
     * the ecosystem's codes, not re-derivations.
     */
    data class ChromaticityCta(val codeX: Int, val codeY: Int) {
        init {
            require(codeX in 0..0xFFFF && codeY in 0..0xFFFF) {
                "chromaticity codes must fit u16: ($codeX, $codeY)"
            }
        }

        /** The decoded x (display/log; re-encoding may differ by 1 ULP). */
        val x: Double get() = codeX / CHROMA_SCALE.toDouble()

        /** The decoded y (display/log). */
        val y: Double get() = codeY / CHROMA_SCALE.toDouble()
    }

    /**
     * The mastering display's color volume in CTA's OWN encoding:
     * three primaries and the white point at 1/50000 — the SAME
     * mastering display [HdrStaticMetadata.MasteringDisplay] describes
     * at its own 0.16 scale for the box/SEI carriers. The bridge
     * [fromMdcv] converts E4's instance; the canonical CTA instances
     * below are pinned directly.
     */
    data class MasteringDisplayCta(
        val r: ChromaticityCta,
        val g: ChromaticityCta,
        val b: ChromaticityCta,
        val white: ChromaticityCta,
    ) {
        /** The four pairs in the blob's R, G, B, WP order (tests/log). */
        val pairs: List<ChromaticityCta> get() = listOf(r, g, b, white)

        companion object {
            /**
             * Read the display pairs back out of a 25-byte Type 1 block
             * (the blob's first 16 payload bytes). A wrong length or
             * descriptor byte is an error, never a guess.
             */
            fun parse(bytes: ByteArray): MasteringDisplayCta {
                require(bytes.size == TYPE1_BYTES) {
                    "CTA-861.3 Type 1 block is $TYPE1_BYTES bytes, got ${bytes.size}"
                }
                require(bytes[0].toInt() == DESCRIPTOR_ID) {
                    "CTA-861.3 descriptor ID must be $DESCRIPTOR_ID (Type 1), got ${bytes[0]}"
                }
                fun u16(i: Int) = (bytes[i].toInt() and 0xFF) or ((bytes[i + 1].toInt() and 0xFF) shl 8)
                fun pair(i: Int) = ChromaticityCta(u16(i), u16(i + 2))
                return MasteringDisplayCta(pair(1), pair(5), pair(9), pair(13))
            }
        }
    }

    /**
     * The chromaticities the research's §2.1 table quotes for a
     * P3-D65 mastering target (the values a BT.2020-signal,
     * P3-limited grade like OpenDRT's HDR output carries): R (34000,
     * 16000), G (13250, 34500), B (7500, 3000), D65 white (15635,
     * 16450) — each pair already the ×50000 code, little-endian on the
     * wire.
     */
    val P3_D65 = MasteringDisplayCta(
        r = ChromaticityCta(34000, 16000),
        g = ChromaticityCta(13250, 34500),
        b = ChromaticityCta(7500, 3000),
        white = ChromaticityCta(15635, 16450),
    )

    /**
     * The BT.2020 mastering target the same table quotes: R (35400,
     * 14600), G (8500, 39850), B (6550, 2300), D65 white (15635,
     * 16450).
     */
    val BT2020_D65 = MasteringDisplayCta(
        r = ChromaticityCta(35400, 14600),
        g = ChromaticityCta(8500, 39850),
        b = ChromaticityCta(6550, 2300),
        white = ChromaticityCta(15635, 16450),
    )

    /**
     * THE canonical HDR10 static info for this task's v1 (the brief's
     * decision 3): a 1000-nit peak, the research's 0.005-nit floor
     * (code 50 — NOT a measured panel value, a declared mastering
     * target), P3-D65 mastering primaries (OpenDRT's HDR output is
     * P3-limited in a BT.2020 signal), and content light levels left
     * UNKNOWN until the measurement pass fills them (the measurement's
     * own honesty rule — never a guessed number).
     */
    val P3_D65_1000NITS = StaticInfo(
        maxMasteringLuminanceCode = 1000,
        minMasteringLuminanceCode = 50,
        maxCll = 0,
        maxFall = 0,
    )

    /**
     * [HdrStaticMetadata]'s canonical display converted to CTA's
     * encoding — the ONE canonical mastering model feeding BOTH
     * carriers (brief decision 6: a single canonical model produces
     * the SEI and the MP4 boxes AND the encoder blob). Returns the
     * CTA-encoded display and the CTA static info as a PAIR (the blob
     * call needs both); the conversion quantizes from E4's DECODED
     * doubles — at most 1 ULP of drift against a directly-pinned CTA
     * instance, which the bridge test pins.
     */
    fun fromMdcv(
        md: HdrStaticMetadata.MasteringDisplay,
        maxCll: Int,
        maxFall: Int,
    ): Pair<MasteringDisplayCta, StaticInfo> {
        // The max/min luminance units DIFFER between the carriers:
        // E4's 24.8 (256 = 1 nit) and 18.14 (16384 = 1 nit) become
        // CTA's 1-nit and 0.0001-nit codes. Both quantize HALF-UP from
        // the decoded nits so a round-trip through the models agrees.
        fun toCtaChroma(c: HdrStaticMetadata.CieChromaticity): ChromaticityCta {
            val x = Math.round(c.x * CHROMA_SCALE).toInt().coerceAtMost(0xFFFF)
            val y = Math.round(c.y * CHROMA_SCALE).toInt().coerceAtMost(0xFFFF)
            return ChromaticityCta(x, y)
        }
        val display = MasteringDisplayCta(
            r = toCtaChroma(md.primaries[0]),
            g = toCtaChroma(md.primaries[1]),
            b = toCtaChroma(md.primaries[2]),
            white = toCtaChroma(md.whitePoint),
        )
        val info = StaticInfo(
            maxMasteringLuminanceCode = Math.round(md.maxLuminanceNits / MAX_LUMA_UNIT_NITS).toInt(),
            minMasteringLuminanceCode = Math.round(md.minLuminanceNits / MIN_LUMA_UNIT_NITS).toInt(),
            maxCll = maxCll,
            maxFall = maxFall,
        )
        return display to info
    }

    // ---- encoding helpers (float -> code; the canonical instances never use them) ----

    /** Encode a chromaticity coordinate at 1/50000 (half-up, u16). */
    fun encodeChromaCode(value: Double): Int {
        require(value in 0.0..1.0) { "chromaticities live in [0, 1], got $value" }
        return Math.round(value * CHROMA_SCALE).toInt().coerceAtMost(0xFFFF)
    }

    /** Encode a max mastering luminance in cd/m² at 1-nit units (u16). */
    fun encodeMaxLumaCode(nits: Double): Int {
        require(nits >= 1.0) { "max mastering luminance is a u16 peak in 1-nit units, >= 1 cd/m², got $nits" }
        return Math.round(nits / MAX_LUMA_UNIT_NITS).toInt().coerceAtMost(0xFFFF)
    }

    /** Encode a min mastering luminance in cd/m² at 0.0001-nit units (u16). */
    fun encodeMinLumaCode(nits: Double): Int {
        require(nits >= 0.0) { "min mastering luminance cannot be negative: $nits" }
        return Math.round(nits / MIN_LUMA_UNIT_NITS).toInt().coerceAtMost(0xFFFF)
    }

    /**
     * THE encoder-leg payload: the 25-byte Type 1 blob for a canonical
     * [info] + [display], wrapped in the LITTLE-ENDIAN ByteBuffer
     * MediaFormat.setByteBuffer takes (position 0, limit 25 — the
     * buffer is ready to hand over, no rewind dance at the seam).
     */
    fun byteBuffer(display: MasteringDisplayCta, info: StaticInfo): ByteBuffer =
        ByteBuffer.wrap(info.blob(display)).order(ByteOrder.LITTLE_ENDIAN)

    // ---- u16 LE writer (Byte is signed on the JVM) ----

    private fun writeU16Le(out: ByteArray, at: Int, value: Int): Int {
        out[at] = (value and 0xFF).toByte()
        out[at + 1] = ((value ushr 8) and 0xFF).toByte()
        return at + 2
    }
}
