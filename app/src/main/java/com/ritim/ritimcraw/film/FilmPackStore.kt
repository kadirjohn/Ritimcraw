package com.ritim.ritimcraw.film

import com.ritim.ritimcraw.data.UriResolver
import java.io.File
import java.io.IOException

/**
 * The app-private library of imported film packs (WP 6.2): `files/film-packs/<packId>.rfp`.
 *
 * (2026-12-05) BUILT-IN PACK: the app now ALSO ships one pack as an asset
 * (`assets/film/ritimcraw.film.core-2.rfp`) and installs it on first
 * use — same reader, same verification, same storage path as an imported
 * pack. The user's own import still wins: a pack whose id matches a
 * user-imported newer version is NOT downgraded by the builtin (the
 * version string is compared; a newer user pack stays).
 *
 * An imported SAF pack: the bytes are copied into the private directory
 * (no persistable permission needed), fully verified ([FilmPackReader.read]:
 * magic, version, SHA-256 trailer, every table hash) and only then moved
 * into place. A refused file never replaces a good pack and leaves nothing
 * behind.
 *
 * Identity is the manifest's pack id: importing a pack with an id already
 * present REPLACES it atomically (newer or older version alike — the user's
 * latest pick wins) and reports the replaced version. No UI here (6.6).
 *
 * Thread-safety mirrors the other stores: callers confine access to one
 * thread (imports run off the main thread; the store does blocking I/O).
 */
class FilmPackStore(
    private val dir: File,
    private val resolver: UriResolver,
    /** Import size cap (tests lower it); default = the largest file the format allows. */
    private val maxImportBytes: Long = FilmPackReader.MAX_FILE,
    /** Reads the built-in asset (tests substitute a synthetic one). */
    private val builtinAssets: (String) -> java.io.InputStream? = { null },
) {
    /** A pack on disk, as listed (manifest only — [load] verifies everything). */
    data class Entry(
        val packId: String,
        val file: File,
        val sizeBytes: Long,
        val formatMinor: Int,
        val manifest: FilmPackManifest,
    ) {
        val version: String get() = manifest.packVersion
        val licenses: List<FilmPackManifest.License> get() = manifest.licenses
    }

    /** A file in the directory that no longer reads (damaged after import, or foreign). */
    data class Broken(val file: File, val error: FilmPackError)

    /** What installing the built-in pack did. */
    sealed class BuiltinResult {
        /** Copied from the assets and verified into place. */
        data class Installed(val entry: Entry) : BuiltinResult()
        /** Already installed at this version (or newer — a user's import stays). */
        data class AlreadyPresent(val entry: Entry?) : BuiltinResult()
        /** The asset is missing or does not verify — the import path still works. */
        data class Failed(val error: FilmPackError) : BuiltinResult()
    }

    data class Listing(val packs: List<Entry>, val broken: List<Broken>)

    sealed class ImportResult {
        /** Stored; [replacedVersion] = the version of the same pack id it replaced, if any. */
        data class Imported(val entry: Entry, val replacedVersion: String?) : ImportResult()
        data class Failed(val error: FilmPackError) : ImportResult()
    }

    /**
     * Copies the user-picked document [uri] into the store and verifies it.
     * Never throws for bad input: every refusal is [ImportResult.Failed].
     */
    fun importFrom(uri: String): ImportResult {
        if (!dir.isDirectory && !dir.mkdirs()) return failed(FilmPackError.Kind.IO, "cannot create the film pack directory")
        val tmp = File(dir, ".import-${System.nanoTime()}$PART")
        try {
            try {
                copyCapped(uri, tmp)
            } catch (e: FilmPackException) {
                return ImportResult.Failed(e.error)
            } catch (e: SecurityException) {
                return failed(FilmPackError.Kind.IO, "permission to read the picked file was denied")
            } catch (e: IOException) {
                return failed(FilmPackError.Kind.IO, e.message ?: "read failed")
            }
            val pack = when (val r = FilmPackReader.read(tmp)) {
                is FilmPackResult.Err -> return ImportResult.Failed(r.error)
                is FilmPackResult.Ok -> r.pack
            }
            val id = pack.manifest.packId
            val target = fileFor(id)
            val previous = (FilmPackReader.readManifest(target) as? FilmPackManifestResult.Ok)?.manifest?.packVersion
            if (!tmp.renameTo(target)) {
                // Some filesystems refuse rename-over: copy, then drop the temp.
                try {
                    tmp.copyTo(target, overwrite = true)
                } catch (e: IOException) {
                    return failed(FilmPackError.Kind.IO, "cannot store the pack: ${e.message}")
                }
            }
            return ImportResult.Imported(
                Entry(id, target, target.length(), pack.formatMinor, pack.manifest),
                previous,
            )
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }

    /**
     * Installs the BUILT-IN pack (an app asset) when it is not installed
     * yet, or the installed copy is OLDER than the asset (an app update).
     * A user-imported pack of the same id at the same or newer version is
     * left alone (the user's own pick wins). Idempotent: run at app start
     * and safe to re-check from UI screens, off the main thread.
     *
     * (2026-12-05 fix) Reads ONLY header + manifest from the asset stream
     * first (~15 kB) and compares against the installed pack's manifest
     * BEFORE copying the 14.5 MB asset or inflating/verifying all 26 tables.
     * Previously every FilmPanel open copied 14.5 MB + inflated 26 tables
     * only to return AlreadyPresent.
     */
    fun installBuiltin(): BuiltinResult = synchronized(builtinLock) {
        val input = runCatching { builtinAssets(BUILTIN_ASSET) }.getOrNull()
            ?: return@synchronized BuiltinResult.Failed(FilmPackError(FilmPackError.Kind.IO, "no built-in film pack asset"))
        input.use { stream ->
            val assetHead = when (val r = FilmPackReader.readManifest(stream)) {
                is FilmPackReader.StreamManifestResult.Ok -> r.value
                is FilmPackReader.StreamManifestResult.Err -> return@synchronized BuiltinResult.Failed(r.error)
            }
            val id = assetHead.manifest.packId
            val target = fileFor(id)
            val installed = FilmPackReader.readManifest(target) as? FilmPackManifestResult.Ok
            if (installed != null && versionAtLeast(installed.manifest.packVersion, assetHead.manifest.packVersion)) {
                return@synchronized BuiltinResult.AlreadyPresent(
                    Entry(installed.manifest.packId, target, target.length(), installed.formatMinor, installed.manifest),
                )
            }
            if (!dir.isDirectory && !dir.mkdirs()) {
                return@synchronized BuiltinResult.Failed(FilmPackError(FilmPackError.Kind.IO, "cannot create the film pack directory"))
            }
            val tmp = File(dir, ".builtin-${System.nanoTime()}$PART")
            try {
                tmp.outputStream().use { o ->
                    o.write(assetHead.headerBytes)
                    o.write(assetHead.manifestBytes)
                    stream.copyTo(o, 64 * 1024)
                }
                val pack = when (val r = FilmPackReader.read(tmp)) {
                    is FilmPackResult.Ok -> r.pack
                    is FilmPackResult.Err -> return@synchronized BuiltinResult.Failed(r.error)
                }
                if (!tmp.renameTo(target)) {
                    try {
                        tmp.copyTo(target, overwrite = true)
                    } catch (e: IOException) {
                        return@synchronized BuiltinResult.Failed(
                            FilmPackError(FilmPackError.Kind.IO, "cannot store the built-in pack: ${e.message}"),
                        )
                    }
                }
                return@synchronized BuiltinResult.Installed(
                    Entry(id, target, target.length(), pack.formatMinor, pack.manifest),
                )
            } catch (e: IOException) {
                return@synchronized BuiltinResult.Failed(
                    FilmPackError(FilmPackError.Kind.IO, e.message ?: "cannot read built-in film pack"),
                )
            } finally {
                if (tmp.exists()) tmp.delete()
            }
        }
    }

    /** Numeric-aware version compare: "2" < "10"; equal/null counts as present. */
    private fun versionAtLeast(installed: String, builtin: String): Boolean {
        val a = installed.trim().toIntOrNull()
        val b = builtin.trim().toIntOrNull()
        if (a != null && b != null) return a >= b
        return installed.isNotBlank() && installed == builtin
    }

    /** Every stored pack (sorted by id) plus files that do not read; cheap: header + manifest only. */
    fun list(): Listing {
        val files = dir.listFiles { f -> f.isFile && f.name.endsWith(FilmPackReader.EXTENSION) }
            ?.sortedBy { it.name } ?: return Listing(emptyList(), emptyList())
        val packs = ArrayList<Entry>()
        val broken = ArrayList<Broken>()
        for (f in files) {
            when (val r = FilmPackReader.readManifest(f)) {
                is FilmPackManifestResult.Ok ->
                    if (f.name == r.manifest.packId + FilmPackReader.EXTENSION) {
                        packs.add(Entry(r.manifest.packId, f, f.length(), r.formatMinor, r.manifest))
                    } else {
                        broken.add(Broken(f, FilmPackError(FilmPackError.Kind.CORRUPT, "file name does not match pack id ${r.manifest.packId}")))
                    }
                is FilmPackManifestResult.Err -> broken.add(Broken(f, r.error))
            }
        }
        return Listing(packs, broken)
    }

    /** Fully verifies and decodes pack [packId] (tables included). */
    fun load(packId: String): FilmPackResult {
        if (!FilmPackManifest.isValidPackId(packId)) {
            return FilmPackResult.Err(FilmPackError(FilmPackError.Kind.IO, "invalid pack id"))
        }
        val f = fileFor(packId)
        if (!f.isFile) return FilmPackResult.Err(FilmPackError(FilmPackError.Kind.IO, "no pack $packId"))
        return FilmPackReader.read(f)
    }

    /** Removes pack [packId]; true when a file was deleted. */
    fun delete(packId: String): Boolean {
        if (!FilmPackManifest.isValidPackId(packId)) return false
        val f = fileFor(packId)
        return f.isFile && f.delete()
    }

    /** Removes a [Broken] file from the listing (only files inside this store). */
    fun deleteBroken(broken: Broken): Boolean =
        broken.file.parentFile?.canonicalFile == dir.canonicalFile && broken.file.isFile && broken.file.delete()

    private fun fileFor(packId: String) = File(dir, packId + FilmPackReader.EXTENSION)

    private fun copyCapped(uri: String, out: File) {
        resolver.open(uri).use { input ->
            out.outputStream().use { o ->
                val buf = ByteArray(64 * 1024)
                var total = 0L
                while (true) {
                    val k = input.read(buf)
                    if (k < 0) break
                    total += k
                    if (total > maxImportBytes) {
                        FilmPackReader.fail(FilmPackError.Kind.TOO_LARGE, "picked file is larger than any film pack can be")
                    }
                    o.write(buf, 0, k)
                }
            }
        }
    }

    private fun failed(kind: FilmPackError.Kind, detail: String) = ImportResult.Failed(FilmPackError(kind, detail))

    companion object {
        /** Serializes concurrent [installBuiltin] calls (MainActivity startup vs FilmPanel/LicensesScreen). */
        private val builtinLock = Any()

        /** The directory name under the app's files dir. */
        const val DIR_NAME = "film-packs"
        private const val PART = ".part"

        /** The built-in pack shipped as an app asset (2026-12-05). */
        const val BUILTIN_ASSET = "film/ritimcraw.film.core-2.rfp"

        /** The store at `<filesDir>/film-packs`, with the app's built-in pack reader. */
        fun inFilesDir(filesDir: File, resolver: UriResolver) = FilmPackStore(File(filesDir, DIR_NAME), resolver)

        /** The store bound to the app's assets (the built-in pack installer). */
        fun withAssets(context: android.content.Context, resolver: UriResolver): FilmPackStore =
            FilmPackStore(
                File(context.filesDir, DIR_NAME),
                resolver,
                builtinAssets = { name -> runCatching { context.applicationContext.assets.open(name) }.getOrNull() },
            )
    }
}
