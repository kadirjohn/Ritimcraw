package com.ritim.ritimcraw.ml

import com.ritim.ritimcraw.data.project2.JsonValue
import com.ritim.ritimcraw.data.project2.JsonValues
import com.ritim.ritimcraw.update.UpdateManifest

/**
 * `manifest.json` inside a `.rmlp` model package (WP 11.2, F7).
 *
 * ```json
 * { "id": "nafnet-sidd-w32-v1", "name": "NAFNet SIDD width32", "version": "1",
 *   "license": "MIT", "sourceUrl": "https://…",
 *   "sha256": "<64 hex of model.tflite>",
 *   "input": [1, 256, 256, 3], "dtype": "float16", "domain": "srgb-0-1",
 *   "recommendedStrength": 0.7 }
 * ```
 * `sha256` is the digest of `model.tflite` in the same package; the package
 * file as a whole is pinned separately by [MlModelCatalog]. The checks match
 * what the native denoiser accepts (WP 11.1 `MlModelInfo`): NHWC RGB input
 * of one 256×256 tile, float16/float32, domain `srgb-0-1`. Unknown fields
 * are ignored (forward compatible).
 */
data class MlModelManifest(
    val id: String,
    val name: String,
    val version: String,
    val license: String,
    val sourceUrl: String,
    val sha256: String,
    val input: List<Int>,
    val dtype: String,
    val domain: String,
    val recommendedStrength: Float,
) {
    val tileW: Int get() = input[2]
    val tileH: Int get() = input[1]
    val fp16: Boolean get() = dtype == DTYPE_FP16

    companion object {
        const val FILE_NAME = "manifest.json"
        const val DTYPE_FP16 = "float16"
        const val DTYPE_FP32 = "float32"
        const val DOMAIN_SRGB = "srgb-0-1"

        /** Model ids double as directory names under `files/ml/`. */
        val ID = Regex("[a-z0-9][a-z0-9._-]{0,63}")
        val EXPECTED_INPUT = listOf(1, 256, 256, 3)

        /** @throws MlModelException on malformed JSON or a missing/invalid field. */
        fun parse(json: String): MlModelManifest {
            val parsed = try {
                JsonValues.parse(json)
            } catch (e: IllegalArgumentException) {
                throw MlModelException("manifest.json: ${e.message}")
            }
            val root = parsed as? JsonValue.Obj ?: throw MlModelException("manifest.json: not an object")

            fun str(key: String): String =
                (root[key] as? JsonValue.Str)?.value?.takeIf { it.isNotBlank() }
                    ?: throw MlModelException("manifest.json: $key")

            val id = str("id")
            if (!ID.matches(id)) throw MlModelException("manifest.json: id")
            val sha = UpdateManifest.normalizeSha256(str("sha256"))
                ?: throw MlModelException("manifest.json: sha256")
            val input = (root["input"] as? JsonValue.Arr)?.items?.map {
                (it as? JsonValue.Num)?.asLong()?.toInt() ?: throw MlModelException("manifest.json: input")
            } ?: throw MlModelException("manifest.json: input")
            if (input != EXPECTED_INPUT) throw MlModelException("manifest.json: input $input")
            val dtype = str("dtype")
            if (dtype != DTYPE_FP16 && dtype != DTYPE_FP32) throw MlModelException("manifest.json: dtype")
            val domain = str("domain")
            if (domain != DOMAIN_SRGB) throw MlModelException("manifest.json: domain")
            val strength = (root["recommendedStrength"] as? JsonValue.Num)?.asDouble()?.toFloat()
                ?: throw MlModelException("manifest.json: recommendedStrength")
            if (!(strength in 0f..1f)) throw MlModelException("manifest.json: recommendedStrength")
            val sourceUrl = str("sourceUrl")
            if (!sourceUrl.startsWith("https://")) throw MlModelException("manifest.json: sourceUrl")
            return MlModelManifest(
                id = id,
                name = str("name"),
                version = str("version"),
                license = str("license"),
                sourceUrl = sourceUrl,
                sha256 = sha,
                input = input,
                dtype = dtype,
                domain = domain,
                recommendedStrength = strength,
            )
        }
    }
}

/** Every recoverable model-package failure; the message is for logs and the error line. */
class MlModelException(message: String, cause: Throwable? = null) : Exception(message, cause)
