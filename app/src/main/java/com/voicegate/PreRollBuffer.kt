package com.voicegate

/** Circular buffer of last N frames. Overwrites oldest. */
class PreRollBuffer(private val capacity: Int, frameSize: Int) {

    private val slots = Array(capacity) { ShortArray(frameSize) }
    private var head = 0

    var count = 0
        private set

    fun add(frame: ShortArray) {
        System.arraycopy(frame, 0, slots[head], 0, slots[head].size)
        head = (head + 1) % capacity
        if (count < capacity) count++
    }

    /** Hands frames oldest -> newest to sink, then empties buffer. */
    fun drain(sink: (ShortArray) -> Unit) {
        val start = (head - count + capacity) % capacity
        for (i in 0 until count) sink(slots[(start + i) % capacity])
        clear()
    }

    fun clear() {
        count = 0
        head = 0
    }
}
