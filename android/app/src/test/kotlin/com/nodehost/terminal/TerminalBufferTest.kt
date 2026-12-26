package com.nodehost.terminal

import org.junit.Assert.*
import org.junit.Test

class TerminalBufferTest {
    @Test fun orderedPartialReadsAndOverrun() {
        val buffer = TerminalBuffer(6)
        buffer.append("abcd".toByteArray())
        assertArrayEquals("bc".toByteArray(), buffer.read(1, 2).bytes)
        buffer.append("efghi".toByteArray())
        val slice = buffer.read(0, 64)
        assertEquals(3L, slice.start)
        assertEquals(9L, slice.end)
        assertTrue(slice.dropped)
        assertArrayEquals("defghi".toByteArray(), slice.bytes)
        assertArrayEquals("hi".toByteArray(), buffer.read(7, 64).bytes)
    }

    @Test fun largeChunksKeepOnlyTailAndClearKeepsOffset() {
        val buffer = TerminalBuffer(4)
        buffer.append("0123456789".toByteArray())
        assertArrayEquals("6789".toByteArray(), buffer.read(0, 4).bytes)
        buffer.clear()
        assertEquals(10L, buffer.end())
        assertTrue(buffer.read(0, 4).dropped)
        assertArrayEquals(byteArrayOf(), buffer.read(10, 4).bytes)
        buffer.append(byteArrayOf(42, 99), 1)
        assertArrayEquals(byteArrayOf(42), buffer.read(10, 4).bytes)
    }
}
