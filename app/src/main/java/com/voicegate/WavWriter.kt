package com.voicegate

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** 16-bit mono PCM WAV. Header patched every ~5 s so a crash still leaves a playable file. */
class WavWriter(file: File, private val sampleRate: Int = 16000) {

    companion object {
        private const val HEADER_SIZE = 44

        /** Repairs a WAV file header in place from its actual byte length on disk (for crash recovery). */
        fun repairHeader(file: File, sampleRate: Int = 16000): Boolean {
            if (!file.exists() || file.length() <= HEADER_SIZE) return false
            return try {
                RandomAccessFile(file, "rw").use { raf ->
                    val dataLen = (raf.length() - HEADER_SIZE)
                        .coerceIn(0L, Int.MAX_VALUE.toLong() - 64)
                        .toInt()
                    val h = ByteBuffer.allocate(HEADER_SIZE).order(ByteOrder.LITTLE_ENDIAN)
                    writeHeader(h, dataLen, sampleRate)
                    raf.seek(0)
                    raf.write(h.array())
                }
                true
            } catch (_: Exception) {
                false
            }
        }

        private fun writeHeader(h: ByteBuffer, dataLen: Int, sampleRate: Int) {
            h.clear()
            h.put("RIFF".toByteArray())
            h.putInt(36 + dataLen)
            h.put("WAVE".toByteArray())
            h.put("fmt ".toByteArray())
            h.putInt(16)
            h.putShort(1) // PCM
            h.putShort(1) // Mono
            h.putInt(sampleRate)
            h.putInt(sampleRate * 2)
            h.putShort(2) // Block align
            h.putShort(16) // Bits per sample
            h.put("data".toByteArray())
            h.putInt(dataLen)
        }
    }

    private val raf = RandomAccessFile(file, "rw")
    private val frameBytes = ByteBuffer.allocate(SileroVad.FRAME * 2).order(ByteOrder.LITTLE_ENDIAN)
    private val headerBytes = ByteBuffer.allocate(HEADER_SIZE).order(ByteOrder.LITTLE_ENDIAN)
    private var framesSinceHeader = 0
    private var closed = false

    var samplesWritten = 0L
        private set

    init {
        raf.setLength(0)
        raf.write(ByteArray(HEADER_SIZE))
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
        writeHeader(headerBytes, dataLen, sampleRate)
        raf.seek(0)
        raf.write(headerBytes.array())
        raf.seek(raf.length())
    }

    fun close() {
        if (closed) return
        patchHeader()
        closed = true
        raf.close()
    }
}