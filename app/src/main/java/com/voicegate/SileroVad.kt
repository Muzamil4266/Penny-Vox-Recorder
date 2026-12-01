package com.voicegate

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import java.nio.FloatBuffer

/**
 * Silero VAD (v5/v6 ONNX), 16 kHz, 512-sample frames.
 * Model wants 64 samples of previous-frame context prepended -> 576 inputs.
 */
class SileroVad(appContext: Context) : AutoCloseable {

    companion object {
        const val FRAME = 512
        const val CTX = 64
    }

    private val env = OrtEnvironment.getEnvironment()
    private val session: OrtSession
    private val state = FloatArray(2 * 1 * 128)
    private val ctx = FloatArray(CTX)
    private val input = FloatArray(CTX + FRAME)

    init {
        val bytes = appContext.assets.open("silero_vad.onnx").use { it.readBytes() }
        val opts = OrtSession.SessionOptions().apply {
            setIntraOpNumThreads(1)
            setInterOpNumThreads(1)
        }
        session = env.createSession(bytes, opts)
    }

    fun reset() {
        state.fill(0f)
        ctx.fill(0f)
    }

    /** @param frame 512 floats, -1..1. @return speech probability 0..1 */
    fun process(frame: FloatArray): Float {
        System.arraycopy(ctx, 0, input, 0, CTX)
        System.arraycopy(frame, 0, input, CTX, FRAME)
        System.arraycopy(input, FRAME, ctx, 0, CTX)

        OnnxTensor.createTensor(env, FloatBuffer.wrap(input), longArrayOf(1, (CTX + FRAME).toLong())).use { x ->
            OnnxTensor.createTensor(env, FloatBuffer.wrap(state), longArrayOf(2, 1, 128)).use { s ->
                OnnxTensor.createTensor(env, 16000L).use { sr ->
                    session.run(mapOf("input" to x, "state" to s, "sr" to sr)).use { res ->
                        val prob = (res.get(0) as OnnxTensor).floatBuffer.get(0)
                        val newState = (res.get(1) as OnnxTensor).floatBuffer
                        newState.rewind()
                        newState.get(state)
                        return prob
                    }
                }
            }
        }
    }

    override fun close() {
        session.close()
    }
}
