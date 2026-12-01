package com.voicegate

import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Loudness booster for saved audio. VAD still sees untouched signal.
 * Target speech level -16 dBFS. Up to +24 dB. Gain rises slowly, drops fast.
 * Per-frame peak limit: never clips. Gain ramped inside frame: no clicks.
 * Returned buffer is reused: encode it before next call.
 */
class AutoGain(private val targetDb: Float = -16f, private val maxGainDb: Float = 24f) {

    private var gainDb = 10f
    private var lastGain = lin(gainDb)
    private val out = ShortArray(SileroVad.FRAME)

    fun process(src: ShortArray): ShortArray {
        var sum = 0.0
        var peak = 0
        for (s in src) {
            sum += s.toDouble() * s
            val a = abs(s.toInt())
            if (a > peak) peak = a
        }
        val rms = sqrt(sum / src.size) / 32768.0
        val db = if (rms < 1e-5) -100f else (20 * log10(rms)).toFloat()

        if (db > -50f) {                                   // only learn from audible frames
            val desired = (targetDb - db).coerceIn(0f, maxGainDb)
            val k = if (desired < gainDb) 0.3f else 0.03f
            gainDb += k * (desired - gainDb)
        }
        var g = lin(gainDb)
        if (peak > 0) g = min(g, 31000f / peak)

        val step = (g - lastGain) / src.size
        var cur = lastGain
        for (i in src.indices) {
            cur += step
            out[i] = (src[i] * cur).coerceIn(-32768f, 32767f).toInt().toShort()
        }
        lastGain = g
        return out
    }

    private fun lin(db: Float): Float = 10.0.pow(db / 20.0).toFloat()
}
