package com.voicegate

import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Loudness booster for saved audio with peak limiting.
 *
 * When [isVoiced] is false (pauses between words inside a speech segment), gain
 * adaptation freezes so background hiss / room tone is not pumped up toward maxGainDb.
 */
class AutoGain(private val targetDb: Float = -16f, private val maxGainDb: Float = 24f) {

    private var gainDb = 10f
    private var lastGain = lin(gainDb)
    private val out = ShortArray(SileroVad.FRAME)

    fun process(src: ShortArray, isVoiced: Boolean = true): ShortArray {
        var sum = 0.0
        var peak = 0
        for (s in src) {
            sum += s.toDouble() * s
            val a = abs(s.toInt())
            if (a > peak) peak = a
        }
        val rms = sqrt(sum / src.size) / 32768.0
        val db = if (rms < 1e-5) -100f else (20 * log10(rms)).toFloat()

        // Only adapt gain on actual voiced speech frames above floor to avoid pumping pauses
        if (isVoiced && db > -50f) {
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