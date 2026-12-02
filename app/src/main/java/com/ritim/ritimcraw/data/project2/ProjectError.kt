package com.ritim.ritimcraw.data.project2

import java.io.File

/**
 * Every failure the repository reports, as a typed exception. Callers
 * `catch (e: ProjectError)` and branch on the subclass; nothing is ever
 * swallowed into an empty project.
 */
internal sealed class ProjectError(message: String, cause: Throwable? = null) : Exception(message, cause) {

    /** No project folder with that id. */
    class NotFound(val id: ProjectId) : ProjectError("project $id not found")

    /** [ProjectRepository.createWithId] found a project (live, deleted or corrupt) under that id. Nothing was written. */
    class AlreadyExists(val id: ProjectId) : ProjectError("project $id already exists")

    /**
     * Optimistic-concurrency failure: the file moved on (another writer,
     * another session) since [expected] was read. Nothing was written.
     */
    class RevisionConflict(val id: ProjectId, val expected: Long, val actual: Long) :
        ProjectError("project $id is at revision $actual, expected $expected")

    /** The file was written by a newer schema: readable, never writable. */
    class ReadOnlyFutureSchema(val id: ProjectId, val schemaVersion: Int, val supported: Int) :
        ProjectError("project $id uses schema $schemaVersion; this build writes up to $supported")

    /**
     * Neither `project.json` nor `project.json.bak` is readable. The files
     * are left exactly as they are; [projectFile]/[backupFile] let the UI
     * offer export or rescue.
     */
    class Corrupt(val id: ProjectId, val reason: String, val projectFile: File, val backupFile: File) :
        ProjectError("project $id is corrupt: $reason")

    class InvalidName(val reason: Reason) : ProjectError("invalid project name: $reason") {
        enum class Reason { BLANK, TOO_LONG, INVALID_CHARACTERS }
    }

    /** Disk/permission/IO failure (including an unusable projects root). */
    class Storage(val operation: String, cause: Throwable) :
        ProjectError("storage failure during $operation: ${cause.message}", cause) {
        constructor(operation: String, message: String) : this(operation, java.io.IOException(message))
    }
}
