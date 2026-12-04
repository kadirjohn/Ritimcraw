package com.ritim.ritimcraw.data.project2

import com.ritim.ritimcraw.data.LutStore
import com.ritim.ritimcraw.data.SourceKind
import com.ritim.ritimcraw.data.SourceRepository
import com.ritim.ritimcraw.film.FilmPackStore
import java.security.MessageDigest

/** [ArchiveLibrary] over the app's stores (blocking IO: call off the main thread). */
internal class StoreArchiveLibrary(
    private val sources: SourceRepository,
    private val luts: LutStore,
    private val filmPacks: FilmPackStore?,
    /** Called (on the IO thread) after the source or LUT library changed. */
    private val onChanged: () -> Unit = {},
) : ArchiveLibrary {

    override fun source(id: SourceId): ArchiveSource? = sources.get(id)?.let {
        ArchiveSource(it.id, it.displayName, SourceKind.toWire(it.kind, it.unknownKind), it.fingerprint, null)
    }

    override fun sourceIdByFingerprint(fingerprint: String): SourceId? =
        sources.all().firstOrNull { it.fingerprint == fingerprint }?.id

    override fun addMissingSource(source: ArchiveSource) {
        sources.addMissingPlaceholder(
            id = source.id,
            fingerprint = source.fingerprint,
            kindName = source.kind,
            displayName = source.displayName,
            uri = ProjectArchive.missingUri(source.id),
        ).also { if (it) onChanged() }
    }

    override fun lut(id: String): LibraryLut? = luts.get(id)?.let { LibraryLut(it.name, luts.fileFor(id)) }

    override fun adoptLut(id: String, name: String, bytes: ByteArray): Boolean = luts.adoptCopy(id, name, bytes).also { if (it) onChanged() }

    override fun filmPack(packId: String): ArchiveFilmPack? {
        val entry = filmPacks?.list()?.packs?.firstOrNull { it.packId == packId } ?: return null
        val md = MessageDigest.getInstance("SHA-256")
        entry.file.inputStream().use { input ->
            val buf = ByteArray(256 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return ArchiveFilmPack(packId, entry.version, ArchiveFormat.hex(md.digest()), entry.licenses.map { it.name })
    }
}
