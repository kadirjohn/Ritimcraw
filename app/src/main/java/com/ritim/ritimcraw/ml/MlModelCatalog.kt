package com.ritim.ritimcraw.ml

import com.ritim.ritimcraw.BuildConfig

/**
 * One downloadable model (WP 11.2). [packageSha256] and [packageSize] pin the
 * whole `.rmlp` file: they are compiled into Ritimcraw, so a release asset
 * that was swapped or corrupted never installs (the downloader deletes it on
 * a size or hash mismatch).
 */
data class MlCatalogEntry(
    val id: String,
    val name: String,
    val version: String,
    val license: String,
    val sourceUrl: String,
    val assetUrl: String,
    val packageSha256: String,
    val packageSize: Long,
) {
    /** False while the entry still carries the placeholder pins (no asset published yet). */
    val published: Boolean
        get() = packageSha256 != MlModelCatalog.PENDING_SHA256 && packageSize > 0
}

/**
 * The embedded, fixed model list (WP 11.2, F7). Model packages are GitHub
 * Release assets of the Ritimcraw repo under the [RELEASE_TAG] tag.
 *
 * PUBLISHING A MODEL (owner): build `<id>.rmlp` (zip: `model.tflite` +
 * `manifest.json`), upload it to the [RELEASE_TAG] release, then replace the
 * entry's [PENDING_SHA256] / [PENDING_SIZE] with `shasum -a 256` and the
 * byte size of that exact file. Until then a download attempt fails cleanly
 * (HTTP 404 or a size/hash mismatch) and nothing is stored.
 *
 * Create the [RELEASE_TAG] release once, before the next app release, and
 * NOT as "latest": the update checker reads the newest release for an
 * `update.json`, so a model-only release newer than the app release makes
 * the update check fail until the next app release.
 */
object MlModelCatalog {

    const val RELEASE_TAG = "ml-models"
    const val PACKAGE_EXTENSION = ".rmlp"

    /** Placeholder pin: no package has been published for the entry yet. */
    val PENDING_SHA256: String = "0".repeat(64)
    const val PENDING_SIZE: Long = 0L

    fun assetUrl(id: String, repo: String = BuildConfig.UPDATE_REPO): String =
        "https://github.com/$repo/releases/download/$RELEASE_TAG/$id$PACKAGE_EXTENSION"

    val entries: List<MlCatalogEntry> = listOf(
        MlCatalogEntry(
            id = "nafnet-sidd-w32-v1",
            name = "NAFNet SIDD width32",
            version = "1",
            license = "MIT",
            sourceUrl = "https://github.com/megvii-research/NAFNet",
            assetUrl = assetUrl("nafnet-sidd-w32-v1"),
            // PLACEHOLDER — fill in when the asset is published (see above).
            packageSha256 = PENDING_SHA256,
            packageSize = PENDING_SIZE,
        ),
    )

    fun byId(id: String): MlCatalogEntry? = entries.firstOrNull { it.id == id }
}
