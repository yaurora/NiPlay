package com.shilapi.xcertplay.airplay

import java.util.Arrays

/**
 * Compacting FIFO byte buffer that avoids O(N^2) prefix allocations and shifts in stream loops.
 */
internal class CompactingByteBuffer(initialCapacity: Int = 0) {
    var data: ByteArray = if (initialCapacity > 0) ByteArray(initialCapacity) else EMPTY
        private set
    var head: Int = 0
        private set
    var tail: Int = 0
        private set

    val size: Int get() = tail - head

    fun isEmpty(): Boolean = head == tail

    fun append(source: ByteArray, offset: Int = 0, length: Int = source.size - offset) {
        if (length <= 0) return
        ensureAppendCapacity(length)
        source.copyInto(data, tail, offset, offset + length)
        tail += length
    }

    fun ensureTailSpace(additional: Int): Int {
        ensureAppendCapacity(additional)
        return tail
    }

    fun commitTail(written: Int) {
        if (written > 0) tail += written
    }

    fun consume(count: Int) {
        if (count <= 0) return
        val remaining = size
        if (count >= remaining) {
            head = 0
            tail = 0
        } else {
            head += count
        }
    }

    fun copyBytes(): ByteArray = if (isEmpty()) EMPTY else Arrays.copyOfRange(data, head, tail)

    fun clear() {
        head = 0
        tail = 0
    }

    private fun ensureAppendCapacity(additional: Int) {
        if (additional <= 0 || data.size - tail >= additional) return
        val currentSize = tail - head
        val required = currentSize + additional
        if (head > 0 && required <= data.size) {
            data.copyInto(data, 0, head, tail)
            head = 0
            tail = currentSize
            return
        }
        val newCapacity = maxOf(required, maxOf(MIN_CAPACITY, data.size * 2))
        val grown = ByteArray(newCapacity)
        if (currentSize > 0) {
            data.copyInto(grown, 0, head, tail)
        }
        data = grown
        head = 0
        tail = currentSize
    }

    private companion object {
        val EMPTY = ByteArray(0)
        const val MIN_CAPACITY = 4 * 1024
    }
}
