package com.ritim.ritimcraw.export

import com.ritim.ritimcraw.data.AtomicFiles
import com.ritim.ritimcraw.data.JsonParser
import com.ritim.ritimcraw.data.ProjectJson
import java.io.File
import java.nio.charset.StandardCharsets

/**
 * WP 0.4 — the trial verdicts on disk: `files/device/encoder-trials.json`
 * ([at]), one entry per `codecName|fingerprint|intentHash|probeVersion`
 * ([key]). A ROM update changes the fingerprint and a probe change bumps
 * [EncoderTrialProbe.PROBE_VERSION], so stale verdicts are never read —
 * they simply stop matching. Transient fails (resource shortage, codec
 * reclaim) are NEVER stored: the next ask tries again.
 *
 * A file this build cannot read (another version, torn JSON) is treated
 * as empty — a lost cache costs one more trial, a misread one would offer
 * a broken option. Writes are tmp + fsync + atomic rename ([AtomicFiles]).
 */
class EncoderTrialStore(private val file: File, private val fingerprint: String) {

    private var loaded: MutableMap<String, TrialResult>? = null

    fun key(codecName: String, intent: TrialIntent): String =
        "$codecName|$fingerprint|${intent.hash()}|${EncoderTrialProbe.PROBE_VERSION}"

    @Synchronized
    fun get(codecName: String, intent: TrialIntent): TrialResult? = entries()[key(codecName, intent)]

    /** Stores [result] for [intent]; a transient fail is dropped (returns false). */
    @Synchronized
    fun put(intent: TrialIntent, result: TrialResult): Boolean {
        if (result is TrialResult.Fail && result.transient) return false
        val all = entries()
        all[key(result.codecName, intent)] = result
        file.parentFile?.mkdirs()
        AtomicFiles.writeText(file, render(all))
        return true
    }

    private fun entries(): MutableMap<String, TrialResult> =
        loaded ?: (if (file.exists()) runCatching { parse(file.readText(StandardCharsets.UTF_8)) }.getOrNull() else null)
            .orEmpty().toMutableMap().also { loaded = it }

    companion object {
        const val VERSION = 1

        /** The store file under the app's files dir. */
        fun at(filesDir: File): File = File(File(filesDir, "device"), "encoder-trials.json")

        fun render(all: Map<String, TrialResult>): String {
            val sb = StringBuilder("{\"v\":").append(VERSION).append(",\"trials\":{")
            all.entries.sortedBy { it.key }.forEachIndexed { i, (k, r) ->
                if (i > 0) sb.append(',')
                sb.append(ProjectJson.quote(k)).append(':')
                renderResult(sb, r)
            }
            return sb.append("}}").toString()
        }

        private fun renderResult(sb: StringBuilder, r: TrialResult) {
            sb.append("{\"codec\":").append(ProjectJson.quote(r.codecName))
            when (r) {
                is TrialResult.Pass -> {
                    sb.append(",\"pass\":true,\"bitDepth\":").append(r.decodedBitDepth)
                    sb.append(",\"cicp\":[").append(r.cicp.standard).append(',').append(r.cicp.transfer)
                        .append(',').append(r.cicp.range).append(']')
                    sb.append(",\"ramp\":").append(r.rampMonotonic).append(",\"ms\":").append(r.ms)
                    sb.append(",\"format\":{")
                    r.outFormat.entries.sortedBy { it.key }.forEachIndexed { i, (k, v) ->
                        if (i > 0) sb.append(',')
                        sb.append(ProjectJson.quote(k)).append(':').append(ProjectJson.quote(v))
                    }
                    sb.append('}')
                }
                is TrialResult.Fail -> {
                    sb.append(",\"pass\":false,\"stage\":").append(ProjectJson.quote(r.stage.name))
                    if (r.diagnostic != null) sb.append(",\"diagnostic\":").append(ProjectJson.quote(r.diagnostic))
                }
            }
            sb.append('}')
        }

        /** Null for anything this build cannot read verbatim. */
        fun parse(text: String): Map<String, TrialResult>? = try {
            val p = JsonParser(text)
            val root = p.parseValue() as? Map<*, *>
            if (!p.atEnd() || root == null || (root["v"] as? Double)?.toInt() != VERSION) {
                null
            } else {
                val trials = root["trials"] as? Map<*, *> ?: emptyMap<Any, Any>()
                trials.entries.associate { (k, v) -> (k as String) to parseResult(v as Map<*, *>) }
            }
        } catch (e: RuntimeException) {
            null
        }

        private fun parseResult(m: Map<*, *>): TrialResult {
            val codec = m["codec"] as String
            return if (m["pass"] as Boolean) {
                val c = (m["cicp"] as List<*>).map { (it as Double).toInt() }
                TrialResult.Pass(
                    codecName = codec,
                    outFormat = (m["format"] as Map<*, *>).entries.associate { (k, v) -> k as String to v as String },
                    decodedBitDepth = (m["bitDepth"] as Double).toInt(),
                    cicp = Cicp(c[0], c[1], c[2]),
                    rampMonotonic = m["ramp"] as Boolean,
                    ms = (m["ms"] as Double).toLong(),
                )
            } else {
                TrialResult.Fail(
                    codecName = codec,
                    stage = TrialResult.Stage.valueOf(m["stage"] as String),
                    diagnostic = m["diagnostic"] as? String,
                    transient = false,
                )
            }
        }
    }
}
