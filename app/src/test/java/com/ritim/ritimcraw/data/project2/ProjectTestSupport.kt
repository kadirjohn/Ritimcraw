package com.ritim.ritimcraw.data.project2

import com.ritim.ritimcraw.data.AtomicFiles
import com.ritim.ritimcraw.data.StrictJson
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertTrue

internal fun obj(vararg f: Pair<String, JsonValue>) = JsonValue.Obj(linkedMapOf(*f))
internal fun str(s: String) = JsonValue.Str(s)
internal fun num(n: Long) = JsonValue.Num.of(n)

/** Mutable clock: every read ticks +1 so consecutive writes get distinct stamps. */
internal class TestClock(var now: Long = 1_000L, private val tick: Long = 1L) : () -> Long {
    override fun invoke(): Long = now.also { now += tick }
}

/** Hands out `p1`, `p2`, ... (or a scripted sequence, to force collisions). */
internal class SeqIds(private val script: List<String>? = null) : ProjectIdGenerator {
    private val n = AtomicInteger()
    override fun next(): ProjectId {
        val i = n.incrementAndGet()
        return ProjectId.of(script?.get(minOf(i - 1, script.size - 1)) ?: "p$i")
    }
}

/** Real atomic writer that counts calls per file name and can fail on demand with a TORN temp file. */
internal class TestWriter(var failWhen: ((File) -> Boolean)? = null) : TextFileWriter {
    private val counts = java.util.concurrent.ConcurrentHashMap<String, AtomicInteger>()
    fun count(name: String): Int = counts[name]?.get() ?: 0
    override fun write(file: File, text: String) {
        counts.getOrPut(file.name) { AtomicInteger() }.incrementAndGet()
        if (failWhen?.invoke(file) == true) {
            // what a crash mid-write looks like: a half-written temp, target untouched
            File(file.parentFile, file.name + ".tmp").writeText(text.take(text.length / 2))
            throw IOException("injected failure writing ${file.name}")
        }
        AtomicFiles.writeText(file, text)
    }
}

/** A timer the test fires by hand. */
internal class ManualDelayer : Delayer {
    private val waiting = ConcurrentLinkedQueue<CompletableDeferred<Unit>>()
    val calls = AtomicInteger()
    override suspend fun delay(millis: Long) {
        calls.incrementAndGet()
        val d = CompletableDeferred<Unit>()
        waiting.add(d)
        d.await()
    }

    fun fire() {
        while (true) (waiting.poll() ?: break).complete(Unit)
    }
}

/** Every JSON the repository wrote (project.json, .bak, index.json) must pass the strict RFC 8259 reader. */
internal fun assertAllJsonStrict(root: File) {
    var seen = 0
    root.walkTopDown().filter { it.isFile }.forEach { f ->
        val n = f.name
        if (n.endsWith(".json") || n.endsWith(".json.bak")) {
            seen++
            val text = f.readText(Charsets.UTF_8)
            assertTrue("$f is not strict JSON:\n$text", StrictJson.isValid(text))
        }
    }
    assertTrue("no JSON files found under $root", seen > 0)
}
