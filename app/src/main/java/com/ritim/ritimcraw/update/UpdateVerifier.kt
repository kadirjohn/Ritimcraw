package com.ritim.ritimcraw.update

import android.content.Context
import android.content.pm.PackageManager
import android.content.pm.Signature
import java.io.File
import java.security.MessageDigest

/** Package identity as the updater needs it; signer digests are lowercase hex SHA-256. */
data class ApkIdentity(
    val packageName: String,
    val longVersionCode: Long,
    /** The certificates that sign the APK contents now. */
    val signers: Set<String>,
    /** Current signer plus every past certificate in its rotation lineage. */
    val lineage: Set<String>,
)

/** The PackageManager calls the verifier makes, behind an interface for JVM tests. */
interface PackageIdentitySource {
    /** The installed Ritimcraw. */
    fun installed(): ApkIdentity
    /** The downloaded archive, or null when Android cannot parse it. */
    fun archive(apk: File): ApkIdentity?
}

sealed interface VerifyResult {
    data object Ok : VerifyResult
    data class Rejected(val reason: Reason) : VerifyResult

    enum class Reason {
        SIZE_MISMATCH,
        HASH_MISMATCH,
        UNREADABLE_ARCHIVE,
        WRONG_PACKAGE,
        VERSION_MISMATCH,
        NOT_NEWER,
        SIGNER_NOT_IN_MANIFEST,
        SIGNER_MISMATCH,
    }
}

/**
 * Decides whether a downloaded APK may be handed to the system installer
 * (WP 12.1). All must hold:
 *  1. size and SHA-256 equal the manifest;
 *  2. the archive parses, carries the installed package name and exactly the
 *     manifest's versionCode, which is higher than the installed one;
 *  3. every current archive signer is pinned in the manifest list, and the
 *     archive's signers equal the installed signers — or, after a key
 *     rotation, the archive's lineage contains every installed signer.
 * Android re-checks the signature chain at install time; this check only
 * keeps a mismatching file from ever starting a session.
 */
class UpdateVerifier(private val pm: PackageIdentitySource) {

    fun verify(apk: File, m: UpdateManifest): VerifyResult {
        fun reject(r: VerifyResult.Reason) = VerifyResult.Rejected(r)
        if (!apk.isFile || apk.length() != m.apkSize) return reject(VerifyResult.Reason.SIZE_MISMATCH)
        if (UpdateDownloader.sha256(apk) != m.apkSha256) return reject(VerifyResult.Reason.HASH_MISMATCH)

        val installed = pm.installed()
        val archive = pm.archive(apk) ?: return reject(VerifyResult.Reason.UNREADABLE_ARCHIVE)
        if (archive.packageName != installed.packageName) return reject(VerifyResult.Reason.WRONG_PACKAGE)
        if (archive.longVersionCode != m.versionCode) return reject(VerifyResult.Reason.VERSION_MISMATCH)
        if (archive.longVersionCode <= installed.longVersionCode) return reject(VerifyResult.Reason.NOT_NEWER)

        val pinned = m.signingCertSha256.toSet()
        if (archive.signers.isEmpty() || !pinned.containsAll(archive.signers)) {
            return reject(VerifyResult.Reason.SIGNER_NOT_IN_MANIFEST)
        }
        val sameSigners = archive.signers == installed.signers
        val rotatedFromInstalled = installed.signers.isNotEmpty() && archive.lineage.containsAll(installed.signers)
        if (!sameSigners && !rotatedFromInstalled) return reject(VerifyResult.Reason.SIGNER_MISMATCH)
        return VerifyResult.Ok
    }
}

/** [PackageIdentitySource] over the real PackageManager. */
internal class AndroidPackageIdentitySource(context: Context) : PackageIdentitySource {
    private val pm = context.packageManager
    private val pkg = context.packageName
    private val flags = PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong())

    override fun installed(): ApkIdentity = identity(pm.getPackageInfo(pkg, flags))
        ?: throw UpdateException("installed package info unavailable")

    override fun archive(apk: File): ApkIdentity? =
        pm.getPackageArchiveInfo(apk.absolutePath, flags)?.let(::identity)

    private fun identity(info: android.content.pm.PackageInfo): ApkIdentity? {
        val si = info.signingInfo ?: return null
        val current = si.apkContentsSigners.orEmpty().map(::digest).toSet()
        val history = if (si.hasMultipleSigners()) emptySet()
        else si.signingCertificateHistory.orEmpty().map(::digest).toSet()
        return ApkIdentity(info.packageName, info.longVersionCode, current, current + history)
    }

    private fun digest(sig: Signature): String =
        MessageDigest.getInstance("SHA-256").digest(sig.toByteArray()).joinToString("") { "%02x".format(it) }
}
