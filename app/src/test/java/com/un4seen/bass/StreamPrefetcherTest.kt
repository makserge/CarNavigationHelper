package com.un4seen.bass

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit

class StreamPrefetcherTest {
    // Runs what it was given only when the test says so
    private class ManualExecutor : Executor {
        val tasks = ArrayDeque<Runnable>()
        override fun execute(command: Runnable) { tasks.add(command) }
        fun runAll() { while (tasks.isNotEmpty()) tasks.removeFirst().run() }
    }

    // Every key opens as a new handle (1, 2, ...), except the ones in failing (0) and throwing
    private class Streams(val failing: Set<String> = emptySet(), val throwing: Set<String> = emptySet()) {
        val opened = mutableListOf<String>()
        val freed = mutableListOf<Int>()
        val handles = HashMap<String, Int>()
        var invalid = emptySet<Int>()
        private var last = 0

        fun open(key: String): Int {
            opened.add(key)
            if (key in throwing) throw SecurityException("no grant")
            if (key in failing) return 0
            return (++last).also { handles[key] = it }
        }
    }

    private fun prefetcher(streams: Streams, executor: Executor) =
        StreamPrefetcher(executor, streams::open, { streams.freed.add(it) }, { it !in streams.invalid })

    @Test
    fun `the stream opened ahead is handed over once, only for its key`() {
        val streams = Streams()
        val executor = ManualExecutor()
        val p = prefetcher(streams, executor)
        p.prefetch("a")
        executor.runAll()
        assertEquals(0, p.take("b"))
        assertEquals(streams.handles["a"], p.take("a"))
        assertEquals(0, p.take("a"))
        assertEquals(listOf("a"), streams.opened)
        assertTrue(streams.freed.isEmpty())
    }

    @Test
    fun `open runs on the executor thread and take never opens`() {
        val streams = Streams()
        val executor = Executors.newSingleThreadExecutor()
        var openThread: Thread? = null
        val p = StreamPrefetcher<String>(executor, { openThread = Thread.currentThread(); streams.open(it) }, { streams.freed.add(it) })
        p.prefetch("a")
        executor.shutdown()
        assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS))
        assertNotSame(Thread.currentThread(), openThread)
        // Nothing was asked for "b": take gives nothing and opens nothing
        assertEquals(0, p.take("b"))
        assertEquals(streams.handles["a"], p.take("a"))
        assertEquals(listOf("a"), streams.opened)
    }

    @Test
    fun `a failed open leaves nothing`() {
        val streams = Streams(failing = setOf("bad"), throwing = setOf("gone"))
        val executor = ManualExecutor()
        val p = prefetcher(streams, executor)
        p.prefetch("bad")
        executor.runAll()
        assertEquals(0, p.take("bad"))
        p.prefetch("gone")
        executor.runAll()
        assertEquals(0, p.take("gone"))
        assertTrue(streams.freed.isEmpty())
        // The next one works as usual
        p.prefetch("a")
        executor.runAll()
        assertEquals(streams.handles["a"], p.take("a"))
    }

    @Test
    fun `asking for another key frees the ready one`() {
        val streams = Streams()
        val executor = ManualExecutor()
        val p = prefetcher(streams, executor)
        p.prefetch("a")
        executor.runAll()
        p.prefetch("b")
        assertEquals(listOf(streams.handles["a"]), streams.freed)
        executor.runAll()
        assertEquals(0, p.take("a"))
        assertEquals(streams.handles["b"], p.take("b"))
        assertEquals(1, streams.freed.size)
    }

    @Test
    fun `a result that comes after another key was asked for is freed`() {
        val streams = Streams()
        val executor = ManualExecutor()
        val p = prefetcher(streams, executor)
        p.prefetch("a")
        p.prefetch("b")
        executor.runAll()
        assertEquals(listOf(streams.handles["a"]), streams.freed)
        assertEquals(0, p.take("a"))
        assertEquals(streams.handles["b"], p.take("b"))
    }

    @Test
    fun `a take before the open is done gives nothing, and the late result is freed`() {
        val streams = Streams()
        val executor = ManualExecutor()
        val p = prefetcher(streams, executor)
        p.prefetch("a")
        assertEquals(0, p.take("a"))
        executor.runAll()
        assertEquals(listOf(streams.handles["a"]), streams.freed)
        assertEquals(0, p.take("a"))
    }

    @Test
    fun `the same key is opened once`() {
        val streams = Streams()
        val executor = ManualExecutor()
        val p = prefetcher(streams, executor)
        p.prefetch("a")
        p.prefetch("a")
        executor.runAll()
        p.prefetch("a")
        executor.runAll()
        assertEquals(listOf("a"), streams.opened)
        assertEquals(streams.handles["a"], p.take("a"))
        assertTrue(streams.freed.isEmpty())
    }

    @Test
    fun `clear and close free the ready handle and a late one`() {
        val streams = Streams()
        val executor = ManualExecutor()
        val p = prefetcher(streams, executor)
        p.prefetch("a")
        executor.runAll()
        p.clear()
        assertEquals(listOf(streams.handles["a"]), streams.freed)
        assertEquals(0, p.take("a"))

        p.prefetch("b")
        executor.runAll()
        p.prefetch("c")
        p.close()
        executor.runAll()
        assertEquals(listOf(streams.handles["a"], streams.handles["b"], streams.handles["c"]), streams.freed)
        assertEquals(0, p.take("c"))
        // Closed: nothing is opened any more
        p.prefetch("d")
        executor.runAll()
        assertEquals(listOf("a", "b", "c"), streams.opened)
    }

    @Test
    fun `a handle that is not valid any more is freed and not handed over`() {
        val streams = Streams()
        val executor = ManualExecutor()
        val p = prefetcher(streams, executor)
        p.prefetch("a")
        executor.runAll()
        streams.invalid = setOf(streams.handles["a"]!!)
        assertEquals(0, p.take("a"))
        assertEquals(listOf(streams.handles["a"]), streams.freed)
    }

    @Test
    fun `an executor that is shut down is not an error`() {
        val streams = Streams()
        var reject = true
        val manual = ManualExecutor()
        val executor = Executor { if (reject) throw RejectedExecutionException() else manual.execute(it) }
        val p = prefetcher(streams, executor)
        p.prefetch("a")
        assertEquals(0, p.take("a"))
        assertTrue(streams.opened.isEmpty())
        reject = false
        p.prefetch("a")
        manual.runAll()
        assertEquals(streams.handles["a"], p.take("a"))
    }
}
