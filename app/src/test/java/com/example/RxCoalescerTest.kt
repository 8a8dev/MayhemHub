package com.example

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class RxCoalescerTest {
    private val posted = ArrayDeque<Runnable>()
    private val delivered = mutableListOf<ByteArray>()
    private val rx = RxCoalescer(post = { posted.addLast(it) }, deliver = { delivered += it })

    private fun runPosted() {
        while (posted.isNotEmpty()) posted.removeFirst().run()
    }

    @Test
    fun firstChunkSchedulesImmediately() {
        rx.append("ab".toByteArray(), 2)
        assertEquals(1, posted.size)
        runPosted()
        assertArrayEquals("ab".toByteArray(), delivered.single())
    }

    @Test
    fun chunksBeforeFlushAreMergedIntoOneDelivery() {
        rx.append("ch".toByteArray(), 2)
        rx.append("> xyz".toByteArray(), 2) // only the first 2 bytes count
        rx.append("!".toByteArray(), 1)
        assertEquals(1, posted.size)
        runPosted()
        assertArrayEquals("ch> !".toByteArray(), delivered.single())
    }

    @Test
    fun callerBufferCanBeReusedAfterAppend() {
        val buf = "AAAA".toByteArray()
        rx.append(buf, 4)
        buf.fill('B'.code.toByte())
        runPosted()
        assertArrayEquals("AAAA".toByteArray(), delivered.single())
    }

    @Test
    fun growsPastInitialCapacity() {
        val big = ByteArray(40_000) { it.toByte() }
        rx.append(big, big.size)
        rx.append(big, big.size)
        runPosted()
        assertEquals(80_000, delivered.single().size)
    }

    @Test
    fun clearDropsPendingData() {
        rx.append("zz".toByteArray(), 2)
        rx.clear()
        runPosted()
        assertEquals(0, delivered.size)
        rx.append("ok".toByteArray(), 2)
        runPosted()
        assertArrayEquals("ok".toByteArray(), delivered.single())
    }

    @Test
    fun lineCodingIsLittleEndian8N1() {
        assertArrayEquals(
            byteArrayOf(0x00, 0xC2.toByte(), 0x01, 0x00, 0, 0, 8),
            UsbSerialBridge.lineCoding(115200),
        )
    }
}
