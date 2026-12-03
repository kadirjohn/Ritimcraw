package com.ritim.ritimcraw.update

import com.ritim.ritimcraw.data.project2.JsonValue
import com.ritim.ritimcraw.data.project2.JsonValues
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Which GitHub releases count (WP 12.1). */
enum class Channel { STABLE, PRERELEASE }

sealed interface CheckResult {
    data object UpToDate : CheckResult
    data class Available(val manifest: UpdateManifest, val assetUrl: String, val releaseTag: String) : CheckResult
    /** No request was (or may be) made before [resetAtMs] (epoch millis). */
    data class RateLimited(val resetAtMs: Long) : CheckResult
    data class Error(val reason: String) : CheckResult
}

/**
 * Asks GitHub for the newest release and reads its `update.json` asset
 * (WP 12.1, decision D14: only called on an explicit user action or opt-in
 * preference — never on its own).
 *
 * - STABLE: `GET /repos/{repo}/releases/latest` (GitHub excludes drafts and
 *   pre-releases there).
 * - PRERELEASE: `GET /repos/{repo}/releases?per_page=10`, the first non-draft
 *   entry that carries `update.json` (pre-releases included; GitHub lists
 *   newest first; data-only releases such as `ml-models` are skipped).
 * - `ETag` is cached per channel and sent as `If-None-Match`; a 304 reuses
 *   the cached body.
 * - Rate limit: a 403/429 with `X-RateLimit-Remaining: 0` or `Retry-After`
 *   (or any response reporting 0 remaining) stores a backoff deadline; until
 *   it passes, [check] returns [CheckResult.RateLimited] without touching the
 *   network.
 * - Trust: the release JSON only points at assets; the APK is still checked
 *   against the manifest hash and the signer pins by [UpdateVerifier].
 */
class UpdateChecker(
    private val http: UpdateHttp,
    private val prefs: UpdatePrefs,
    private val repo: String,
    private val installedVersionCode: () -> Long,
    private val sdkInt: Int,
    private val clock: () -> Long = System::currentTimeMillis,
) {

    suspend fun check(channel: Channel): CheckResult = withContext(Dispatchers.IO) { checkBlocking(channel) }

    internal fun checkBlocking(channel: Channel): CheckResult {
        val now = clock()
        val until = prefs.rateLimitedUntilMs
        if (now < until) return CheckResult.RateLimited(until)
        return try {
            val release = fetchRelease(channel, now) ?: return lastRateLimit()
            prefs.lastCheckMs = now
            resolve(release)
        } catch (e: UpdateException) {
            CheckResult.Error(e.message ?: "update check failed")
        } catch (e: java.io.IOException) {
            CheckResult.Error("network: ${e.javaClass.simpleName}")
        } catch (e: SecurityException) {
            CheckResult.Error("network: ${e.javaClass.simpleName}")
        }
    }

    private fun lastRateLimit(): CheckResult = CheckResult.RateLimited(prefs.rateLimitedUntilMs)

    /** The chosen release object, or null when rate limited (deadline stored). */
    private fun fetchRelease(channel: Channel, now: Long): JsonValue.Obj? {
        val url = when (channel) {
            Channel.STABLE -> "$API/repos/$repo/releases/latest"
            Channel.PRERELEASE -> "$API/repos/$repo/releases?per_page=10"
        }
        val key = channel.name
        val headers = buildMap {
            put("Accept", "application/vnd.github+json")
            put("X-GitHub-Api-Version", "2022-11-28")
            prefs.etag(key)?.let { put("If-None-Match", it) }
        }
        val r = http.getText(url, headers)
        val limitedUntil = rateLimitDeadline(r, now)
        if (limitedUntil != null) prefs.rateLimitedUntilMs = limitedUntil
        val body = when {
            r.code == 304 -> prefs.cachedBody(key) ?: throw UpdateException("304 without cached body")
            r.code in 200..299 -> r.body.also { b -> r.headers["etag"]?.let { prefs.storeConditional(key, it, b) } }
            (r.code == 403 || r.code == 429) && limitedUntil != null -> return null
            r.code == 403 || r.code == 429 -> {
                // Secondary limit without headers: back off a minute.
                prefs.rateLimitedUntilMs = now + DEFAULT_BACKOFF_MS
                return null
            }
            r.code == 404 -> throw UpdateException("no release")
            else -> throw UpdateException("releases http ${r.code}")
        }
        val parsed = try {
            JsonValues.parse(body)
        } catch (e: IllegalArgumentException) {
            throw UpdateException("release json: ${e.message}")
        }
        return when (channel) {
            Channel.STABLE -> parsed as? JsonValue.Obj ?: throw UpdateException("release json shape")
            Channel.PRERELEASE -> (parsed as? JsonValue.Arr)?.items
                ?.filterIsInstance<JsonValue.Obj>()
                ?.firstOrNull { (it["draft"] as? JsonValue.Bool)?.value != true && hasManifest(it) }
                ?: throw UpdateException("no release")
        }
    }

    /** True when the release carries `update.json`: data-only releases (e.g. `ml-models`) are skipped. */
    private fun hasManifest(release: JsonValue.Obj): Boolean =
        (release["assets"] as? JsonValue.Arr)?.items?.filterIsInstance<JsonValue.Obj>().orEmpty()
            .any { (it["name"] as? JsonValue.Str)?.value == UpdateManifest.ASSET_NAME }

    private fun resolve(release: JsonValue.Obj): CheckResult {
        val tag = (release["tag_name"] as? JsonValue.Str)?.value ?: ""
        val assets = (release["assets"] as? JsonValue.Arr)?.items?.filterIsInstance<JsonValue.Obj>().orEmpty()
        fun asset(name: String) = assets.firstOrNull { (it["name"] as? JsonValue.Str)?.value == name }
        fun downloadUrl(a: JsonValue.Obj): String {
            val u = (a["browser_download_url"] as? JsonValue.Str)?.value ?: throw UpdateException("asset url")
            if (!u.startsWith("https://")) throw UpdateException("asset url not https")
            return u
        }

        val manifestAsset = asset(UpdateManifest.ASSET_NAME) ?: throw UpdateException("release has no update.json")
        val manifestResp = http.getText(downloadUrl(manifestAsset), mapOf("Accept" to "application/octet-stream"))
        if (manifestResp.code !in 200..299) throw UpdateException("update.json http ${manifestResp.code}")
        val manifest = UpdateManifest.parse(manifestResp.body)

        if (!manifest.isNewerThan(installedVersionCode())) return CheckResult.UpToDate
        if (!manifest.supportsSdk(sdkInt)) return CheckResult.UpToDate

        val apk = asset(manifest.apkName) ?: throw UpdateException("release has no ${manifest.apkName}")
        // GitHub's own asset digest, when present, must agree with update.json.
        (apk["digest"] as? JsonValue.Str)?.value?.let { d ->
            if (d.startsWith("sha256:") && UpdateManifest.normalizeSha256(d) != manifest.apkSha256) {
                throw UpdateException("asset digest disagrees with update.json")
            }
        }
        (apk["size"] as? JsonValue.Num)?.asLong()?.let { s ->
            if (s != manifest.apkSize) throw UpdateException("asset size disagrees with update.json")
        }
        return CheckResult.Available(manifest, downloadUrl(apk), tag)
    }

    /** Backoff deadline (epoch millis) the response demands, or null. */
    private fun rateLimitDeadline(r: HttpTextResponse, now: Long): Long? {
        r.headers["retry-after"]?.trim()?.toLongOrNull()?.let { return now + it * 1000 }
        if (r.headers["x-ratelimit-remaining"]?.trim() == "0") {
            val reset = r.headers["x-ratelimit-reset"]?.trim()?.toLongOrNull()
            return if (reset != null) maxOf(reset * 1000, now) else now + DEFAULT_BACKOFF_MS
        }
        return null
    }

    companion object {
        const val API = "https://api.github.com"
        const val DEFAULT_BACKOFF_MS = 60_000L
    }
}
