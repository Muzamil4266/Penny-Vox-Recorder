package com.voicegate

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.SystemClock
import android.util.AttributeSet
import android.view.View
import kotlin.math.exp

class LevelMeterView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    var gradient: IntArray = intArrayOf(0xFF22C55E.toInt(), 0xFFEF4444.toInt())
    var markerFraction: Float = -1f
    var segmentCount: Int = 40
    var attackMs: Float = 30f
    var releaseMs: Float = 220f

    private var level = 0f
    private var peak = 0f
    private var holdUntil = 0L
    private var lastT = 0L

    private val d = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()

    fun setLevel(target: Float) {
        val now = SystemClock.uptimeMillis()
        val dt = if (lastT == 0L) 16f else (now - lastT).coerceIn(1L, 100L).toFloat()
        lastT = now

        val t = target.coerceIn(0f, 1f)
        val tau = if (t > level) attackMs else releaseMs
        level += (t - level) * (1f - exp(-dt / tau))

        if (level >= peak) {
            peak = level
            holdUntil = now + 700
        } else if (now > holdUntil) {
            peak = maxOf(level, peak - dt * 0.0009f)
        }
        invalidate()
    }

    override fun onDraw(c: Canvas) {
        val n = segmentCount
        val gap = 2.5f * d
        val w = width.toFloat()
        val h = height.toFloat()
        val padY = 3f * d
        val segW = (w - gap * (n - 1)) / n
        val radius = segW * 0.4f
        val peakIdx = (peak * n).toInt().coerceIn(0, n - 1)

        for (i in 0 until n) {
            val pos = (i + 0.5f) / n
            val x = i * (segW + gap)
            rect.set(x, padY, x + segW, h - padY)
            val col = colorAt(pos)

            paint.color = withAlpha(col, 0x26)
            c.drawRoundRect(rect, radius, radius, paint)

            val lit = (level * n - i).coerceIn(0f, 1f)
            if (lit > 0f) {
                paint.color = withAlpha(col, (255 * lit).toInt())
                c.drawRoundRect(rect, radius, radius, paint)
            } else if (i == peakIdx && peak > level + 0.02f) {
                paint.color = withAlpha(col, 255)
                c.drawRoundRect(rect, radius, radius, paint)
            }
        }

        if (markerFraction in 0f..1f) {
            val mx = markerFraction * w
            paint.color = withAlpha(Color.WHITE, 220)
            rect.set(mx - 1f * d, 0f, mx + 1f * d, h)
            c.drawRoundRect(rect, d, d, paint)
        }
    }

    private fun colorAt(pos: Float): Int {
        if (gradient.size == 1) return gradient[0]
        val scaled = pos.coerceIn(0f, 1f) * (gradient.size - 1)
        val i = scaled.toInt().coerceAtMost(gradient.size - 2)
        val t = scaled - i
        val a = gradient[i]
        val b = gradient[i + 1]
        return Color.argb(
            255,
            lerp(Color.red(a), Color.red(b), t),
            lerp(Color.green(a), Color.green(b), t),
            lerp(Color.blue(a), Color.blue(b), t)
        )
    }

    private fun lerp(a: Int, b: Int, t: Float) = (a + (b - a) * t).toInt()
    private fun withAlpha(col: Int, a: Int) = (a.coerceIn(0, 255) shl 24) or (col and 0x00FFFFFF)
}