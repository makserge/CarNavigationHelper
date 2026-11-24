package com.smsoft.carnavigationhelper.data

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BoundedReadTest {
    @Test
    fun readsABodyWithinTheLimit() {
        val data = ByteArray(20_000) { (it % 251).toByte() }
        assertArrayEquals(data, BoundedRead.bytesOrNull(data.inputStream(), 20_000))
        assertEquals("héllo", BoundedRead.textOrNull("héllo".toByteArray().inputStream(), 100))
        assertArrayEquals(ByteArray(0), BoundedRead.bytesOrNull(ByteArray(0).inputStream(), 10))
    }

    @Test
    fun failsCleanlyWhenTheBodyIsTooBig() {
        assertNull(BoundedRead.bytesOrNull(ByteArray(20_001).inputStream(), 20_000))
        assertNull(BoundedRead.textOrNull(ByteArray(100).inputStream(), 99))
    }

    @Test
    fun theLimitNeverExceedsFiveMegabytes() {
        val big = ByteArray(BoundedRead.MAX_RESPONSE_BYTES + 1)
        assertNull(BoundedRead.bytesOrNull(big.inputStream(), Int.MAX_VALUE))
    }
}
