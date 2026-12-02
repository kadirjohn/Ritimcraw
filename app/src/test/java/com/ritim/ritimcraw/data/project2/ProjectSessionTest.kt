package com.ritim.ritimcraw.data.project2

import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ProjectSessionTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val root by lazy { File(tmp.root, "projects") }
    private val writer = TestWriter()
    private val repo by lazy { ProjectRepository(root, TestClock(), SeqIds(), writer, Dispatchers.IO) }
    private val delayer = ManualDelayer()

    // Unconfined: a timer is armed (suspended in delay) by the time schedule() returns.
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    @After
    fun tearDown() {
        scope.cancel()
    }

    private val errors = ArrayList<ProjectError>()

    private suspend fun session(id: ProjectId) = repo.openSession(id, scope, 500, delayer) { errors += it }

    @Test
    fun manyQuickSchedulesCoalesceIntoOneWriteAndTheLastStateWins() = runBlocking {
        val m = repo.create("P")
        val s = session(m.id)
        val primaryWritesBefore = writer.count("project.json")

        for (n in 1..40) s.schedule(mapOf("timeline" to obj("n" to num(n.toLong()))))
        assertTrue(s.hasPending)
        assertEquals(primaryWritesBefore, writer.count("project.json")) // nothing on disk yet
        assertEquals(40, delayer.calls.get()) // every edit re-armed the debounce

        delayer.fire()
        s.awaitIdle()

        assertEquals(primaryWritesBefore + 1, writer.count("project.json"))
        assertFalse(s.hasPending)
        assertEquals(2L, s.meta.revision)
        val doc = repo.open(m.id).document
        assertEquals(obj("n" to num(40)), doc.sections["timeline"])
        assertEquals(2L, doc.meta.revision)
        assertAllJsonStrict(root)
    }

    @Test
    fun separateSectionsScheduledInOneWindowAreMerged() = runBlocking {
        val m = repo.create("P", mapOf("keep" to num(1)))
        val s = session(m.id)
        s.schedule(mapOf("a" to num(1)))
        s.schedule(mapOf("b" to num(2)), remove = setOf("keep"))
        delayer.fire(); s.awaitIdle()
        val d = repo.open(m.id).document
        assertEquals(num(1), d.sections["a"])
        assertEquals(num(2), d.sections["b"])
        assertFalse("keep" in d.sections)
    }

    @Test
    fun flushWritesRightAwayWithoutWaitingForTheTimer() = runBlocking {
        val m = repo.create("P")
        val s = session(m.id)
        s.schedule(mapOf("v" to num(5)))
        val meta = s.flush() // the timer was never fired
        assertEquals(2L, meta.revision)
        assertEquals(num(5), repo.open(m.id).document.sections["v"])
        assertFalse(s.hasPending)
        // the cancelled timer must not write again
        delayer.fire(); s.awaitIdle()
        assertEquals(2L, repo.open(m.id).meta.revision)
        // flush with nothing pending is a no-op
        assertEquals(meta, s.flush())
        assertEquals(2L, repo.open(m.id).meta.revision)
    }

    @Test
    fun saveNowTracksTheRevisionAcrossManyWrites() = runBlocking {
        val m = repo.create("P")
        val s = session(m.id)
        for (n in 1..5) assertEquals(1L + n, s.saveNow(mapOf("v" to num(n.toLong()))).revision)
        assertEquals(num(5), repo.open(m.id).document.sections["v"])
    }

    @Test
    fun anExternalWriteMakesTheSessionFailLoudAndKeepItsEdits() = runBlocking {
        val m = repo.create("P", mapOf("v" to num(0)))
        val s = session(m.id)
        repo.save(m.id, mapOf("v" to num(100)), 1) // someone else, rev 2

        s.schedule(mapOf("v" to num(1)))
        try {
            s.flush()
            fail("expected a conflict")
        } catch (e: ProjectError.RevisionConflict) {
            assertEquals(1L, e.expected)
            assertEquals(2L, e.actual)
        }
        assertEquals(num(100), repo.open(m.id).document.sections["v"]) // nothing overwritten
        assertTrue(s.hasPending) // the user's edit is still queued, not lost
        assertNotNull(s.lastError)
        assertEquals(1, errors.size)

        // the timer path reports through onError instead of crashing the scope
        s.schedule(mapOf("w" to num(2)))
        delayer.fire(); s.awaitIdle()
        assertEquals(2, errors.size)
        assertTrue(s.hasPending)
    }

    @Test
    fun aWriteFailureKeepsEditsAndALaterFlushRetries() = runBlocking {
        val m = repo.create("P")
        val s = session(m.id)
        writer.failWhen = { it.name == "project.json" }
        s.schedule(mapOf("v" to num(1)))
        try { s.flush(); fail() } catch (e: ProjectError.Storage) { /* expected */ }
        assertTrue(s.hasPending)
        writer.failWhen = null
        val meta = s.flush()
        assertEquals(2L, meta.revision)
        assertEquals(num(1), repo.open(m.id).document.sections["v"])
        assertEquals(null, s.lastError) // cleared by the successful retry
    }

    @Test
    fun closeFlushesThenRefusesFurtherScheduling() = runBlocking {
        val m = repo.create("P")
        val s = session(m.id)
        s.schedule(mapOf("v" to num(9)))
        s.close()
        assertEquals(num(9), repo.open(m.id).document.sections["v"])
        try { s.schedule(mapOf("v" to num(10))); fail() } catch (e: IllegalStateException) { /* expected */ }
    }

    @Test
    fun aSessionOnAFutureSchemaFileRefusesToWrite() = runBlocking {
        File(root, "p1").mkdirs()
        val text = """{"schemaVersion": 9, "meta": {"id": "p1", "revision": 3}, "sections": {}}"""
        File(root, "p1/project.json").writeText(text)
        val s = session(ProjectId.of("p1"))
        assertTrue(s.readOnly)
        s.schedule(mapOf("v" to num(1)))
        try { s.flush(); fail() } catch (e: ProjectError.ReadOnlyFutureSchema) { /* expected */ }
        assertEquals(text, File(root, "p1/project.json").readText())
    }
}
