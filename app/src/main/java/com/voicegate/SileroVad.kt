package com.voicegate

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.LongBuffer

/**
 * Silero VAD (v5/v6 ONNX), 16 kHz, 512-sample frames.
 * Model wants 64 samples of previous-frame context prepended -> 576 inputs.
 *
 * Pre-allocates direct buffers, OnnxTensors, and the input map once to eliminate
 * per-frame (~31 Hz) heap/JNI allocation churn during continuous listening.
 */
class SileroVad(appContext: Context) : AutoCloseable {

    companion object {
        const val FRAME = 512
        const val CTX = 64
        private const val INPUT_LEN = CTX + FRAME
        private const val STATE_LEN = 2 * 1 * 128
    }

    private val env = OrtEnvironment.getEnvironment()
    private val session: OrtSession

    private val state = FloatArray(STATE_LEN)
    private val ctx = FloatArray(CTX)
    private val input = FloatArray(INPUT_LEN)

    // Pre-allocated direct buffers + reusable tensors (no GC churn per frame)
    private val inputBuf: FloatBuffer = ByteBuffer
        .allocateDirect(INPUT_LEN * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
    private val stateBuf: FloatBuffer = ByteBuffer
        .allocateDirect(STATE_LEN * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
    private val srBuf: LongBuffer = ByteBuffer
        .allocateDirect(8)
        .order(ByteOrder.nativeOrder())
        .asLongBuffer()
        .apply {
            put(16000L)
            flip()
        }

    private val inputTensor: OnnxTensor
    private val stateTensor: OnnxTensor
    private val srTensor: OnnxTensor
    private val feeds: HashMap<String, OnnxTensor>

    private var closed = false

    init {
        val bytes = appContext.assets.open("silero_vad.onnx").use { it.readBytes() }
        val opts = OrtSession.SessionOptions().apply {
            setIntraOpNumThreads(1)
            setInterOpNumThreads(1)
            setExecutionMode(OrtSession.SessionOptions.ExecutionMode.SEQUENTIAL)
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            setMemoryPatternOptimization(true)
            setCPUArenaAllocator(false)
        }
        session = opts.use { env.createSession(bytes, it) }

        inputTensor = OnnxTensor.createTensor(env, inputBuf, longArrayOf(1L, INPUT_LEN.toLong()))
        stateTensor = OnnxTensor.createTensor(env, stateBuf, longArrayOf(2L, 1L, 128L))
        srTensor = OnnxTensor.createTensor(env, srBuf, longArrayOf())

        feeds = HashMap<String, OnnxTensor>(3).apply {
            put("input", inputTensor)
            put("state", stateTensor)
            put("sr", srTensor)
        }
    }

    fun reset() {
        state.fill(0f)
        ctx.fill(0f)
    }

    /** @param frame 512 floats, -1..1. @return speech probability 0..1 */
    fun process(frame: FloatArray): Float {
        if (closed) return 0f

        System.arraycopy(ctx, 0, input, 0, CTX)
        System.arraycopy(frame, 0, input, CTX, FRAME)
        System.arraycopy(input, FRAME, ctx, 0, CTX)

        inputBuf.clear()
        inputBuf.put(input, 0, INPUT_LEN)
        inputBuf.flip()

        stateBuf.clear()
        stateBuf.put(state, 0, STATE_LEN)
        stateBuf.flip()

        session.run(feeds).use { res ->
            val prob = (res.get(0) as OnnxTensor).floatBuffer.get(0)
            val newState = (res.get(1) as OnnxTensor).floatBuffer
            newState.rewind()
            newState.get(state, 0, STATE_LEN)
            return prob
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        runCatching { inputTensor.close() }
        runCatching { stateTensor.close() }
        runCatching { srTensor.close() }
        runCatching { session.close() }
    }
}