package com.nodehost.terminal

/** Offset-addressed ring. One producer and multiple bounded snapshot readers. */
internal class TerminalBuffer(capacity: Int) {
    private val ring = ByteArray(capacity)
    private var first = 0L
    private var end = 0L

    @Synchronized fun append(bytes: ByteArray, length: Int = bytes.size) {
        require(length in 0..bytes.size)
        val kept = minOf(length, ring.size)
        val index = ((end + length - kept) % ring.size).toInt()
        val split = minOf(kept, ring.size - index)
        bytes.copyInto(ring, index, length - kept, length - kept + split)
        bytes.copyInto(ring, 0, length - kept + split, length)
        end += length
        first = maxOf(first, end - ring.size)
    }

    data class Slice(val start: Long, val end: Long, val dropped: Boolean, val bytes: ByteArray)
    @Synchronized fun read(offset: Long, limit: Int): Slice {
        val start = offset.coerceIn(first, end)
        val bytes = ByteArray(minOf(limit.toLong(), end - start).toInt())
        val index = (start % ring.size).toInt()
        val split = minOf(bytes.size, ring.size - index)
        ring.copyInto(bytes, 0, index, index + split)
        ring.copyInto(bytes, split, 0, bytes.size - split)
        return Slice(start, end, offset < first, bytes)
    }

    @Synchronized fun restore(offset: Long, bytes: ByteArray) {
        require(first == 0L && end == 0L && offset in 0..Long.MAX_VALUE - bytes.size)
        first = offset
        end = offset
        append(bytes)
    }

    @Synchronized fun clear() { first = end; ring.fill(0) }
    @Synchronized fun end() = end
}
