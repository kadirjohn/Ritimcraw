package com.ritim.ritimcraw.update

import com.ritim.ritimcraw.data.project2.JsonValue
import com.ritim.ritimcraw.data.project2.JsonValues

/**
 * The `update.json` release asset (WP 12.1, F11).
 *
 * Shape (produced by the WP 12.2 release tool):
 * ```json
 * { "versionCode": 3, "versionName": "1.0", "minSdk": 34,
 *   "apkName": "Ritimcraw-1.0-arm64-v8a.apk",
 *   "apkSha256": "<64 hex>", "apkSize": 12345678,
 *   "signingCertSha256": ["<64 hex>"], "notes": "..." }
 * ```
 * Hex digests are normalised to lowercase without separators, so a
 * colon-separated fingerprint (`AB:CD:…`) is accepted too. Unknown fields
 * are ignored (forward compatible).
 */
data class UpdateManifest(
    val versionCode: Long,
    val versionName: String,
    val minSdk: Int,
    val apkName: String,
    val apkSha256: String,
    val apkSize: Long,
    val signingCertSha256: List<String>,
    val notes: String,
) {

    /** True when this release is strictly newer than [installedVersionCode]. */
    fun isNewerThan(installedVersionCode: Long): Boolean = versionCode > installedVersionCode

    /** True when the device can run this release at all. */
    fun supportsSdk(sdkInt: Int): Boolean = sdkInt >= minSdk

    companion object {
        const val ASSET_NAME = "update.json"

        private val APK_NAME = Regex("[A-Za-z0-9._-]{1,200}\\.apk")
        private val HEX64 = Regex("[0-9a-f]{64}")

        /** Lowercase hex without `:`/space separators, or null when not a SHA-256. */
        fun normalizeSha256(s: String): String? {
            val n = s.trim().removePrefix("sha256:").replace(":", "").replace(" ", "").lowercase()
            return if (HEX64.matches(n)) n else null
        }

        /** @throws UpdateException on malformed JSON or a missing/invalid field. */
        fun parse(json: String): UpdateManifest {
            val parsed = try {
                JsonValues.parse(json)
            } catch (e: IllegalArgumentException) {
                throw UpdateException("update.json: ${e.message}")
            }
            val root = parsed as? JsonValue.Obj ?: throw UpdateException("update.json: not an object")

            fun long(key: String): Long =
                (root[key] as? JsonValue.Num)?.asLong() ?: throw UpdateException("update.json: $key")

            fun str(key: String): String =
                (root[key] as? JsonValue.Str)?.value ?: throw UpdateException("update.json: $key")

            val versionCode = long("versionCode")
            val minSdk = long("minSdk")
            val apkSize = long("apkSize")
            val apkName = str("apkName")
            if (versionCode <= 0) throw UpdateException("update.json: versionCode")
            if (minSdk !in 1..1000) throw UpdateException("update.json: minSdk")
            if (apkSize <= 0) throw UpdateException("update.json: apkSize")
            if (!APK_NAME.matches(apkName)) throw UpdateException("update.json: apkName")
            val sha = normalizeSha256(str("apkSha256")) ?: throw UpdateException("update.json: apkSha256")
            val certs = (root["signingCertSha256"] as? JsonValue.Arr)?.items?.map {
                (it as? JsonValue.Str)?.value?.let(::normalizeSha256)
                    ?: throw UpdateException("update.json: signingCertSha256")
            } ?: throw UpdateException("update.json: signingCertSha256")
            if (certs.isEmpty()) throw UpdateException("update.json: signingCertSha256 empty")
            return UpdateManifest(
                versionCode = versionCode,
                versionName = str("versionName"),
                minSdk = minSdk.toInt(),
                apkName = apkName,
                apkSha256 = sha,
                apkSize = apkSize,
                signingCertSha256 = certs.distinct(),
                notes = (root["notes"] as? JsonValue.Str)?.value ?: "",
            )
        }
    }
}

/** Every recoverable updater failure; the message is for logs, not the user. */
class UpdateException(message: String, cause: Throwable? = null) : Exception(message, cause)
