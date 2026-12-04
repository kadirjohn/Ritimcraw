package com.ritim.ritimcraw.fixtures

import com.ritim.ritimcraw.data.timeline.TimelineWire
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Smoke test (WP 0.1): every fixture survives the project wire round-trip unchanged. */
class ProjectFixturesTest {

    @Test
    fun everyFixtureRoundTripsThroughTheWire() {
        for ((name, project) in ProjectFixtures.all()) {
            val decoded = TimelineWire.decodeSection(TimelineWire.encodeSection(project))
            assertTrue("$name issues: ${decoded.issues}", decoded.issues.isEmpty())
            assertEquals(name, project, decoded.project)
        }
    }
}
