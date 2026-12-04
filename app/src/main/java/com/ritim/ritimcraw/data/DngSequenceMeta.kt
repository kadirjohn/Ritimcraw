package com.ritim.ritimcraw.data

import java.io.File
import java.util.Properties

/**
 * The per-sequence facts that live NEXT TO the index (feature-expansion
 * WP 7.5 / 7.6): `sources/<sourceId>/dngseq.meta`, a small properties file.
 * Kept out of project.json so libraries without DNG sequences stay
 * byte-identical.
 *
 *  - the paired WAV (an AUDIO source id) and its sync: `offset = t_audio -
 *    t_video` seconds, [wavFromBwf] false = no BWF time / no frame
 *    timecode (offset 0, the "verify sync" hint);
 *  - the first frame's ReelName (51081);
 *  - the background consistency scan's result ([badFrames] -1 = not run).
 */
data class DngSequenceMeta(
    val wavSourceId: String = "",
    val wavOffsetSeconds: Double = 0.0,
    val wavFromBwf: Boolean = false,
    val reelName: String = "",
    val badFrames: Int = -1,
) {
    val hasWav: Boolean get() = wavSourceId.isNotBlank()

    companion object {
        const val FILE_NAME = "dngseq.meta"

        fun fileFor(filesDir: File, sourceId: String): File =
            File(File(File(filesDir, "sources"), sourceId), FILE_NAME)

        fun read(file: File): DngSequenceMeta = try {
            if (!file.isFile) {
                DngSequenceMeta()
            } else {
                val p = Properties().apply { file.inputStream().use { load(it) } }
                DngSequenceMeta(
                    wavSourceId = p.getProperty("wavSourceId", ""),
                    wavOffsetSeconds = p.getProperty("wavOffsetSeconds", "0")?.toDoubleOrNull() ?: 0.0,
                    wavFromBwf = p.getProperty("wavFromBwf", "false") == "true",
                    reelName = p.getProperty("reelName", ""),
                    badFrames = p.getProperty("badFrames", "-1")?.toIntOrNull() ?: -1,
                )
            }
        } catch (_: Exception) {
            DngSequenceMeta()
        }

        fun write(file: File, meta: DngSequenceMeta) {
            file.parentFile?.mkdirs()
            val p = Properties()
            p.setProperty("wavSourceId", meta.wavSourceId)
            p.setProperty("wavOffsetSeconds", meta.wavOffsetSeconds.toString())
            p.setProperty("wavFromBwf", meta.wavFromBwf.toString())
            p.setProperty("reelName", meta.reelName)
            p.setProperty("badFrames", meta.badFrames.toString())
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.outputStream().use { p.store(it, null) }
            if (!tmp.renameTo(file)) {
                file.delete()
                tmp.renameTo(file)
            }
        }
    }
}
