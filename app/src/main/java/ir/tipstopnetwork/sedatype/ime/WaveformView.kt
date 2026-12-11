package ir.tipstopnetwork.sedatype.ime

import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.os.SystemClock
import android.view.View
import kotlin.math.sin

/**
 * Waveform bars for the voice panel (v0.6; v0.9.7 smoother).
 *
 * Fifteen rounded bars spread across the full width. While
 * [listening] is true each bar's scale eases along the sum of
 * two phase-staggered sines (a slow swell + a faster ripple),
 * which reads as a smooth living wave instead of the old rigid
 * single-sine pulse; at rest the bars settle at [REST_SCALE].
 * Deliberately cheap: fifteen round-rects redrawn on the
 * animation frame clock only while listening — no threads, no
 * allocations in onDraw.
 *
 * v0.9.12: the bars are drawn inside a fixed 36dp band centred
 * vertically, WHATEVER height the layout hands this view — the
 * 0.9.11 panel let the view fill its tall flexible area and the
 * bars rendered as huge stretched blocks.
 */
class WaveformView(
    context: Context,
    private val colorStart: Int,
    private val colorEnd: Int,
    glowColor: Int
) : View(context) {

    // v0.9.24: brand gradient bars over a soft glow pass —
    // the voice panel wears the TipsTopNetwork skin too.
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = glowColor
        style = Paint.Style.FILL
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w > 0) {
            paint.shader = LinearGradient(
                0f, 0f, w.toFloat(), 0f, colorStart, colorEnd, Shader.TileMode.CLAMP
            )
        }
    }

    // Bar heights as fractions of the view height — an organic
    // centre-weighted profile across the fifteen bars.
    private val baseHeights = floatArrayOf(
        0.38f, 0.55f, 0.72f, 0.6f, 0.85f, 1f, 0.78f, 0.92f,
        0.68f, 1f, 0.82f, 0.58f, 0.74f, 0.5f, 0.36f
    )

    @Volatile
    var listening: Boolean = false
        set(value) {
            field = value
            if (value) postInvalidateOnAnimation() else invalidate()
        }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val density = resources.displayMetrics.density
        val n = baseHeights.size
        val gap = 5 * density
        val barW = (width - (n - 1) * gap) / n
        // v0.9.12: bar heights scale to a slim 36dp band, centred
        // vertically — never to a taller-than-36dp view height.
        val bandH = minOf(height.toFloat(), MAX_BAND_DP * density)
        val midY = height / 2f
        val t = SystemClock.elapsedRealtime().toDouble()
        var x = 0f
        for (i in 0 until n) {
            var scale = REST_SCALE
            if (listening) {
                // Slow swell (1.6 s) + faster ripple (0.55 s),
                // phase-staggered per bar, normalised to 0..1 and
                // shaped with a smoothstep-ish curve for softness.
                val slow = 0.5 + 0.5 * sin(t / SLOW_MS * 2.0 * Math.PI - i * 0.55)
                val fast = 0.5 + 0.5 * sin(t / FAST_MS * 2.0 * Math.PI - i * 1.35)
                var wave = (slow * 0.65 + fast * 0.35).toFloat()
                wave = wave * wave * (3f - 2f * wave) // smoothstep easing
                scale = REST_SCALE + (1f - REST_SCALE) * wave
            }
            val h = bandH * baseHeights[i] * scale
            val r = barW / 2f
            val glowPad = 2.5f * density
            canvas.drawRoundRect(
                x - glowPad, midY - h / 2 - glowPad,
                x + barW + glowPad, midY + h / 2 + glowPad,
                r + glowPad, r + glowPad, glowPaint
            )
            canvas.drawRoundRect(x, midY - h / 2, x + barW, midY + h / 2, r, r, paint)
            x += barW + gap
        }
        if (listening) postInvalidateOnAnimation()
    }

    private companion object {
        const val SLOW_MS = 1600.0
        const val FAST_MS = 550.0
        const val REST_SCALE = 0.32f
        const val MAX_BAND_DP = 36f
    }
}
