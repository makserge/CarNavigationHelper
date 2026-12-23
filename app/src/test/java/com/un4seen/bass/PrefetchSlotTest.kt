package com.un4seen.bass

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.Closeable

class PrefetchSlotTest {
    private class Res : Closeable {
        var closed = 0
        override fun close() { closed++ }
    }

    @Test
    fun `take hands over only the resource of the same key, once`() {
        val slot = PrefetchSlot<String, Res>()
        val r = Res()
        slot.offer("a", r)
        assertTrue(slot.has("a"))
        assertNull(slot.take("b"))
        assertSame(r, slot.take("a"))
        assertNull(slot.take("a"))
        assertEquals(0, r.closed)
    }

    @Test
    fun `a replaced or cleared resource is closed`() {
        val slot = PrefetchSlot<String, Res>()
        val r1 = Res()
        val r2 = Res()
        slot.offer("a", r1)
        slot.offer("b", r2)
        assertEquals(1, r1.closed)
        assertFalse(slot.has("a"))
        slot.clear()
        assertEquals(1, r2.closed)
        assertNull(slot.take("b"))
    }

    @Test
    fun `peekNext gives what next gives without moving the order`() {
        val order = ShuffleOrder(kotlin.random.Random(3))
        val ids = (1..20).map { "s$it" }
        order.setEnabled(true, ids, "s1")
        repeat(19) {
            val peek = order.peekNext()
            val before = order.currentId
            assertEquals(before, order.currentId)
            assertEquals(peek, order.next(ids, wrapAround = false))
        }
        assertNull(order.peekNext())
        order.setEnabled(false, ids, "s1")
        assertNull(order.peekNext())
    }
}
