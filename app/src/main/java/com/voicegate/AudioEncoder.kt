package com.voicegate

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

interface AudioEncoder {
    val fileExtension: String
    val mimeType: String
    fun encode(frame: ShortArray)
    /** Idempotent. */
    fun finish()
}

class WavEncoder(file: File, sampleRate: Int = 16000) : AudioEncoder {
    private val wav = WavWriter(file, sampleRate)
    override val fileExtension = "wav"
    override val mimeType = "audio/wav"
    override fun encode(frame: ShortArray) = wav.write(frame)
    override fun finish() = wav.close()
}

/**
 * Crash-safe AAC-LC encoder writing self-describing ADTS frames (.aac) during capture.
 *
 * Unlike MediaMuxer (which writes the MP4 `moov` atom only at stop() and loses the entire
 * file on SIGKILL / battery pull), every ADTS frame carries its own 7-byte header and is
 * flushed periodically. On close (or crash recovery), [remuxAdtsToM4a] stream-copies the
 * ADTS frames into a standard seekable .m4a container with zero re-encoding.
 */
class AacEncoder(
    file: File,
    private val sampleRate: Int = 16000,
    bitrateKbps: Int = 64
) : AudioEncoder {

    override val fileExtension = "aac"
    override val mimeType = "audio/mp4"

    private val codec: MediaCodec
    private val out = BufferedOutputStream(FileOutputStream(file), 32 * 1024)
    private val info = MediaCodec.BufferInfo()
    private val adtsHeader = ByteArray(7)
    private var pktBuf = ByteArray(4096)
    private var ptsUs = 0L
    private var framesSinceFlush = 0
    private var finished = false

    @Volatile
    var droppedFrames = 0L
        private set

    private val freqIndex = sampleRateIndex(sampleRate)

    init {
        val fmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, 1).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrateKbps * 1000)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, SileroVad.FRAME * 2 * 4)
        }
        codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        codec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        codec.start()
    }

    override fun encode(frame: ShortArray) {
        if (finished) return
        var idx = codec.dequeueInputBuffer(10_000)
        var tries = 0
        while (idx < 0 && tries++ < 50) {
            drain(false)
            idx = codec.dequeueInputBuffer(10_000)
        }
        if (idx < 0) {
            droppedFrames++
            return
        }
        val buf = codec.getInputBuffer(idx)!!
        buf.clear()
        buf.order(ByteOrder.LITTLE_ENDIAN)
        buf.asShortBuffer().put(frame)
        codec.queueInputBuffer(idx, 0, frame.size * 2, ptsUs, 0)
        ptsUs += frame.size.toLong() * 1_000_000L / sampleRate
        drain(false)
        if (++framesSinceFlush >= 94) { // ~3 s
            framesSinceFlush = 0
            runCatching { out.flush() }
        }
    }

    private fun drain(untilEos: Boolean) {
        var spins = 0
        while (true) {
            val i = codec.dequeueOutputBuffer(info, if (untilEos) 10_000 else 0)
            when {
                i == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (!untilEos || ++spins > 100) return
                }
                i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    // ADTS is self-describing; no muxer track setup needed during capture
                }
                i >= 0 -> {
                    val buf = codec.getOutputBuffer(i)!!
                    val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                    if (info.size > 0 && !isConfig) {
                        buf.position(info.offset)
                        buf.limit(info.offset + info.size)
                        writeAdtsHeader(adtsHeader, info.size, freqIndex, 1)
                        out.write(adtsHeader, 0, 7)
                        if (info.size > pktBuf.size) pktBuf = ByteArray(info.size)
                        buf.get(pktBuf, 0, info.size)
                        out.write(pktBuf, 0, info.size)
                    }
                    codec.releaseOutputBuffer(i, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) return
                }
                else -> {}
            }
        }
    }

    override fun finish() {
        if (finished) return
        finished = true
        try {
            val idx = codec.dequeueInputBuffer(100_000)
            if (idx >= 0) {
                codec.queueInputBuffer(idx, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                drain(true)
            }
        } catch (_: Exception) {}
        try { out.flush() } catch (_: Exception) {}
        try { out.close() } catch (_: Exception) {}
        try { codec.stop() } catch (_: Exception) {}
        try { codec.release() } catch (_: Exception) {}
    }

    companion object {
        private val SAMPLE_RATES = intArrayOf(
            96000, 88200, 64000, 48000, 44100, 32000,
            24000, 22050, 16000, 12000, 11025, 8000, 7350
        )

        private fun sampleRateIndex(sr: Int): Int {
            val idx = SAMPLE_RATES.indexOf(sr)
            return if (idx >= 0) idx else 8 // default 16000 Hz
        }

        private fun writeAdtsHeader(hdr: ByteArray, rawLen: Int, freqIdx: Int, channels: Int) {
            val frameLen = rawLen + 7
            val profile = 2 // AAC-LC
            hdr[0] = 0xFF.toByte()
            hdr[1] = 0xF9.toByte() // MPEG-4, Layer 0, no CRC
            hdr[2] = (((profile - 1) shl 6) + (freqIdx shl 2) + (channels shr 2)).toByte()
            hdr[3] = (((channels and 3) shl 6) + (frameLen shr 11)).toByte()
            hdr[4] = ((frameLen and 0x7FF) shr 3).toByte()
            hdr[5] = (((frameLen and 7) shl 5) + 0x1F).toByte()
            hdr[6] = 0xFC.toByte()
        }

        /**
         * Stream-copies an ADTS `.aac` file into a standard seekable `.m4a` container
         * using MediaMuxer (no re-encoding). Returns true if at least one frame was written.
         */
        fun remuxAdtsToM4a(aacFile: File, m4aFile: File): Boolean {
            if (!aacFile.exists() || aacFile.length() <= 7) return false
            var muxer: MediaMuxer? = null
            var muxerStarted = false
            var framesWritten = 0
            try {
                BufferedInputStream(FileInputStream(aacFile), 32 * 1024).use { ins ->
                    val hdr = ByteArray(7)
                    val crcBuf = ByteArray(2)
                    var rawBuf = ByteArray(4096)
                    val info = MediaCodec.BufferInfo()
                    var track = -1
                    var ptsUs = 0L
                    var sampleRate = 16000

                    while (true) {
                        // Read / resync to ADTS syncword 0xFFF
                        if (!readFully(ins, hdr, 0, 7)) break
                        if ((hdr[0].toInt() and 0xFF) != 0xFF || (hdr[1].toInt() and 0xF0) != 0xF0) {
                            // Attempt simple byte-by-byte resync if a crash truncated a frame boundary
                            var synced = false
                            for (skip in 0 until 2048) {
                                val next = ins.read()
                                if (next < 0) break
                                System.arraycopy(hdr, 1, hdr, 0, 6)
                                hdr[6] = next.toByte()
                                if ((hdr[0].toInt() and 0xFF) == 0xFF && (hdr[1].toInt() and 0xF0) == 0xF0) {
                                    synced = true
                                    break
                                }
                            }
                            if (!synced) break
                        }

                        val headerLen = if ((hdr[1].toInt() and 0x01) == 0) 9 else 7
                        if (headerLen == 9) {
                            // Reliably consume 2-byte CRC if present
                            if (!readFully(ins, crcBuf, 0, 2)) break
                        }
                        val profile = ((hdr[2].toInt() and 0xC0) shr 6) + 1
                        val freqIdx = (hdr[2].toInt() and 0x3C) shr 2
                        val channels = ((hdr[2].toInt() and 0x01) shl 2) or ((hdr[3].toInt() and 0xC0) shr 6)
                        val frameLen = ((hdr[3].toInt() and 0x03) shl 11) or
                            ((hdr[4].toInt() and 0xFF) shl 3) or
                            ((hdr[5].toInt() and 0xE0) shr 5)
                        val rawLen = frameLen - headerLen
                        if (rawLen <= 0 || rawLen > 16384) break

                        if (rawLen > rawBuf.size) rawBuf = ByteArray(rawLen)
                        if (!readFully(ins, rawBuf, 0, rawLen)) break

                        if (!muxerStarted) {
                            sampleRate = if (freqIdx in SAMPLE_RATES.indices) SAMPLE_RATES[freqIdx] else 16000
                            val fmt = MediaFormat.createAudioFormat(
                                MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, channels.coerceAtLeast(1)
                            ).apply {
                                val asc0 = ((profile shl 3) or (freqIdx shr 1)).toByte()
                                val asc1 = (((freqIdx and 1) shl 7) or (channels shl 3)).toByte()
                                setByteBuffer("csd-0", ByteBuffer.wrap(byteArrayOf(asc0, asc1)))
                            }
                            muxer = MediaMuxer(m4aFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                            track = muxer!!.addTrack(fmt)
                            muxer!!.start()
                            muxerStarted = true
                        }

                        info.set(0, rawLen, ptsUs, 0)
                        muxer!!.writeSampleData(track, ByteBuffer.wrap(rawBuf, 0, rawLen), info)
                        ptsUs += 1024L * 1_000_000L / sampleRate // AAC-LC frame = 1024 samples
                        framesWritten++
                    }
                }
            } catch (_: Exception) {
                // Keep whatever complete frames were already written if truncated
            } finally {
                if (muxerStarted) runCatching { muxer?.stop() }
                runCatching { muxer?.release() }
            }
            if (framesWritten <= 0) {
                runCatching { m4aFile.delete() }
                return false
            }
            return true
        }

        private fun readFully(ins: BufferedInputStream, dst: ByteArray, offset: Int, len: Int): Boolean {
            var pos = 0
            while (pos < len) {
                val n = ins.read(dst, offset + pos, len - pos)
                if (n < 0) return false
                pos += n
            }
            return true
        }
    }
}