package com.voicegate

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.nio.ByteOrder

interface AudioEncoder {
    val fileExtension: String
    val mimeType: String
    fun encode(frame: ShortArray)
    /** Idempotent. Finalizes file. */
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
 * AAC-LC inside MPEG-4 (.m4a) via MediaMuxer.
 * Old version wrote raw AAC frames with no ADTS header / container -> unplayable.
 */
class AacEncoder(
    file: File,
    private val sampleRate: Int = 16000,
    bitrateKbps: Int = 64
) : AudioEncoder {

    override val fileExtension = "m4a"
    override val mimeType = "audio/mp4"

    private val codec: MediaCodec
    private val muxer = MediaMuxer(file.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
    private val info = MediaCodec.BufferInfo()
    private var track = -1
    private var muxerStarted = false
    private var ptsUs = 0L
    private var finished = false

    init {
        val fmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, 1).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrateKbps * 1000)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
        }
        codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        codec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        codec.start()
    }

    override fun encode(frame: ShortArray) {
        if (finished) return
        var idx = codec.dequeueInputBuffer(10_000)
        var tries = 0
        while (idx < 0 && tries++ < 50) {          // never drop audio: drain, retry
            drain(false)
            idx = codec.dequeueInputBuffer(10_000)
        }
        if (idx < 0) return
        val buf = codec.getInputBuffer(idx)!!
        buf.clear()
        buf.order(ByteOrder.LITTLE_ENDIAN)
        buf.asShortBuffer().put(frame)
        codec.queueInputBuffer(idx, 0, frame.size * 2, ptsUs, 0)
        ptsUs += frame.size.toLong() * 1_000_000L / sampleRate
        drain(false)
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
                    if (!muxerStarted) {
                        track = muxer.addTrack(codec.outputFormat)
                        muxer.start()
                        muxerStarted = true
                    }
                }
                i >= 0 -> {
                    val out = codec.getOutputBuffer(i)!!
                    val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                    if (info.size > 0 && !isConfig && muxerStarted) {
                        out.position(info.offset)
                        out.limit(info.offset + info.size)
                        muxer.writeSampleData(track, out, info)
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
        try { codec.stop() } catch (_: Exception) {}
        try { codec.release() } catch (_: Exception) {}
        try { if (muxerStarted) muxer.stop() } catch (_: Exception) {}
        try { muxer.release() } catch (_: Exception) {}
    }
}
