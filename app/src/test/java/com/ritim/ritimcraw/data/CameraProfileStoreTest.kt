package com.ritim.ritimcraw.data

import com.ritim.ritimcraw.data.grade2.ClipGradeSnapshot
import com.ritim.ritimcraw.data.grade2.ClipGradeV2
import com.ritim.ritimcraw.data.grade2.GradeV2Fiber
import com.ritim.ritimcraw.data.grade2.InputProfileSpec
import com.ritim.ritimcraw.data.grade2.InputProfileWire
import com.ritim.ritimcraw.data.grade2.toClipGradeV2
import com.ritim.ritimcraw.data.grade2.toGradeKLenient
import com.ritim.ritimcraw.data.project2.JsonValue
import com.ritim.ritimcraw.data.project2.JsonValues
import com.ritim.ritimcraw.data.timeline.ClipGradeRead
import com.ritim.ritimcraw.data.timeline.ClipGradeSnapshotWire
import com.ritim.ritimcraw.engine.DcpProfileHandles
import com.ritim.ritimcraw.engine.GradeParcel
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * WP 6.5 code-level tests:
 *  1. [CameraProfileStore] import (validated, SHA-256 deduped, persisted to index.json) and delete.
 *  2. GradeV2 + GradeStore + ClipGradeSnapshotWire + GradeParcel round-trip with `inputProfile`.
 */
class CameraProfileStoreTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @After
    fun tearDown() {
        DcpProfileHandles.clearForTest()
        DcpProfileHandles.pathFor = { null }
    }

    @Test
    fun store_imports_dedupes_rejects_invalid_and_deletes() {
        val dir = File(tmp.root, "profiles/dcp")
        val validBytes = "IIRC-fake-valid-dcp".toByteArray()
        val invalidBytes = "NOT-A-DCP".toByteArray()
        var now = 1_700_000_000_000L

        val store = CameraProfileStore(
            dir = dir,
            probe = { bytes ->
                if (bytes.contentEquals(validBytes)) {
                    Result.success(
                        DcpProbeInfo(
                            name = "Cinema Standard",
                            uniqueCameraModel = "Xiaomi 14 Ultra",
                            illuminants = 2,
                            hasLook = true,
                            hasTone = false,
                            embedPolicy = 1,
                            unsupported = CameraProfileInfo.UNSUPPORTED_RGB_TABLES,
                            baselineExposureOffset = 0.25f,
                        ),
                    )
                } else {
                    Result.failure(IllegalArgumentException("bad magic"))
                }
            },
            clock = { now },
        )

        // Invalid DCP is rejected and writes nothing to disk.
        val bad = store.importBytes(invalidBytes, "bad.dcp")
        assertTrue(bad.isFailure)
        assertTrue(store.all().isEmpty())
        assertFalse(File(dir, CameraProfileStore.INDEX_NAME).exists())

        // Valid import stores <sha256>.dcp and index.json metadata.
        val imported = store.importBytes(validBytes, "fallback.dcp").getOrThrow()
        val expectedId = CameraProfileStore.sha256Hex(validBytes)
        assertEquals(expectedId, imported.id)
        assertEquals("Cinema Standard", imported.name)
        assertEquals("Xiaomi 14 Ultra", imported.uniqueCameraModel)
        assertEquals(2, imported.illuminants)
        assertTrue(imported.hasLook)
        assertFalse(imported.hasTone)
        assertTrue(imported.hasRgbTables)
        assertTrue(imported.matchesCamera("Xiaomi 14 Ultra"))
        assertFalse(imported.matchesCamera("Pixel 9 Pro"))
        assertTrue(File(dir, "$expectedId.dcp").isFile)
        assertTrue(File(dir, CameraProfileStore.INDEX_NAME).isFile)

        // Re-importing identical bytes deduplicates to the existing entry.
        now += 5000L
        val again = store.importBytes(validBytes, "other.dcp").getOrThrow()
        assertEquals(imported, again)
        assertEquals(1, store.all().size)

        // Reloading from disk preserves every field.
        val reloaded = CameraProfileStore(dir = dir, probe = { Result.failure(AssertionError()) })
        assertEquals(listOf(imported), reloaded.all())
        assertNotNull(reloaded.pathFor(expectedId))

        // Delete removes both the index entry and the .dcp file.
        assertTrue(reloaded.delete(expectedId))
        assertTrue(reloaded.all().isEmpty())
        assertFalse(File(dir, "$expectedId.dcp").exists())
        assertNull(reloaded.pathFor(expectedId))
    }

    @Test
    fun grade_wire_and_parcel_round_trip_input_profile_losslessly() {
        val spec = InputProfileSpec(
            id = "a".repeat(64),
            look = true,
            tone = false,
            exposureOffset = true,
        )

        // Null inputProfile is omitted on the wire (byte-identical to pre-6.5 grades).
        assertFalse(GradeV2Fiber.render(ClipGradeV2()).contains("inputProfile"))

        // GradeStore round-trip with inputProfile + preservation across putPreservingChain.
        val projectFile = File(tmp.root, "project.json")
        val store = GradeStore(projectFile)
        val extraUnknown = JsonValue.Obj(
            linkedMapOf(
                "id" to JsonValue.Str(spec.id),
                "look" to JsonValue.Bool(true),
                "tone" to JsonValue.Bool(false),
                "exposureOffset" to JsonValue.Bool(true),
                "futureField" to JsonValue.Num("42"),
            ),
        )
        store.put("clip-1", ClipGradeV2(inputProfile = extraUnknown))
        val loaded = store.get("clip-1")
        assertEquals(spec, loaded.inputProfile)

        // Editing another slider preserves inputProfile and its unknown keys losslessly.
        store.putPreservingChain("clip-1", loaded.copy(exposureEv = 0.75f))
        val v2After = store.getV2("clip-1")!!
        assertEquals(spec, InputProfileWire.decode(v2After.inputProfile))
        assertEquals(JsonValue.Num("42"), (v2After.inputProfile as JsonValue.Obj)["futureField"])

        // Timeline clip snapshot wire round-trips inputProfile without flagging it unsupported.
        val snap = ClipGradeSnapshot(grade = v2After)
        val encoded = ClipGradeSnapshotWire.encode(snap)
        val read = ClipGradeSnapshotWire.read(encoded) as ClipGradeRead.Typed
        assertTrue("inputProfile must not be flagged unsupported: ${read.unsupported}", read.unsupported.isEmpty())
        assertEquals(spec, read.snapshot.grade.toGradeKLenient().inputProfile)
        assertEquals(JsonValue.Num("42"), (read.snapshot.grade.inputProfile as JsonValue.Obj)["futureField"])

        // GradeParcel encodes dcpHandle + dcpFlags via DcpProfileHandles; null stays 0/0.
        DcpProfileHandles.pathFor = { id -> if (id == spec.id) "/tmp/test.dcp" else null }
        DcpProfileHandles.register = { 7 }
        val parcel = GradeParcel.encode(GradeK(inputProfile = spec))
        val decoded = GradeParcel.decode(parcel)
        assertEquals(7, decoded.dcpHandle)
        assertEquals(InputProfileSpec.FLAG_LOOK or InputProfileSpec.FLAG_EXPOSURE_OFFSET, decoded.dcpFlags)

        val neutralDecoded = GradeParcel.decode(GradeParcel.encode(GradeK()))
        assertEquals(0, neutralDecoded.dcpHandle)
        assertEquals(0, neutralDecoded.dcpFlags)

        // Confirm wire text parses cleanly through lossless JsonValues.
        val parsedObj = JsonValues.parse(GradeV2Fiber.render(GradeK(inputProfile = spec).toClipGradeV2())) as JsonValue.Obj
        assertEquals(spec, InputProfileWire.decode(parsedObj["inputProfile"]))
    }
}
