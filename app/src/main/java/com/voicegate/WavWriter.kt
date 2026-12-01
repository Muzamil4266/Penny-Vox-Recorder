package com.voicegate

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** 16-bit mono PCM WAV. Header patched every ~5 s so a crash still leaves a playable file. */
class WavWriter(file: File, private val sampleRate: Int = 16000) {

    private val raf = RandomAccessFile(file, "rw")
    private val frameBytes = ByteBuffer.allocate(SileroVad.FRAME * 2).order(ByteOrder.LITTLE_ENDIAN)
    private var framesSinceHeader = 0
    private var closed = false

    var samplesWritten = 0L
        private set

    init {
        raf.setLength(0)
        raf.write(ByteArray(44))
        patchHeader()
    }

    fun write(frame: ShortArray) {
        if (closed) return
        frameBytes.clear()
        frameBytes.asShortBuffer().put(frame, 0, SileroVad.FRAME)
        raf.write(frameBytes.array())
        samplesWritten += SileroVad.FRAME
        if (++framesSinceHeader >= 150) patchHeader()
    }

    private fun patchHeader() {
        framesSinceHeader = 0
        val dataLen = (samplesWritten * 2).coerceAtMost(Int.MAX_VALUE.toLong() - 64).toInt()
        val h = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        h.put("RIFF".toByteArray()); h.putInt(36 + dataLen)
        h.put("WAVE".toByteArray()); h.put("fmt ".toByteArray())
        h.putInt(16); h.putShort(1); h.putShort(1)
        h.putInt(sampleRate); h.putInt(sampleRate * 2)
        h.putShort(2); h.putShort(16)
        h.put("data".toByteArray()); h.putInt(dataLen)
        raf.seek(0)
        raf.write(h.array())
        raf.seek(raf.length())
    }

    fun close() {
        if (closed) return
        patchHeader()
        closed = true
        raf.close()
    }
}
