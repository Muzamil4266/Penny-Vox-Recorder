package com.voicegate

import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/** 2nd-order Butterworth high-pass (80 Hz). Kills rumble, wind, DC offset, handling thumps. */
class HighPass(fc: Double = 80.0, fs: Double = 16000.0) {
    private val b0: Double
    private val b1: Double
    private val b2: Double
    private val a1: Double
    private val a2: Double
    private var x1 = 0.0
    private var x2 = 0.0
    private var y1 = 0.0
    private var y2 = 0.0

    init {
        val w0 = 2.0 * Math.PI * fc / fs
        val cw = cos(w0)
        val alpha = sin(w0) / (2.0 * 0.70710678)
        val a0 = 1.0 + alpha
        b0 = (1.0 + cw) / 2.0 / a0
        b1 = -(1.0 + cw) / a0
        b2 = b0
        a1 = -2.0 * cw / a0
        a2 = (1.0 - alpha) / a0
    }

    fun reset() {
        x1 = 0.0; x2 = 0.0; y1 = 0.0; y2 = 0.0
    }

    /** src: 16-bit PCM. dst: filtered, normalized -1..1. */
    fun process(src: ShortArray, dst: FloatArray) {
        for (i in src.indices) {
            val x = src[i] / 32768.0
            val y = b0 * x + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2
            x2 = x1; x1 = x
            y2 = y1; y1 = y
            dst[i] = y.toFloat()
        }
    }

    /**
     * Single-pass high-pass producing both normalized float samples (for VAD)
     * and cleaned 16-bit PCM samples (for PreRollBuffer, AutoGain, and encoder).
     */
    fun processToShort(src: ShortArray, dstFloat: FloatArray, dstShort: ShortArray) {
        for (i in src.indices) {
            val x = src[i] / 32768.0
            val y = b0 * x + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2
            x2 = x1; x1 = x
            y2 = y1; y1 = y
            val yf = y.toFloat()
            dstFloat[i] = yf
            dstShort[i] = (yf * 32768f).coerceIn(-32768f, 32767f).toInt().toShort()
        }
    }
}

/**
 * Decides when speech starts / ends. Pure logic, no Android.
 *
 * START: >= needVoiced voiced frames inside last 8 frames (256 ms).
 *        voiced = Silero prob >= startThreshold AND frame louder than adaptive noise floor.
 *        Short barks / clicks / door slams never reach needVoiced -> nothing written.
 * END:   smoothed prob below endThreshold for hang time.
 *        Hang is dynamic: longer speech -> longer tolerance for pauses (450..1250 ms).
 */
class SpeechGate(sensitivity: Int) {

    enum class Event { NONE, START, END }

    private companion object {
        const val WINDOW = 8
        const val MIN_ABS_DB = -65f
    }

    /** Strict (0) = 0.78 ... Sensitive (100) = 0.40 */
    @Volatile
    var startThreshold: Float = 0.59f
        private set
    @Volatile private var endThreshold = 0.39f
    @Volatile private var needVoiced = 4
    @Volatile private var marginDb = 5.5f

    private val hist = BooleanArray(WINDOW)
    private var histPos = 0
    private var voicedCount = 0
    private var silentFrames = 0
    private var framesSinceStart = 0

    var recording = false
        private set
    var smooth = 0f
        private set
    var noiseFloorDb = -65f
        private set

    /** True if the most recently processed frame looked like active speech (used to gate AutoGain). */
    var lastFrameVoiced = false
        private set

    /** True while recording and the last frames look like silence (candidates for tail trimming). */
    val inSilence: Boolean get() = recording && smooth < endThreshold

    init {
        updateSensitivity(sensitivity)
    }

    /** Safe to call live while recording from the capture thread. */
    fun updateSensitivity(sensitivity: Int) {
        val s = (sensitivity / 100f).coerceIn(0f, 1f)
        val start = mix(0.78f, 0.40f, s)
        startThreshold = start
        endThreshold = max(0.15f, start - 0.20f)
        needVoiced = mix(5f, 3f, s).roundToInt()
        marginDb = mix(8f, 3f, s)
    }

    fun reset() {
        hist.fill(false)
        histPos = 0
        voicedCount = 0
        silentFrames = 0
        framesSinceStart = 0
        smooth = 0f
        recording = false
        lastFrameVoiced = false
    }

    /** @param prob Silero probability. @param db frame RMS in dBFS (high-passed signal). */
    fun process(prob: Float, db: Float): Event {
        smooth += 0.4f * (prob - smooth)

        if (!recording) {
            // learn noise floor from clearly non-speech frames: falls fast, rises ~16 s
            if (prob < 0.15f) {
                val k = if (db < noiseFloorDb) 0.2f else 0.004f
                noiseFloorDb = (noiseFloorDb + k * (db - noiseFloorDb)).coerceIn(-80f, -35f)
            }
            val loudEnough = db > MIN_ABS_DB && (db >= noiseFloorDb + marginDb || prob >= 0.9f)
            val voiced = prob >= startThreshold && loudEnough
            lastFrameVoiced = voiced

            if (hist[histPos]) voicedCount--
            hist[histPos] = voiced
            if (voiced) voicedCount++
            histPos = (histPos + 1) % WINDOW

            if (voicedCount >= needVoiced) {
                recording = true
                silentFrames = 0
                framesSinceStart = 0
                hist.fill(false)
                voicedCount = 0
                return Event.START
            }
            return Event.NONE
        }

        framesSinceStart++
        // While recording, mark frames voiced when smoothed probability is above endThreshold
        // (and above absolute floor), so AutoGain freezes during brief inter-word pauses.
        lastFrameVoiced = (prob >= endThreshold || smooth >= endThreshold) && db > MIN_ABS_DB

        if (smooth < endThreshold) silentFrames++ else silentFrames = 0
        if (silentFrames * Cfg.FRAME_MS >= hangMs()) {
            recording = false
            silentFrames = 0
            smooth = 0f
            lastFrameVoiced = false
            return Event.END
        }
        return Event.NONE
    }

    private fun hangMs(): Int =
        (450 + min(framesSinceStart * Cfg.FRAME_MS, 8000) * 0.1f).toInt()

    private fun mix(a: Float, b: Float, t: Float) = a + (b - a) * t
}